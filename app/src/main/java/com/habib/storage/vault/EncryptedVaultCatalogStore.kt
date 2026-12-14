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
import java.nio.file.StandardOpenOption
import java.nio.channels.FileChannel
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Private, encrypted index for Vault files and their independent remote replicas.
 *
 * The plaintext catalogue exists only in memory while unlocked. The persisted
 * file is always wrapped by VaultFileCrypto. A separate store file and password
 * must be used for a decoy catalogue; callers must never merge real and decoy data.
 */
data class VaultCatalog(
    val files: List<VaultCatalogFile> = emptyList(),
    val folders: List<String> = DEFAULT_FOLDERS,
    /** False for a decoy Vault; blocks both manual and automatic upload paths. */
    val uploadsAllowed: Boolean = true
) {
    init {
        require(files.map { it.fileId }.distinct().size == files.size) {
            "Vault catalogue contains duplicate file IDs."
        }
        require(folders.distinct().size == folders.size) { "Vault catalogue contains duplicate folders." }
        require(folders.all(::isValidVaultFolderPath)) { "Vault catalogue contains an invalid folder path." }
        require(DEFAULT_FOLDERS.all { it in folders }) { "Required Vault folders are missing." }
    }

    companion object {
        val DEFAULT_FOLDERS = listOf("Pictures", "Videos", "Audio", "Files", "Apps")
    }
}

