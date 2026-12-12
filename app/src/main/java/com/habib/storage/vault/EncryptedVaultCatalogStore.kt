package com.habib.storage.vault

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

/**
 * Private, encrypted index for Vault files and their independent remote replicas.
 *
 * The plaintext catalogue exists only in memory while unlocked. The persisted
 * file is always wrapped by VaultFileCrypto. A separate store file and password
 * must be used for a decoy catalogue; callers must never merge real and decoy data.
 */
data class VaultCatalog(
    val files: List<VaultCatalogFile> = emptyList()
) {
    init {
        require(files.map { it.fileId }.distinct().size == files.size) {
            "Vault catalogue contains duplicate file IDs."
        }
    }
}

data class VaultCatalogFile(
    val fileId: String = UUID.randomUUID().toString(),
    val encryptedName: String,
    val encryptedFolder: String? = null,
    val encryptedMimeType: String? = null,
    val createdAtEpochMillis: Long,
    val originalSizeBytes: Long,
    val encryptedObjectSizeBytes: Long,
    /** HMAC of normalized content, keyed with a vault-derived secret; never a plain hash. */
    val contentFingerprintHmac: ByteArray? = null,
    val destinations: List<VaultDestinationCopy> = emptyList()
) {
    init {
        require(fileId.isNotBlank())
        require(encryptedName.isNotBlank())
        require(createdAtEpochMillis >= 0)
        require(originalSizeBytes >= 0)
        require(encryptedObjectSizeBytes >= 0)
        require(contentFingerprintHmac == null || contentFingerprintHmac.size == 32)
        require(destinations.map { it.accountId }.distinct().size == destinations.size) {
            "A file can have only one copy record per destination account."
        }
    }
}

enum class VaultRemoteCopyStatus {
    QUEUED, UPLOADING, VERIFIED, FAILED, DELETED, MISSING
}

data class VaultDestinationCopy(
    /** Stable opaque ID from CloudAccount.id; display labels stay outside this catalogue. */
    val accountId: String,
    val remoteObjectId: String?,
    val status: VaultRemoteCopyStatus,
    val uploadedBytes: Long = 0,
    val actualRemoteSizeBytes: Long? = null,
    val lastVerifiedAtEpochMillis: Long? = null,
    val lastErrorCode: String? = null
) {
    init {
        require(accountId.isNotBlank())
        require(uploadedBytes >= 0)
        require(actualRemoteSizeBytes == null || actualRemoteSizeBytes >= 0)
        require(lastVerifiedAtEpochMillis == null || lastVerifiedAtEpochMillis >= 0)
        require(status != VaultRemoteCopyStatus.VERIFIED ||
            (remoteObjectId != null && actualRemoteSizeBytes != null && lastVerifiedAtEpochMillis != null)) {
            "A verified copy must have a remote ID, confirmed size, and verification time."
        }
    }
}

/** Current confirmed usage only. Deleted-byte history is intentionally not stored. */
data class VaultDestinationUsage(
    val accountId: String,
    val verifiedFileCount: Int,
    val storedBytes: Long
)

object VaultCatalogMutations {
    /** Adds or replaces one file record without changing other files. */
    fun putFile(catalog: VaultCatalog, file: VaultCatalogFile): VaultCatalog =
        VaultCatalog(catalog.files.filterNot { it.fileId == file.fileId } + file)

    /**
     * Removes only one remote replica record after the provider confirms deletion.
     * The local encrypted original and every other destination copy remain intact.
     */
    fun removeConfirmedRemoteCopy(
        catalog: VaultCatalog,
        fileId: String,
        accountId: String
    ): VaultCatalog {
        require(fileId.isNotBlank() && accountId.isNotBlank())
        return VaultCatalog(
            catalog.files.map { file ->
                if (file.fileId == fileId) {
                    file.copy(destinations = file.destinations.filterNot { it.accountId == accountId })
                } else file
            }
        )
    }

    /** Removes the local Vault entry; callers must separately complete remote deletions first. */
    fun removeLocalEntry(catalog: VaultCatalog, fileId: String): VaultCatalog =
        VaultCatalog(catalog.files.filterNot { it.fileId == fileId })
}

