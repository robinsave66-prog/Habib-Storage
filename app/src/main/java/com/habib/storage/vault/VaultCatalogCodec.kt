package com.habib.storage.vault

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.nio.ByteBuffer
import java.util.UUID
import java.nio.charset.CodingErrorAction

/** Stable binary codec. Keep field order and version gates backward-compatible. */
internal object VaultCatalogCodec {
    fun encode(catalog: VaultCatalog): ByteArray {
        val bytes = WipingByteArrayOutputStream()
        try {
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
                        out.writeLong(copy.accountGeneration)
                    }
                    out.writeNullableLong(file.automaticEnrollmentGenerationAtAdd)
                    out.writeNullableString(file.localEncryptedObjectId)
                }
                out.writeInt(catalog.folders.size)
                catalog.folders.forEach { folder -> out.writeString(folder) }
                out.writeBoolean(catalog.uploadsAllowed)
                out.writeInt(catalog.recycleBin.size)
                catalog.recycleBin.forEach { entry ->
                    val file = entry.file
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
                        out.writeLong(copy.accountGeneration)
                    }
                    out.writeNullableLong(file.automaticEnrollmentGenerationAtAdd)
                    out.writeNullableString(file.localEncryptedObjectId)
                    out.writeNullableString(entry.originalFolder)
                    out.writeLong(entry.deletedAtEpochMillis)
                }
                out.writeString(catalog.vaultId)
            }
            return bytes.copyBytes()
        } finally {
            bytes.wipe()
        }
    }

    fun decode(bytes: ByteArray): VaultCatalog {
        try {
            DataInputStream(ByteArrayInputStream(bytes)).use { input ->
            if (input.readInt() != MAGIC) throw IOException("Invalid encrypted Vault catalogue.")
            val version = input.readInt()
            if (version !in MIN_SUPPORTED_FORMAT_VERSION..FORMAT_VERSION) {
                throw IOException("Unsupported Vault catalogue version: $version")
            }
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
                    val accountGeneration = if (version >= 7) input.readLong() else 0L
                    copies += VaultDestinationCopy(
                        accountId, remoteId, status, uploaded, remoteSize, verifiedAt, error, accountGeneration
                    )
                }
                val automaticGeneration = if (version >= 2) input.readNullableLong() else null
                val localEncryptedObjectId = if (version >= 3) input.readNullableString() else null
                files += VaultCatalogFile(
                    fileId, name, folder, mime, created, originalSize,
                    encryptedSize, fingerprint, copies, automaticGeneration, localEncryptedObjectId
                )
            }
            val folders = if (version >= 4) {
                val folderCount = input.readBoundedCount(MAX_FOLDERS, "folder")
                val storedFolders = buildList(folderCount) { repeat(folderCount) { add(input.readString()) } }
                // Some format-v4+ catalogues were written before the five required
                // folders were guaranteed. Add only missing defaults in memory while
                // preserving every stored custom/nested path and its original order.
                storedFolders + VaultCatalog.DEFAULT_FOLDERS.filterNot { it in storedFolders }
            } else {
                VaultCatalog.DEFAULT_FOLDERS
            }
            val uploadsAllowed = if (version >= 5) input.readBoolean() else true
            val recycleBin = if (version >= 6) {
                val count = input.readBoundedCount(MAX_FILES, "recycle-bin entry")
                buildList(count) {
                    repeat(count) {
                        val fileId = input.readString()
                        val name = input.readString()
                        val folder = input.readNullableString()
                        val mime = input.readNullableString()
                        val created = input.readLong()
                        val originalSize = input.readLong()
                        val encryptedSize = input.readLong()
                        val fingerprint = input.readNullableBytes(32)
                        if (fingerprint != null && fingerprint.size != 32) {
                            throw IOException("Invalid recycle-bin content fingerprint.")
                        }
                        val copyCount = input.readBoundedCount(MAX_DESTINATIONS_PER_FILE, "recycle-bin destination")
                        val copies = buildList(copyCount) {
                            repeat(copyCount) {
                                val accountId = input.readString()
                                val remoteId = input.readNullableString()
                                val ordinal = input.readInt()
                                val status = VaultRemoteCopyStatus.values().getOrNull(ordinal)
                                    ?: throw IOException("Invalid recycle-bin remote-copy status.")
                                val uploaded = input.readLong()
                                val remoteSize = input.readNullableLong()
                                val verifiedAt = input.readNullableLong()
                                val lastError = input.readNullableString()
                                val accountGeneration = if (version >= 7) input.readLong() else 0L
                                add(VaultDestinationCopy(
                                    accountId, remoteId, status, uploaded,
                                    remoteSize, verifiedAt, lastError, accountGeneration
                                ))
                            }
                        }
                        val automaticGeneration = input.readNullableLong()
                        val localObjectId = input.readNullableString()
                        val originalFolder = input.readNullableString()
                        val deletedAt = input.readLong()
                        val file = VaultCatalogFile(
                            fileId, name, folder, mime, created, originalSize, encryptedSize,
                            fingerprint, copies, automaticGeneration, localObjectId
                        )
                        add(VaultRecycleBinEntry(file, originalFolder, deletedAt))
                    }
                }
            } else emptyList()
            val vaultId = if (version >= 8) input.readString() else UUID.randomUUID().toString()
            if (input.read() != -1) throw IOException("Unexpected trailing catalogue data.")
            return VaultCatalog(files, folders, uploadsAllowed, recycleBin, vaultId)
            }
        } catch (error: EOFException) {
            throw IOException("Vault catalogue is truncated.", error)
        } finally {
            bytes.fill(0)
        }
    }

    internal fun needsIdentityMigration(bytes: ByteArray): Boolean {
        if (bytes.size < 8) throw IOException("Vault catalogue is truncated.")
        DataInputStream(ByteArrayInputStream(bytes)).use { input ->
            if (input.readInt() != MAGIC) throw IOException("Invalid encrypted Vault catalogue.")
            val version = input.readInt()
            if (version !in MIN_SUPPORTED_FORMAT_VERSION..FORMAT_VERSION) {
                throw IOException("Unsupported Vault catalogue version: $version")
            }
            return version < 8
        }
    }

    private fun DataOutputStream.writeString(value: String) {
        val encoded = value.toByteArray(Charsets.UTF_8)
        try {
            require(encoded.size <= MAX_STRING_BYTES) { "Catalogue field is too large." }
            writeInt(encoded.size)
            write(encoded)
        } finally {
            encoded.fill(0)
        }
    }

    private fun DataInputStream.readString(): String {
        val size = readInt()
        if (size !in 1..MAX_STRING_BYTES) throw IOException("Invalid catalogue string length.")
        val encoded = ByteArray(size)
        return try {
            readFully(encoded)
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(encoded))
                .toString()
        } catch (error: java.nio.charset.CharacterCodingException) {
            throw IOException("Invalid UTF-8 in Vault catalogue.", error)
        } finally {
            encoded.fill(0)
        }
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

    private const val MAGIC = 0x48424331 // HBC1
    private const val MIN_SUPPORTED_FORMAT_VERSION = 1
    private const val FORMAT_VERSION = 8
    private const val MAX_FILES = 100_000
    private const val MAX_FOLDERS = 20_000
    private const val MAX_DESTINATIONS_PER_FILE = 128
    private const val MAX_STRING_BYTES = 1_048_576
}

internal class WipingByteArrayOutputStream : ByteArrayOutputStream() {
    fun copyBytes(): ByteArray = toByteArray()
    fun wipe() {
        buf.fill(0)
        reset()
    }
}