private fun isValidVaultFolderPath(path: String): Boolean =
    path.isNotBlank() && path.length <= 1024 && !path.startsWith("/") &&
        !path.endsWith("/") && path.split('/').all { segment ->
            segment.isNotBlank() && segment != "." && segment != ".." &&
                segment.none { it == '\\' || it == '\u0000' }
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
    val destinations: List<VaultDestinationCopy> = emptyList(),
    /** Null means manual-only/legacy; otherwise the automatic generation active when added. */
    val automaticEnrollmentGenerationAtAdd: Long? = null,
    /** Opaque app-private encrypted staged-file ID; never a public path or plaintext filename. */
    val localEncryptedObjectId: String? = null
) {
    init {
        require(fileId.isNotBlank())
        require(encryptedName.isNotBlank())
        require(createdAtEpochMillis >= 0)
        require(originalSizeBytes >= 0)
        require(encryptedObjectSizeBytes >= 0)
        require(contentFingerprintHmac == null || contentFingerprintHmac.size == 32)
        require(automaticEnrollmentGenerationAtAdd == null || automaticEnrollmentGenerationAtAdd >= 1L)
        require(localEncryptedObjectId == null || localEncryptedObjectId.isNotBlank())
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
        catalog.copy(files = catalog.files.filterNot { it.fileId == file.fileId } + file)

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
        return catalog.copy(
            files = catalog.files.map { file ->
                if (file.fileId == fileId) {
                    file.copy(destinations = file.destinations.filterNot { it.accountId == accountId })
                } else file
            }
        )
    }

    fun createFolder(catalog: VaultCatalog, parentPath: String?, name: String): VaultCatalog {
        val cleanName = name.trim()
        require(cleanName.isNotEmpty() && cleanName.length <= 80)
        require(cleanName.none { it == '/' || it == '\\' || it == '\u0000' })
        val path = listOfNotNull(parentPath?.takeIf { it.isNotBlank() }, cleanName).joinToString("/")
        require(isValidVaultFolderPath(path))
        require(path !in catalog.folders) { "A folder with this name already exists." }
        require(parentPath == null || parentPath in catalog.folders) { "Parent folder does not exist." }
        return catalog.copy(folders = catalog.folders + path)
    }

    fun moveFile(catalog: VaultCatalog, fileId: String, destinationPath: String): VaultCatalog {
        require(destinationPath in catalog.folders) { "Destination folder does not exist." }
        require(catalog.files.any { it.fileId == fileId }) { "Vault file does not exist." }
        return catalog.copy(files = catalog.files.map {
            if (it.fileId == fileId) it.copy(encryptedFolder = destinationPath) else it
        })
    }

    /** Creates a second catalogue entry sharing the same immutable encrypted object. */
    fun copyFile(catalog: VaultCatalog, fileId: String, destinationPath: String): VaultCatalog {
        require(destinationPath in catalog.folders) { "Destination folder does not exist." }
        val source = catalog.files.firstOrNull { it.fileId == fileId }
            ?: throw IllegalArgumentException("Vault file does not exist.")
        val copy = source.copy(
            fileId = UUID.randomUUID().toString(),
            encryptedFolder = destinationPath,
            destinations = emptyList(),
            automaticEnrollmentGenerationAtAdd = null,
            encryptedName = copiedName(source.encryptedName, catalog.files.filter { it.encryptedFolder == destinationPath }.map { it.encryptedName }.toSet())
        )
        return catalog.copy(files = catalog.files + copy)
    }

    /** Removes the local Vault entry; callers must separately retain shared objects and complete remote deletions first. */
    fun removeLocalEntry(catalog: VaultCatalog, fileId: String): VaultCatalog =
        catalog.copy(files = catalog.files.filterNot { it.fileId == fileId })

    fun deleteFolder(catalog: VaultCatalog, path: String, recursive: Boolean): VaultCatalog {
        require(path in catalog.folders && path !in VaultCatalog.DEFAULT_FOLDERS) {
            "Required Vault folders cannot be deleted."
        }
        val descendants = catalog.folders.filter { it == path || it.startsWith("$path/") }
        require(recursive || descendants.size == 1) { "Folder is not empty." }
        require(catalog.files.none { file -> file.encryptedFolder in descendants }) {
            "Move or delete the folder's files first."
        }
        return catalog.copy(folders = catalog.folders - descendants.toSet())
    }

    private fun copiedName(name: String, existing: Set<String>): String {
        if (name !in existing) return name
        val dot = name.lastIndexOf('.').takeIf { it > 0 } ?: name.length
        val stem = name.substring(0, dot)
        val extension = name.substring(dot)
        var suffix = 1
        while ("$stem (copy $suffix)$extension" in existing) suffix++
        return "$stem (copy $suffix)$extension"
    }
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
 * Atomic encrypted catalogue persistence. Mutations are serialized across store instances and app processes.
 * The temp file is in the same directory so rename is atomic on supported filesystems.
 */
class EncryptedVaultCatalogStore(
    private val catalogFile: File,
    private val crypto: VaultFileCrypto = VaultFileCrypto(),
    /** Policy applied when this namespace has not been initialized yet. */
    private val uploadsAllowedIfNew: Boolean = true
) {
    fun load(passphrase: CharArray): VaultCatalog {
        try {
            return withCatalogLock(createParent = false) {
                if (!catalogFile.isFile) return@withCatalogLock VaultCatalog(uploadsAllowed = uploadsAllowedIfNew)
                val encrypted = catalogFile.readBytes()
                if (encrypted.size > MAX_CATALOG_FILE_BYTES) {
                    encrypted.fill(0)
                    throw IOException("Vault catalogue exceeds the supported size.")
                }
                val plaintext = WipingByteArrayOutputStream()
                try {
                    crypto.decrypt(ByteArrayInputStream(encrypted), plaintext, passphrase)
                    val decodedBytes = plaintext.copyBytes()
                    try {
                        VaultCatalogCodec.decode(decodedBytes)
                    } finally {
                        decodedBytes.fill(0)
                    }
                } finally {
                    encrypted.fill(0)
                    plaintext.wipe()
                }
            }
        } finally {
            passphrase.fill(0.toChar())
        }
    }

    /**
     * Atomically inserts or replaces one newly imported Vault file while holding
     * the catalogue lock for the complete read-modify-write transaction.
     */
    fun putFile(file: VaultCatalogFile, passphrase: CharArray) {
        var encrypted: ByteArray? = null
        var decoded: ByteArray? = null
        var plaintext: ByteArray? = null
        var temp: File? = null
        try {
            withCatalogLock(createParent = true) {
                val existing = if (catalogFile.isFile) {
                    encrypted = catalogFile.readBytes()
                    if (requireNotNull(encrypted).size > MAX_CATALOG_FILE_BYTES) {
                        throw IOException("Vault catalogue exceeds the supported size.")
                    }
                    val output = WipingByteArrayOutputStream()
                    val decryptPassphrase = passphrase.copyOf()
                    try {
                        crypto.decrypt(
                            ByteArrayInputStream(requireNotNull(encrypted)),
                            output,
                            decryptPassphrase
                        )
                        decoded = output.copyBytes()
                        VaultCatalogCodec.decode(requireNotNull(decoded))
                    } finally {
                        // VaultFileCrypto consumes and wipes the supplied buffer.
                        // Keep the original buffer intact for encrypting the updated catalogue.
                        decryptPassphrase.fill(0.toChar())
                        output.wipe()
                    }
                } else {
                    VaultCatalog(uploadsAllowed = uploadsAllowedIfNew)
                }
                val updated = VaultCatalogMutations.putFile(existing, file)
                val parent = requireNotNull(catalogFile.absoluteFile.parentFile)
                plaintext = VaultCatalogCodec.encode(updated)
                val tempFile = File(parent, catalogFile.name + ".tmp")
                temp = tempFile
                FileOutputStream(tempFile).use { output ->
                    crypto.encrypt(ByteArrayInputStream(requireNotNull(plaintext)), output, passphrase)
                    output.fd.sync()
                }
                try {
                    Files.move(
                        tempFile.toPath(), catalogFile.toPath(),
                        StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING
                    )
                } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                    Files.move(
                        tempFile.toPath(), catalogFile.toPath(),
                        StandardCopyOption.REPLACE_EXISTING
                    )
                }
                temp = null
            }
        } finally {
            encrypted?.fill(0)
            decoded?.fill(0)
            plaintext?.fill(0)
            temp?.delete()
            passphrase.fill(0.toChar())
        }
    }

    fun save(catalog: VaultCatalog, passphrase: CharArray) {
        var plaintext: ByteArray? = null
        var temp: File? = null
        try {
            withCatalogLock(createParent = true) {
                val parent = requireNotNull(catalogFile.absoluteFile.parentFile)
                plaintext = VaultCatalogCodec.encode(catalog)
                val tempFile = File(parent, catalogFile.name + ".tmp")
                temp = tempFile
                FileOutputStream(tempFile).use { output ->
                    crypto.encrypt(ByteArrayInputStream(requireNotNull(plaintext)), output, passphrase)
                    output.fd.sync()
                }
                try {
                    Files.move(
                        tempFile.toPath(), catalogFile.toPath(),
                        StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING
                    )
                } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                    Files.move(
                        tempFile.toPath(), catalogFile.toPath(),
                        StandardCopyOption.REPLACE_EXISTING
                    )
                }
                temp = null
            }
        } finally {
            plaintext?.fill(0)
            temp?.delete()
            passphrase.fill(0.toChar())
        }
    }

    /**
     * Serializes both threads in this process and other app processes using a
     * stable sidecar lock. The lock file contains no catalogue or secret data.
     */
    private fun <T> withCatalogLock(createParent: Boolean, action: () -> T): T {
        val parent = catalogFile.absoluteFile.parentFile
            ?: throw IOException("Catalogue directory is unavailable.")
        if (createParent && !parent.exists() && !parent.mkdirs()) {
            throw IOException("Could not create the Vault catalogue directory.")
        }
        if (!parent.exists()) return action()
        if (!parent.isDirectory) throw IOException("Catalogue parent is not a directory.")

        val key = catalogFile.canonicalPath
        val processLock = PROCESS_LOCKS.computeIfAbsent(key) { ReentrantLock() }
        return processLock.withLock {
            val lockFile = File(parent, catalogFile.name + ".lock")
            FileChannel.open(
                lockFile.toPath(),
                StandardOpenOption.CREATE,
                StandardOpenOption.WRITE
            ).use { channel ->
                channel.lock().use { action() }
            }
        }
    }

    companion object {
        private const val MAGIC = 0x48424331 // HBC1
        private const val MIN_SUPPORTED_FORMAT_VERSION = 1
        private const val FORMAT_VERSION = 5
        private const val MAX_FILES = 100_000
        private const val MAX_FOLDERS = 20_000
        private const val MAX_DESTINATIONS_PER_FILE = 128
        private const val MAX_STRING_BYTES = 1_048_576
        private const val MAX_CATALOG_FILE_BYTES = 128 * 1024 * 1024
        private val PROCESS_LOCKS = ConcurrentHashMap<String, ReentrantLock>()
    }
}
