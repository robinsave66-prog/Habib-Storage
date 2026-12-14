package com.habib.storage.vault

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.UUID

/**
 * Incremental, phone-local backup set.
 *
 * Encrypted object files are immutable and copied only once. Each successful run
 * publishes a new encrypted catalogue snapshot and a generation manifest last.
 * Incomplete generations are ignored by recovery because the manifest is the
 * commit record. The source Vault is never modified or pruned by this class.
 */
internal class LocalVaultIncrementalBackupStore(private val context: Context) {
    data class Result(val fileCount: Int, val copiedObjects: Int, val copiedBytes: Long, val generation: Long)

    private data class ObjectRecord(val id: String, val size: Long, val digest: ByteArray)

    fun backup(treeUri: Uri, passphrase: CharArray, recoveryCode: CharArray): Result {
        require(treeUri.scheme == "content" &&
            treeUri.authority == "com.android.externalstorage.documents" &&
            treeUri.path?.contains("/tree/") == true) {
            "Automatic Vault backup supports phone-local storage only. Cloud locations are blocked."
        }
        val root = File(context.noBackupFilesDir, "private_vault")
        val liveCatalog = File(root, "catalog.enc")
        val staged = File(root, "staged")
        require(liveCatalog.isFile) { "Original Vault catalogue was not found." }

        val snapshotDir = File(context.cacheDir, "local-vault-backup-${UUID.randomUUID()}")
        if (!snapshotDir.mkdirs()) throw IOException("Could not prepare a safe backup snapshot.")
        val pass = passphrase
        val code = recoveryCode
        try {
            val snapshotCatalog = File(snapshotDir, "catalog.enc")
            copyFile(liveCatalog, snapshotCatalog)
            val catalog = EncryptedVaultCatalogStore(snapshotCatalog, VaultFileCrypto(), true)
                .load(pass.copyOf())
            val ids = (catalog.files.mapNotNull { it.localEncryptedObjectId } +
                catalog.recycleBin.mapNotNull { it.file.localEncryptedObjectId }).toSortedSet()

            val tree = DocumentFile.fromTreeUri(context, treeUri)
                ?: throw IOException("The selected phone folder is no longer available.")
            val appFolder = tree.findFile("Habib Storage")?.takeIf { it.isDirectory }
                ?: tree.createDirectory("Habib Storage")
                ?: throw IOException("Could not create the Habib Storage folder.")
            val backupFolder = appFolder.findFile("Local Vault Recovery")?.takeIf { it.isDirectory }
                ?: appFolder.createDirectory("Local Vault Recovery")
                ?: throw IOException("Could not create the Local Vault Recovery folder.")
            val objectFolder = backupFolder.findFile("objects")?.takeIf { it.isDirectory }
                ?: backupFolder.createDirectory("objects")
                ?: throw IOException("Could not create the encrypted object folder.")

            val crypto = VaultFileCrypto()
            val recoveryEnvelope = ensureRecoveryEnvelope(
                backupFolder, snapshotDir, pass.copyOf(), code.copyOf(), crypto
            )
            val catalogGeneration = System.currentTimeMillis().coerceAtLeast(1L)
            val catalogName = "catalog-$catalogGeneration-${UUID.randomUUID()}.enc"
            val catalogDoc = copyVerifiedDocument(snapshotCatalog, backupFolder, catalogName)
            val records = mutableListOf<ObjectRecord>()
            var copiedObjects = 0
            var copiedBytes = catalogDoc.length().coerceAtLeast(0L)

            ids.forEach { id ->
                val source = File(staged, "$id.vault")
                require(source.isFile && !java.nio.file.Files.isSymbolicLink(source.toPath())) {
                    "A Vault object is missing. Backup paused; local Vault data was preserved."
                }
                FileInputStream(source).use { crypto.decrypt(it, NullOutputStream(), pass.copyOf()) }
                val digest = sha256(source)
                val targetName = "$id.vault"
                val existing = objectFolder.findFile(targetName)
                if (existing != null) {
                    require(existing.isFile && existing.length() == source.length()) {
                        "An existing local backup object has an unexpected size. Nothing was overwritten."
                    }
                    val existingDigest = sha256Document(existing)
                    try {
                        require(existingDigest.contentEquals(digest)) {
                            "An existing local backup object failed integrity verification. Nothing was overwritten."
                        }
                    } finally { existingDigest.fill(0) }
                } else {
                    copyVerifiedDocument(source, objectFolder, targetName, digest)
                    copiedObjects++
                    copiedBytes = Math.addExact(copiedBytes, source.length())
                }
                records += ObjectRecord(id, source.length(), digest)
            }

            val recoveryDigest = sha256Document(recoveryEnvelope)
            val catalogDigest = sha256Document(catalogDoc)
            val manifestName = "manifest-$catalogGeneration-${UUID.randomUUID()}.bin"
            val manifestBytes = encodeManifest(
                catalogGeneration, catalogName, catalogDoc.length(), catalogDigest,
                recoveryDigest, records
            )
            try {
                val manifestDoc = backupFolder.createFile("application/octet-stream", manifestName)
                    ?: throw IOException("Could not publish the local backup manifest.")
                context.contentResolver.openOutputStream(manifestDoc.uri, "w")?.use { output ->
                    output.write(manifestBytes)
                    output.flush()
                } ?: throw IOException("Could not write the local backup manifest.")
                require(manifestDoc.length() == manifestBytes.size.toLong()) {
                    "Local backup manifest could not be verified."
                }
            } finally {
                recoveryDigest.fill(0)
                catalogDigest.fill(0)
                manifestBytes.fill(0)
                records.forEach { it.digest.fill(0) }
            }
            return Result(ids.size, copiedObjects, copiedBytes, catalogGeneration)
        } finally {
            pass.fill('\u0000')
            code.fill('\u0000')
            snapshotDir.deleteRecursively()
        }
    }

