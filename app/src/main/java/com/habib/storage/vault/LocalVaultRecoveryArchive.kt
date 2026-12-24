package com.habib.storage.vault

import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.StandardCharsets
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Portable recovery archive for one Vault namespace.
 * The archive contains only existing ciphertext; no plaintext names, file data,
 * plaintext passwords, or Android Keystore material are exported.
 */
class LocalVaultRecoveryArchive(
    private val vaultRoot: File,
    private val kind: VaultKind,
    private val crypto: VaultFileCrypto = VaultFileCrypto()
) {
    data class ExportResult(val fileCount: Int, val encryptedBytes: Long, val recoveryCode: String)
    data class RestoreResult(val fileCount: Int, val encryptedBytes: Long, val vaultPassphrase: CharArray, val usedRecoveryCode: Boolean)
    private data class Item(val path: String, val size: Long, val digest: ByteArray)

    fun export(output: OutputStream, passphrase: CharArray): ExportResult {
        val snapshot = File(vaultRoot, ".backup-${UUID.randomUUID()}")
        val itemsToWipe = mutableListOf<Item>()
        var recoveryCode: String? = null
        var zipStream: ZipOutputStream? = null
        try {
            ensureSafeRoot()
            cleanupTemporaryFiles(".backup-")
            if (!snapshot.mkdirs()) throw IOException("Unable to prepare a consistent Vault backup snapshot.")
            val liveCatalog = File(vaultRoot, catalogName())
            require(liveCatalog.isFile && !Files.isSymbolicLink(liveCatalog.toPath())) {
                "This Vault has not been created safely on this phone."
            }
            val snapshotCatalog = File(snapshot, "catalog.enc")
            copyFile(liveCatalog, snapshotCatalog)
            // Read the snapshot, not the live catalogue, so concurrent background updates
            // cannot produce a mixed catalogue/object archive.
            val catalog = EncryptedVaultCatalogStore(snapshotCatalog, crypto, kind == VaultKind.ORIGINAL)
                .load(passphrase.copyOf())
            val ids = (catalog.files.mapNotNull { it.localEncryptedObjectId } +
                catalog.recycleBin.mapNotNull { it.file.localEncryptedObjectId }).toSet()
            val liveStaged = File(vaultRoot, stagedName())
            require(ids.isEmpty() || (liveStaged.isDirectory && !Files.isSymbolicLink(liveStaged.toPath()))) {
                "Vault encrypted storage is incomplete."
            }
            val snapshotStaged = File(snapshot, "objects")
            if (ids.isNotEmpty() && !snapshotStaged.mkdirs()) {
                throw IOException("Unable to prepare encrypted Vault backup files.")
            }

            recoveryCode = createRecoveryCode()
            val recoveryEnvelope = File(snapshot, "recovery.enc")
            encryptPassphrase(passphrase, requireNotNull(recoveryCode), recoveryEnvelope)
            val recoveryAuth = File(snapshot, "recovery-auth.enc")
            val recoveryEnvelopeHash = sha256(recoveryEnvelope)
            try {
                encryptBytes(recoveryEnvelopeHash, passphrase.copyOf(), recoveryAuth)
            } finally {
                recoveryEnvelopeHash.fill(0)
            }
            val sources = mutableListOf<Pair<String, File>>()
            sources += "catalog.enc" to snapshotCatalog
            sources += "recovery.enc" to recoveryEnvelope
            sources += "recovery-auth.enc" to recoveryAuth
            ids.sorted().forEach { id ->
                val liveObject = safeObjectFile(liveStaged, id)
                require(liveObject.isFile && !Files.isSymbolicLink(liveObject.toPath())) {
                    "A local encrypted Vault file is missing. Backup was cancelled; nothing was changed."
                }
                val snapshotObject = safeObjectFile(snapshotStaged, id)
                copyFile(liveObject, snapshotObject)
                FileInputStream(snapshotObject).use { encrypted ->
                    crypto.decrypt(encrypted, NullOutputStream(), passphrase.copyOf())
                }
                sources += "objects/${id}.vault" to snapshotObject
            }
            val items = sources.map { (path, file) -> Item(path, file.length(), sha256(file)) }
            val totalEncryptedBytes = items.sumOf { it.size }
            require(totalEncryptedBytes <= MAX_ARCHIVE_TOTAL_BYTES) { "Vault backup exceeds the supported size." }
            itemsToWipe += items
            val zip = ZipOutputStream(BufferedOutputStream(output))
            zipStream = zip
            zip.putNextEntry(ZipEntry(MANIFEST))
            val manifest = DataOutputStream(zip)
            manifest.write(MAGIC)
            manifest.writeInt(VERSION)
            manifest.writeInt(kind.ordinal)
            manifest.writeInt(items.size)
            items.forEach { item ->
                manifest.writeUTF(item.path)
                manifest.writeLong(item.size)
                manifest.writeInt(item.digest.size)
                manifest.write(item.digest)
            }
            manifest.flush()
            zip.closeEntry()
            sources.forEach { (path, file) ->
                zip.putNextEntry(ZipEntry(path))
                FileInputStream(file).use { it.copyTo(zip) }
                zip.closeEntry()
            }
            zip.finish()
            zip.flush()
            return ExportResult(items.size, totalEncryptedBytes, requireNotNull(recoveryCode))
        } finally {
            runCatching { zipStream?.close() }
            itemsToWipe.forEach { it.digest.fill(0) }
            snapshot.deleteRecursively()
            passphrase.fill('\u0000')
        }
    }

    fun restore(
        input: InputStream,
        passphrase: CharArray,
        existingVaultPassphrase: CharArray? = null,
        beforePublish: ((CharArray) -> Unit)? = null
    ): RestoreResult {
        val work = File(vaultRoot, ".recovery-${UUID.randomUUID()}")
        var publishedStage: File? = null
        var temporaryCatalog: File? = null
        var itemsToWipe: List<Item> = emptyList()
        var resolvedPassphrase: CharArray? = null
        var usedRecoveryCode = false
        var zipStream: ZipInputStream? = null
        var ownsPendingMarker = false
        var catalogPublished = false
        val pendingMarker = File(vaultRoot, ".${catalogName()}.restore-pending")
        try {
            ensureSafeRoot()
            recoverInterruptedRestore()
            cleanupTemporaryFiles(".recovery-", ".${catalogName()}.restore-")
            val existingCatalog = File(vaultRoot, catalogName())
            if (existingCatalog.exists()) {
                require(existingCatalog.isFile && !Files.isSymbolicLink(existingCatalog.toPath())) {
                    "Existing Vault catalogue is unsafe. Recovery will not overwrite it."
                }
                val unlock = (existingVaultPassphrase ?: passphrase).copyOf()
                val existing = try {
                    EncryptedVaultCatalogStore(existingCatalog, crypto, kind == VaultKind.ORIGINAL)
                        .load(unlock.copyOf())
                } finally {
                    unlock.fill('\u0000')
                }
                require(
                    existing.files.isEmpty() &&
                        existing.recycleBin.isEmpty() &&
                        existing.folders == VaultCatalog.DEFAULT_FOLDERS
                ) {
                    "A non-empty local Vault already exists. Recovery will not overwrite it."
                }
            }
            val existingStage = File(vaultRoot, stagedName())
            if (existingStage.exists()) {
                require(
                    existingStage.isDirectory &&
                        !Files.isSymbolicLink(existingStage.toPath()) &&
                        existingStage.listFiles().orEmpty().isEmpty()
                ) {
                    "Existing Vault encrypted files are present. Recovery will not overwrite them."
                }
            }
            if (!work.mkdirs()) throw IOException("Unable to create temporary recovery storage.")

            val zip = ZipInputStream(BufferedInputStream(input))
            zipStream = zip
            val first = zip.nextEntry ?: throw IOException("Recovery archive is empty.")
            require(first.name == MANIFEST) { "Recovery archive manifest is missing." }
            val manifest = DataInputStream(zip)
            val magic = ByteArray(MAGIC.size)
            manifest.readFully(magic)
            require(magic.contentEquals(MAGIC)) { "Unsupported recovery archive." }
            require(manifest.readInt() == VERSION) { "Unsupported recovery archive version." }
            require(manifest.readInt() == kind.ordinal) { "This recovery archive belongs to a different Vault." }
            val count = manifest.readInt()
            require(count in 1..MAX_ITEMS) { "Invalid recovery archive item count." }
            val parsed = ArrayList<Item>(count)
            var declaredTotalBytes = 0L
            repeat(count) {
                val path = manifest.readUTF()
                val size = manifest.readLong()
                val digestLength = manifest.readInt()
                require(size >= 0L && digestLength == SHA256_LENGTH) { "Invalid recovery manifest entry." }
                declaredTotalBytes = Math.addExact(declaredTotalBytes, size)
                require(declaredTotalBytes <= MAX_ARCHIVE_TOTAL_BYTES) { "Recovery archive exceeds the supported size." }
                require(path == "catalog.enc" || path == "recovery.enc" || path == "recovery-auth.enc" || path.matches(Regex("objects/[0-9a-fA-F-]{36}\\.vault"))) {
                    "Recovery archive contains an invalid path."
                }
                require(parsed.none { it.path == path }) { "Recovery archive contains duplicate entries." }
                parsed += Item(path, size, ByteArray(digestLength).also { manifest.readFully(it) })
            }
            require(parsed.firstOrNull()?.path == "catalog.enc" && parsed.any { it.path == "recovery.enc" }) {
                "Recovery catalogue or password envelope is missing."
            }
            itemsToWipe = parsed
            zip.closeEntry()

            val expected = parsed.associateBy { it.path }
            val seen = mutableSetOf<String>()
            var entry = zip.nextEntry
            while (entry != null) {
                val item = expected[entry.name] ?: throw IOException("Unexpected recovery archive entry.")
                require(seen.add(entry.name)) { "Recovery archive contains duplicate files." }
                val destination = File(work, entry.name)
                val parent = destination.parentFile!!
                if (!parent.exists() && !parent.mkdirs()) throw IOException("Unable to stage recovery file.")
                var bytes = 0L
                val digest = MessageDigest.getInstance("SHA-256")
                FileOutputStream(destination).use { out ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val read = zip.read(buffer)
                        if (read < 0) break
                        bytes = Math.addExact(bytes, read.toLong())
                        require(bytes <= item.size) { "Recovery archive entry is larger than declared." }
                        digest.update(buffer, 0, read)
                        out.write(buffer, 0, read)
                    }
                    out.fd.sync()
                }
                require(bytes == item.size && digest.digest().contentEquals(item.digest)) {
                    "Recovery archive integrity check failed."
                }
                zip.closeEntry()
                entry = zip.nextEntry
            }
            require(seen == expected.keys) { "Recovery archive is incomplete." }

            val stagedWork = File(work, "objects")
            val catalogFile = File(work, "catalog.enc")
            val directOpen = runCatching {
                EncryptedVaultCatalogStore(catalogFile, crypto, kind == VaultKind.ORIGINAL)
                    .load(passphrase.copyOf())
            }
            val catalog = if (directOpen.isSuccess) {
                resolvedPassphrase = passphrase.copyOf()
                directOpen.getOrThrow()
            } else {
                val recovered = decryptPassphrase(File(work, "recovery.enc"), passphrase.copyOf())
                resolvedPassphrase = recovered
                usedRecoveryCode = true
                EncryptedVaultCatalogStore(catalogFile, crypto, kind == VaultKind.ORIGINAL)
                    .load(recovered.copyOf())
            }
            val recoveryAuthFile = File(work, "recovery-auth.enc")
            if (recoveryAuthFile.isFile) {
                val authOutput = WipingByteArrayOutputStream()
                val expectedRecoveryHash = try {
                    FileInputStream(recoveryAuthFile).use { encrypted ->
                        crypto.decrypt(encrypted, authOutput, requireNotNull(resolvedPassphrase).copyOf())
                    }
                    authOutput.toByteArray()
                } finally {
                    authOutput.wipe()
                }
                val actualRecoveryHash = sha256(File(work, "recovery.enc"))
                try {
                    require(expectedRecoveryHash.contentEquals(actualRecoveryHash)) {
                        "Recovery code envelope authentication failed."
                    }
                } finally {
                    expectedRecoveryHash.fill(0)
                    actualRecoveryHash.fill(0)
                }
            }
            // Legacy version-1 ZIPs predate recovery-auth.enc. The Vault catalogue
            // and every referenced encrypted object are still authenticated below.
            val referencedIds = (catalog.files.mapNotNull { it.localEncryptedObjectId } +
                catalog.recycleBin.mapNotNull { it.file.localEncryptedObjectId }).toSet()
            val archiveIds = parsed.mapNotNull { item ->
                item.path.takeIf { it.startsWith("objects/") }
                    ?.removePrefix("objects/")?.removeSuffix(".vault")
            }.toSet()
            require(referencedIds == archiveIds) {
                "Recovery archive does not match the Vault catalogue. Original Vault data remains untouched."
            }
            referencedIds.forEach { id ->
                FileInputStream(safeObjectFile(stagedWork, id)).use { encrypted ->
                    crypto.decrypt(encrypted, NullOutputStream(), requireNotNull(resolvedPassphrase).copyOf())
                }
            }

            // Validate namespace/password safety after authenticating the backup, but
            // before deleting an empty catalogue or publishing any restored files.
            beforePublish?.invoke(requireNotNull(resolvedPassphrase).copyOf())

            val finalStage = File(vaultRoot, stagedName())
            if (referencedIds.isNotEmpty()) {
                // The old catalogue was authenticated as empty above. Remove it before
                // writing the marker so every interrupted state is recoverable without
                // mistaking that old empty catalogue for the new committed one.
                val oldEmptyCatalog = File(vaultRoot, catalogName())
                if (oldEmptyCatalog.exists() && !oldEmptyCatalog.delete()) {
                    throw IOException("Could not prepare the empty Vault for recovery.")
                }
                val catalogHash = sha256(catalogFile)
                try {
                    FileOutputStream(pendingMarker).use { markerOutput ->
                        markerOutput.write(catalogHash)
                        markerOutput.fd.sync()
                    }
                    ownsPendingMarker = true
                } finally {
                    catalogHash.fill(0)
                }
                try {
                    // work and vaultRoot share the same private filesystem, so this is an
                    // atomic directory move and does not require a second copy of large videos.
                    if (finalStage.exists()) {
                        require(
                            finalStage.isDirectory &&
                                !Files.isSymbolicLink(finalStage.toPath()) &&
                                finalStage.listFiles().orEmpty().isEmpty()
                        ) { "Existing Vault encrypted files are present. Recovery will not overwrite them." }
                        if (!finalStage.delete()) throw IOException("Could not replace the empty Vault storage directory.")
                    }
                    Files.move(stagedWork.toPath(), finalStage.toPath(), StandardCopyOption.ATOMIC_MOVE)
                    publishedStage = finalStage
                } catch (failure: Exception) {
                    throw IOException("Could not safely publish restored Vault files.", failure)
                }
            }

            val targetCatalog = File(vaultRoot, catalogName())
            val tempCatalog = File(vaultRoot, ".${catalogName()}.restore-${UUID.randomUUID()}")
            temporaryCatalog = tempCatalog
            FileInputStream(catalogFile).use { src ->
                FileOutputStream(tempCatalog).use { dst -> src.copyTo(dst); dst.fd.sync() }
            }
            try {
                if (targetCatalog.exists() && !targetCatalog.delete()) {
                    throw IOException("Could not replace the authenticated empty Vault catalogue.")
                }
                Files.move(tempCatalog.toPath(), targetCatalog.toPath(), StandardCopyOption.ATOMIC_MOVE)
                catalogPublished = true
                temporaryCatalog = null
                runCatching { pendingMarker.delete() }
            } catch (failure: Exception) {
                throw IOException("Could not safely publish the recovered Vault catalogue.", failure)
            }
            val returnedPassphrase = requireNotNull(resolvedPassphrase)
            resolvedPassphrase = null
            return RestoreResult(parsed.size, parsed.sumOf { it.size }, returnedPassphrase, usedRecoveryCode)
        } finally {
            runCatching { zipStream?.close() }
            itemsToWipe.forEach { it.digest.fill(0) }
            resolvedPassphrase?.fill('\u0000')
            temporaryCatalog?.delete()
            if (!catalogPublished) {
                publishedStage?.deleteRecursively()
                if (ownsPendingMarker) pendingMarker.delete()
            }
            work.deleteRecursively()
            passphrase.fill('\u0000')
            existingVaultPassphrase?.fill('\u0000')
        }
    }

    /**
     * Resolves an interrupted two-part publish. The marker contains the expected
     * encrypted catalogue hash, so only an uncommitted stage from this recovery
     * transaction is cleaned up; unrelated or mismatched data is preserved.
     */
    fun recoverInterruptedRestore() {
        ensureSafeRoot()
        val marker = File(vaultRoot, ".${catalogName()}.restore-pending")
        if (!marker.exists()) return
        require(marker.isFile && !Files.isSymbolicLink(marker.toPath())) {
            "An interrupted Vault recovery marker is unsafe. Existing data was preserved."
        }
        val catalog = File(vaultRoot, catalogName())
        val staged = File(vaultRoot, stagedName())
        if (marker.length() != SHA256_LENGTH.toLong()) {
            if (!catalog.exists() && !staged.exists()) {
                marker.delete()
                return
            }
            throw IOException("An interrupted Vault recovery marker is invalid. Existing data was preserved.")
        }
        val expectedHash = marker.readBytes()
        try {
            if (catalog.exists()) {
                require(catalog.isFile && !Files.isSymbolicLink(catalog.toPath())) {
                    "An interrupted Vault recovery found an unsafe catalogue. Existing data was preserved."
                }
                require(staged.isDirectory && !Files.isSymbolicLink(staged.toPath())) {
                    "An interrupted Vault recovery is missing staged files. Existing data was preserved."
                }
                val actualHash = sha256(catalog)
                try {
                    require(actualHash.contentEquals(expectedHash)) {
                        "An interrupted Vault recovery found inconsistent data. Existing files were preserved."
                    }
                } finally {
                    actualHash.fill(0)
                }
            } else {
                if (staged.exists()) {
                    require(staged.isDirectory && !Files.isSymbolicLink(staged.toPath())) {
                        "An interrupted Vault recovery found unsafe staged storage. Existing data was preserved."
                    }
                    staged.deleteRecursively()
                }
            }
            if (marker.exists() && !marker.delete()) {
                throw IOException("Could not clear the interrupted Vault recovery marker.")
            }
        } finally {
            expectedHash.fill(0)
        }
    }

    private fun cleanupTemporaryFiles(vararg prefixes: String) {
        vaultRoot.listFiles()?.forEach { file ->
            if (prefixes.any { prefix -> file.name.startsWith(prefix) } && !Files.isSymbolicLink(file.toPath())) {
                file.deleteRecursively()
            }
        }
    }

    private fun ensureSafeRoot() {
        if (!vaultRoot.exists() && !vaultRoot.mkdirs()) throw IOException("Unable to create Vault storage.")
        require(vaultRoot.isDirectory && !Files.isSymbolicLink(vaultRoot.toPath())) {
            "Vault storage location is not a safe directory."
        }
    }

    private fun catalogName() = if (kind == VaultKind.ORIGINAL) "catalog.enc" else "decoy_catalog.enc"
    private fun stagedName() = if (kind == VaultKind.ORIGINAL) "staged" else "decoy_staged"

    private fun safeObjectFile(directory: File, id: String): File {
        val canonical = try { UUID.fromString(id).toString() } catch (e: Exception) {
            throw IllegalArgumentException("Invalid encrypted Vault object ID.", e)
        }
        require(canonical == id.lowercase()) { "Invalid encrypted Vault object ID." }
        val file = File(directory, "${canonical}.vault")
        require(file.canonicalFile.parentFile == directory.canonicalFile) { "Vault object path is unsafe." }
        return file
    }

    private fun createRecoveryCode(): String {
        val bytes = ByteArray(16).also(SecureRandom()::nextBytes)
        return try { bytes.joinToString("") { "%02x".format(it.toInt() and 0xff) } } finally { bytes.fill(0) }
    }

    private fun encryptPassphrase(passphrase: CharArray, recoveryCode: String, destination: File) {
        val encoded = StandardCharsets.UTF_8.newEncoder().encode(CharBuffer.wrap(passphrase))
        val bytes = ByteArray(encoded.remaining())
        try {
            encoded.get(bytes)
            FileOutputStream(destination).use { output ->
                crypto.encrypt(bytes.inputStream(), output, recoveryCode.toCharArray())
                output.fd.sync()
            }
        } finally {
            bytes.fill(0)
            if (encoded.hasArray()) encoded.array().fill(0)
        }
    }

    private fun encryptBytes(bytes: ByteArray, passphrase: CharArray, destination: File) {
        try {
            FileOutputStream(destination).use { output ->
                crypto.encrypt(ByteArrayInputStream(bytes), output, passphrase)
                output.fd.sync()
            }
        } finally {
            passphrase.fill(Char.MIN_VALUE)
        }
    }

    private fun decryptPassphrase(envelope: File, recoveryCode: CharArray): CharArray {
        val output = WipingByteArrayOutputStream()
        try {
            FileInputStream(envelope).use { encrypted ->
                crypto.decrypt(encrypted, output, recoveryCode)
            }
            val bytes = output.toByteArray()
            try {
                val decoded = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes))
                val chars = CharArray(decoded.remaining())
                decoded.get(chars)
                if (decoded.hasArray()) decoded.array().fill('\u0000')
                require(chars.size in 6..128) { "Recovery password envelope is invalid." }
                return chars
            } finally {
                bytes.fill(0)
            }
        } finally {
            output.wipe()
            recoveryCode.fill('\u0000')
        }
    }

    private class WipingByteArrayOutputStream : java.io.ByteArrayOutputStream() {
        fun wipe() {
            buf.fill(0)
            reset()
        }
    }

    private fun copyFile(source: File, destination: File) {
        val parent = destination.parentFile
            ?: throw IOException("Backup snapshot directory is unavailable.")
        if (!parent.isDirectory && !parent.mkdirs()) throw IOException("Unable to create backup snapshot directory.")
        FileInputStream(source).use { input ->
            FileOutputStream(destination).use { output ->
                input.copyTo(output)
                output.fd.sync()
            }
        }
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
        }
        return digest.digest()
    }

    private class NullOutputStream : OutputStream() {
        override fun write(value: Int) = Unit
        override fun write(buffer: ByteArray, offset: Int, length: Int) = Unit
    }

    private companion object {
        const val MANIFEST = "manifest.bin"
        const val VERSION = 1
        const val MAX_ITEMS = 100_000
        const val MAX_ARCHIVE_TOTAL_BYTES = 100L * 1024 * 1024 * 1024
        const val SHA256_LENGTH = 32
        val MAGIC = "HABIBVAULTRECOVERY".toByteArray(Charsets.US_ASCII)
    }
}