object VaultCatalogUsage {
    fun byDestination(catalog: VaultCatalog): List<VaultDestinationUsage> {
        val totals = linkedMapOf<String, Pair<Int, Long>>()
        catalog.files.forEach { file ->
            file.destinations.filter { it.status == VaultRemoteCopyStatus.VERIFIED }.forEach { copy ->
                val size = requireNotNull(copy.actualRemoteSizeBytes)
                val previous = totals[copy.accountId] ?: (0 to 0L)
                totals[copy.accountId] = (previous.first + 1) to Math.addExact(previous.second, size)
            }
        }
        return totals.map { (id, total) -> VaultDestinationUsage(id, total.first, total.second) }
    }
}

/**
 * Atomic encrypted catalogue persistence. Mutations are serialized per store instance.
 * The temp file is in the same directory so rename is atomic on supported filesystems.
 */
class EncryptedVaultCatalogStore(
    private val catalogFile: File,
    private val crypto: VaultFileCrypto = VaultFileCrypto()
) {
    @Synchronized
    fun load(passphrase: CharArray): VaultCatalog {
        if (!catalogFile.exists()) {
            passphrase.fill(0.toChar())
            return VaultCatalog()
        }
        val encrypted = catalogFile.readBytes()
        val plaintext = ByteArrayOutputStream()
        try {
            crypto.decrypt(ByteArrayInputStream(encrypted), plaintext, passphrase)
            return decode(plaintext.toByteArray())
        } finally {
            encrypted.fill(0)
            val bytes = plaintext.toByteArray()
            bytes.fill(0)
        }
    }

    @Synchronized
    fun save(catalog: VaultCatalog, passphrase: CharArray) {
        val parent = catalogFile.absoluteFile.parentFile
            ?: throw IOException("Catalogue directory is unavailable.")
        if (!parent.exists() && !parent.mkdirs()) {
            passphrase.fill(0.toChar())
            throw IOException("Could not create the Vault catalogue directory.")
        }
        val plain = encode(catalog)
        val temp = File(parent, catalogFile.name + ".tmp")
        try {
            temp.outputStream().buffered().use { output ->
                crypto.encrypt(ByteArrayInputStream(plain), output, passphrase)
            }
            try {
                Files.move(
                    temp.toPath(), catalogFile.toPath(),
                    StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING
                )
            } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                Files.move(temp.toPath(), catalogFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } catch (error: Exception) {
            temp.delete()
            throw error
        } finally {
            plain.fill(0)
            passphrase.fill(0.toChar())
        }
    }

    private fun encode(catalog: VaultCatalog): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.writeInt(MAGIC)
            out.writeInt(FORMAT_VERSION)
            out.writeInt(catalog.files.size)
            catalog.files.forEach { file ->
                out.writeString(file.fileId)
                out.writeString(file.encryptedName)
                out.writeNullableString(file.encryptedFolder)
                out.writeNullableString(file.encryptedMimeType)
                out.writeLong(file.createdAtEpochMillis)
                out.writeLong(file.originalSizeBytes)
                out.writeLong(file.encryptedObjectSizeBytes)
                out.writeNullableBytes(file.contentFingerprintHmac)
                out.writeInt(file.destinations.size)
                file.destinations.forEach { copy ->
                    out.writeString(copy.accountId)
                    out.writeNullableString(copy.remoteObjectId)
                    out.writeInt(copy.status.ordinal)
                    out.writeLong(copy.uploadedBytes)
                    out.writeNullableLong(copy.actualRemoteSizeBytes)
                    out.writeNullableLong(copy.lastVerifiedAtEpochMillis)
                    out.writeNullableString(copy.lastErrorCode)
                }
            }
        }
        return bytes.toByteArray()
    }

    private fun decode(bytes: ByteArray): VaultCatalog {
        try {
            DataInputStream(ByteArrayInputStream(bytes)).use { input ->
            if (input.readInt() != MAGIC) throw IOException("Invalid encrypted Vault catalogue.")
            val version = input.readInt()
            if (version != FORMAT_VERSION) throw IOException("Unsupported Vault catalogue version: $version")
            val fileCount = input.readBoundedCount(MAX_FILES, "file")
            val files = ArrayList<VaultCatalogFile>(fileCount)
            repeat(fileCount) {
                val fileId = input.readString()
                val name = input.readString()
                val folder = input.readNullableString()
                val mime = input.readNullableString()
                val created = input.readLong()
                val originalSize = input.readLong()
                val encryptedSize = input.readLong()
                val fingerprint = input.readNullableBytes(32)
                if (fingerprint != null && fingerprint.size != 32) throw IOException("Invalid content fingerprint.")
                val copyCount = input.readBoundedCount(MAX_DESTINATIONS_PER_FILE, "destination")
                val copies = ArrayList<VaultDestinationCopy>(copyCount)
                repeat(copyCount) {
                    val accountId = input.readString()
                    val remoteId = input.readNullableString()
                    val ordinal = input.readInt()
                    val status = VaultRemoteCopyStatus.values().getOrNull(ordinal)
                        ?: throw IOException("Invalid remote-copy status.")
                    val uploaded = input.readLong()
                    val remoteSize = input.readNullableLong()
                    val verifiedAt = input.readNullableLong()
                    val error = input.readNullableString()
                    copies += VaultDestinationCopy(
                        accountId, remoteId, status, uploaded, remoteSize, verifiedAt, error
                    )
                }
                files += VaultCatalogFile(
                    fileId, name, folder, mime, created, originalSize,
                    encryptedSize, fingerprint, copies
                )
            }
            if (input.read() != -1) throw IOException("Unexpected trailing catalogue data.")
            return VaultCatalog(files)
            }
        } catch (error: EOFException) {
            throw IOException("Vault catalogue is truncated.", error)
        } finally {
            bytes.fill(0)
        }
    }

    private fun DataOutputStream.writeString(value: String) {
        val encoded = value.toByteArray(Charsets.UTF_8)
        require(encoded.size <= MAX_STRING_BYTES) { "Catalogue field is too large." }
        writeInt(encoded.size)
        write(encoded)
        encoded.fill(0)
    }

    private fun DataInputStream.readString(): String {
        val size = readInt()
        if (size !in 1..MAX_STRING_BYTES) throw IOException("Invalid catalogue string length.")
        val encoded = ByteArray(size)
        readFully(encoded)
        return try { encoded.toString(Charsets.UTF_8) } finally { encoded.fill(0) }
    }

    private fun DataOutputStream.writeNullableString(value: String?) {
        writeBoolean(value != null)
        if (value != null) writeString(value)
    }

    private fun DataInputStream.readNullableString(): String? =
        if (readBoolean()) readString() else null

    private fun DataOutputStream.writeNullableLong(value: Long?) {
        writeBoolean(value != null)
        if (value != null) writeLong(value)
    }

    private fun DataInputStream.readNullableLong(): Long? =
        if (readBoolean()) readLong() else null

    private fun DataOutputStream.writeNullableBytes(value: ByteArray?) {
        writeBoolean(value != null)
        if (value != null) {
            require(value.size <= MAX_STRING_BYTES)
            writeInt(value.size)
            write(value)
        }
    }

    private fun DataInputStream.readNullableBytes(maxSize: Int): ByteArray? {
        if (!readBoolean()) return null
        val size = readInt()
        if (size !in 1..maxSize) throw IOException("Invalid catalogue binary field length.")
        return ByteArray(size).also(::readFully)
    }

    private fun DataInputStream.readBoundedCount(max: Int, label: String): Int {
        val count = readInt()
        if (count !in 0..max) throw IOException("Invalid catalogue $label count.")
        return count
    }

    companion object {
        private const val MAGIC = 0x48424331 // HBC1
        private const val FORMAT_VERSION = 1
        private const val MAX_FILES = 100_000
        private const val MAX_DESTINATIONS_PER_FILE = 128
        private const val MAX_STRING_BYTES = 1_048_576
    }
}