    private fun ensureRecoveryEnvelope(
        folder: DocumentFile,
        temp: File,
        passphrase: CharArray,
        recoveryCode: CharArray,
        crypto: VaultFileCrypto
    ): DocumentFile {
        val envelope = folder.findFile("recovery.enc")
        val auth = folder.findFile("recovery-auth.enc")
        if (envelope != null || auth != null) {
            try {
                require(envelope?.isFile == true && auth?.isFile == true) {
                    "The existing recovery-code envelope is incomplete. Existing backup data was preserved."
                }
                val authBytes = ByteArrayOutputStream()
                context.contentResolver.openInputStream(auth.uri)?.use {
                    crypto.decrypt(it, authBytes, passphrase.copyOf())
                } ?: throw IOException("Could not verify the recovery-code envelope.")
                val expected = authBytes.toByteArray()
                val actual = sha256Document(envelope)
                try {
                    require(expected.contentEquals(actual)) {
                        "The existing recovery-code envelope failed authentication. Existing backup data was preserved."
                    }
                } finally { expected.fill(0); actual.fill(0) }

                val recoveredPassword = ByteArrayOutputStream()
                context.contentResolver.openInputStream(envelope.uri)?.use {
                    crypto.decrypt(it, recoveredPassword, recoveryCode.copyOf())
                } ?: throw IOException("Could not open the existing recovery-code envelope.")
                val expectedPassword = encodeChars(passphrase)
                val actualPassword = recoveredPassword.toByteArray()
                try {
                    require(actualPassword.contentEquals(expectedPassword)) {
                        "The recovery code does not match this Vault backup set. Existing backup data was preserved."
                    }
                } finally { expectedPassword.fill(0); actualPassword.fill(0) }
                return envelope
            } finally {
                passphrase.fill('\\u0000')
                recoveryCode.fill('\\u0000')
            }
        }

        val passwordBytes = encodeChars(passphrase)
        val envelopeFile = File(temp, "recovery.enc")
        val authFile = File(temp, "recovery-auth.enc")
        try {
            FileOutputStream(envelopeFile).use { output ->
                crypto.encrypt(ByteArrayInputStream(passwordBytes), output, recoveryCode.copyOf())
                output.fd.sync()
            }
            val digest = sha256(envelopeFile)
            try {
                FileOutputStream(authFile).use { output ->
                    crypto.encrypt(ByteArrayInputStream(digest), output, passphrase.copyOf())
                    output.fd.sync()
                }
            } finally { digest.fill(0) }
            return copyVerifiedDocument(envelopeFile, folder, "recovery.enc").also {
                copyVerifiedDocument(authFile, folder, "recovery-auth.enc")
            }
        } finally {
            passwordBytes.fill(0)
            passphrase.fill('\u0000')
            recoveryCode.fill('\u0000')
            envelopeFile.delete()
            authFile.delete()
        }
    }

