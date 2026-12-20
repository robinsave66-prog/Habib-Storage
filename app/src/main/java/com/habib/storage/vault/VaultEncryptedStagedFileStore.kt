package com.habib.storage.vault

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

/**
 * Stores encrypted originals in an explicitly supplied app-private directory.
 *
 * The caller must pass Context.noBackupFilesDir/filesDir (or a child directory),
 * never a public/shared-storage location. Object IDs are generated internally;
 * plaintext filenames are never used in paths.
 */
class VaultEncryptedStagedFileStore(
    private val privateDirectory: File,
    private val crypto: VaultFileCrypto = VaultFileCrypto()
) {
    data class StoredObject(
        val objectId: String,
        val originalSizeBytes: Long,
        val encryptedSizeBytes: Long
    )

    enum class ReleaseResult { DELETED, NOT_FOUND }

    fun store(input: InputStream, vaultPassphrase: CharArray): StoredObject {
                var temporary: File? = null
        var published: File? = null
        try {
            if (!privateDirectory.exists() && !privateDirectory.mkdirs()) {
                throw IOException("Unable to create private Vault directory.")
            }
            if (!privateDirectory.isDirectory || Files.isSymbolicLink(privateDirectory.toPath())) {
                throw IOException("Vault storage location is not a safe directory.")
            }

            val objectId = UUID.randomUUID().toString()
            val destination = objectFile(objectId)
            temporary = File(privateDirectory, ".$objectId.tmp")
            if (destination.exists() || temporary.exists()) {
                throw IOException("Vault object ID collision.")
            }

            val counted = CountingInputStream(input)
            FileOutputStream(temporary).use { output ->
                crypto.encrypt(counted, output, vaultPassphrase)
                output.flush()
                output.fd.sync()
            }
            val encryptedSize = temporary.length()
            try {
                Files.move(temporary.toPath(), destination.toPath(), StandardCopyOption.ATOMIC_MOVE)
            } catch (error: java.nio.file.AtomicMoveNotSupportedException) {
                throw IOException("Atomic Vault file publication is not supported.", error)
            }
            published = destination
            return StoredObject(objectId, counted.count, encryptedSize)
        } catch (error: Exception) {
            temporary?.delete()
            published?.delete()
            throw error
        } finally {
            vaultPassphrase.fill('\u0000')
        }
    }

    /**
     * Imports a remote encrypted Vault object byte-for-byte after authenticating it
     * with the current Vault password. No plaintext file is published to disk.
     */
    fun importEncrypted(
        input: InputStream,
        expectedEncryptedSizeBytes: Long,
        vaultPassphrase: CharArray
    ): StoredObject {
        var temporary: File? = null
        var published: File? = null
        try {
            require(expectedEncryptedSizeBytes > 0L) { "Encrypted remote object size is invalid." }
            if (!privateDirectory.exists() && !privateDirectory.mkdirs()) {
                throw IOException("Unable to create private Vault directory.")
            }
            if (!privateDirectory.isDirectory || Files.isSymbolicLink(privateDirectory.toPath())) {
                throw IOException("Vault storage location is not a safe directory.")
            }
            val objectId = UUID.randomUUID().toString()
            val destination = objectFile(objectId)
            temporary = File(privateDirectory, ".$objectId.remote.tmp")
            if (destination.exists() || temporary.exists()) throw IOException("Vault object ID collision.")

            val countedEncrypted = CountingInputStream(input)
            FileOutputStream(temporary).use { output ->
                countedEncrypted.copyTo(output, 128 * 1024)
                output.flush()
                output.fd.sync()
            }
            val encryptedSize = temporary.length()
            require(encryptedSize == expectedEncryptedSizeBytes && countedEncrypted.count == expectedEncryptedSizeBytes) {
                "Downloaded encrypted object size does not match its remote receipt."
            }

            val plaintextCounter = CountingOutputStream()
            FileInputStream(temporary).use { encrypted ->
                crypto.decrypt(encrypted, plaintextCounter, vaultPassphrase.copyOf())
            }
            Files.move(temporary.toPath(), destination.toPath(), StandardCopyOption.ATOMIC_MOVE)
            published = destination
            return StoredObject(objectId, plaintextCounter.count, encryptedSize)
        } catch (error: Exception) {
            temporary?.delete()
            published?.delete()
            throw error
        } finally {
            vaultPassphrase.fill('\u0000')
        }
    }

    /** Opens the encrypted bytes only; callers must decrypt to a protected temporary target. */
    fun openEncrypted(objectId: String): InputStream {
        val file = objectFile(objectId)
        if (!file.isFile || Files.isSymbolicLink(file.toPath())) {
            throw IOException("Encrypted Vault object was not found.")
        }
        return FileInputStream(file)
    }

    /**
     * Releases the staged encrypted original only after every explicitly selected
     * destination has a structurally valid VERIFIED receipt. A failed/pending or
     * missing destination keeps the local object intact.
     */
    fun releaseAfterVerifiedCopies(
        objectId: String,
        selectedDestinationIds: Set<String>,
        verifiedCopies: List<VaultDestinationCopy>
    ): ReleaseResult {
        require(selectedDestinationIds.isNotEmpty()) { "At least one selected destination is required." }
        require(selectedDestinationIds.none { it.isBlank() }) { "Destination IDs must not be blank." }
        val verifiedIds = verifiedCopies.asSequence()
            .filter { it.status == VaultRemoteCopyStatus.VERIFIED }
            .filter {
                it.remoteObjectId?.isNotBlank() == true &&
                    it.actualRemoteSizeBytes != null &&
                    it.lastVerifiedAtEpochMillis != null
            }
            .map { it.accountId }
            .toSet()
        require(verifiedIds.containsAll(selectedDestinationIds)) {
            "Local original cannot be released until every selected destination is verified."
        }
        val file = objectFile(objectId)
        if (!file.exists()) return ReleaseResult.NOT_FOUND
        if (!file.isFile || Files.isSymbolicLink(file.toPath())) {
            throw IOException("Unsafe Vault object path.")
        }
        if (!file.delete()) throw IOException("Unable to release local encrypted Vault object.")
        return ReleaseResult.DELETED
    }

    /** True only for a regular, non-symlink encrypted object stored in this Vault. */
    fun containsObject(objectId: String): Boolean {
        val file = objectFile(objectId)
        return file.isFile && !Files.isSymbolicLink(file.toPath()) && file.length() > 0L
    }

    /** Deletes one encrypted object after the catalogue confirms that no entry references it. */
    fun deleteObject(objectId: String): ReleaseResult {
        val file = objectFile(objectId)
        if (!file.exists()) return ReleaseResult.NOT_FOUND
        if (!file.isFile || Files.isSymbolicLink(file.toPath())) {
            throw IOException("Unsafe Vault object path.")
        }
        if (!file.delete()) throw IOException("Unable to delete encrypted Vault object.")
        return ReleaseResult.DELETED
    }

    private fun objectFile(objectId: String): File {
        val canonicalId = try {
            UUID.fromString(objectId).toString()
        } catch (error: IllegalArgumentException) {
            throw IllegalArgumentException("Invalid Vault object ID.", error)
        }
        require(canonicalId == objectId.lowercase()) { "Invalid Vault object ID." }
        val file = File(privateDirectory, "$canonicalId.vault")
        require(file.canonicalFile.parentFile == privateDirectory.canonicalFile) {
            "Vault object path escapes private storage."
        }
        return file
    }

    private class CountingOutputStream : java.io.OutputStream() {
        var count: Long = 0
            private set

        override fun write(value: Int) {
            count = Math.addExact(count, 1L)
        }

        override fun write(buffer: ByteArray, offset: Int, length: Int) {
            require(offset >= 0 && length >= 0 && offset + length <= buffer.size)
            count = Math.addExact(count, length.toLong())
        }
    }

    private class CountingInputStream(input: InputStream) : FilterInputStream(input) {
        var count: Long = 0
            private set

        override fun read(): Int {
            val value = super.read()
            if (value >= 0) count = Math.addExact(count, 1L)
            return value
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            val read = super.read(buffer, offset, length)
            if (read > 0) count = Math.addExact(count, read.toLong())
            return read
        }
    }
}