    private fun copyVerifiedDocument(
        source: File,
        parent: DocumentFile,
        name: String,
        expectedDigest: ByteArray = sha256(source)
    ): DocumentFile {
        val existing = parent.findFile(name)
        require(existing == null) { "A backup item already exists and will not be overwritten: $name" }
        val tempName = "$name.pending-${UUID.randomUUID()}"
        val pending = parent.createFile("application/octet-stream", tempName)
            ?: throw IOException("Could not create a temporary local backup item.")
        try {
            context.contentResolver.openOutputStream(pending.uri, "w")?.use { output ->
                FileInputStream(source).use { it.copyTo(output) }
                output.flush()
            } ?: throw IOException("Could not write a local backup item.")
            require(pending.length() == source.length()) { "Local backup copy size verification failed." }
            val actual = sha256Document(pending)
            try {
                require(actual.contentEquals(expectedDigest)) { "Local backup copy integrity verification failed." }
            } finally { actual.fill(0) }
            require(pending.renameTo(name)) { "Could not safely publish a verified local backup item." }
            return parent.findFile(name) ?: throw IOException("Published local backup item is missing.")
        } catch (failure: Exception) {
            pending.delete()
            throw failure
        } finally {
            if (expectedDigest !== ByteArray(0)) { /* digest ownership remains with caller when supplied */ }
        }
    }

    private fun encodeManifest(
        generation: Long,
        catalogName: String,
        catalogSize: Long,
        catalogDigest: ByteArray,
        recoveryDigest: ByteArray,
        objects: List<ObjectRecord>
    ): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.write(MAGIC)
            out.writeInt(VERSION)
            out.writeLong(generation)
            out.writeUTF(catalogName)
            out.writeLong(catalogSize)
            out.writeInt(catalogDigest.size)
            out.write(catalogDigest)
            out.writeInt(recoveryDigest.size)
            out.write(recoveryDigest)
            out.writeInt(objects.size)
            objects.forEach {
                out.writeUTF(it.id)
                out.writeLong(it.size)
                out.writeInt(it.digest.size)
                out.write(it.digest)
            }
        }
        return bytes.toByteArray()
    }

    private fun copyFile(source: File, destination: File) {
        FileInputStream(source).use { input ->
            FileOutputStream(destination).use { output ->
                input.copyTo(output)
                output.fd.sync()
            }
        }
    }

    private fun encodeChars(chars: CharArray): ByteArray {
        val encoded = StandardCharsets.UTF_8.encode(CharBuffer.wrap(chars))
        return ByteArray(encoded.remaining()).also(encoded::get)
    }

    private fun sha256(file: File): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
            buffer.fill(0)
        }
        return digest.digest()
    }

    private fun sha256Document(file: DocumentFile): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")
        context.contentResolver.openInputStream(file.uri)?.use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
            buffer.fill(0)
        } ?: throw IOException("Could not verify a local backup file.")
        return digest.digest()
    }

    private class NullOutputStream : OutputStream() {
        override fun write(value: Int) = Unit
        override fun write(buffer: ByteArray, offset: Int, length: Int) = Unit
    }

    private companion object {
        const val VERSION = 1
        val MAGIC = "HABIBLOCALVAULT".toByteArray(Charsets.US_ASCII)
    }
}
