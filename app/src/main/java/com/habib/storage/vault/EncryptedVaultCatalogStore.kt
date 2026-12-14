package com.habib.storage.vault

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.nio.file.StandardOpenOption
import java.nio.channels.FileChannel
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
    val uploadsAllowed: Boolean = true,
    /** Deleted entries remain encrypted and isolated until explicitly restored or purged. */
    val recycleBin: List<VaultRecycleBinEntry> = emptyList()
) {
    init {
        require(files.map { it.fileId }.distinct().size == files.size) {
            "Vault catalogue contains duplicate file IDs."
        }
        require(folders.distinct().size == folders.size) { "Vault catalogue contains duplicate folders." }
        require(folders.all(::isValidVaultFolderPath)) { "Vault catalogue contains an invalid folder path." }
        require(DEFAULT_FOLDERS.all { it in folders }) { "Required Vault folders are missing." }
        require(recycleBin.map { it.file.fileId }.distinct().size == recycleBin.size) {
            "Vault recycle bin contains duplicate file IDs."
        }
        require(
            files.map { it.fileId }.toSet()
                .intersect(recycleBin.map { it.file.fileId }.toSet()).isEmpty()
        ) {
            "A Vault file cannot be active and in the recycle bin at the same time."
        }
    }

    companion object {
        val DEFAULT_FOLDERS = listOf("Pictures", "Videos", "Audio", "Files", "Apps")
    }
}

data class VaultRecycleBinEntry(
    val file: VaultCatalogFile,
    val originalFolder: String?,
    val deletedAtEpochMillis: Long
) {
    init {
        require(deletedAtEpochMillis >= 0)
        require(originalFolder == null || isValidVaultFolderPath(originalFolder))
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

    /** Renames encrypted catalogue metadata only; the opaque encrypted object is never rewritten. */
    fun renameFile(catalog: VaultCatalog, fileId: String, newName: String): VaultCatalog {
        val cleanName = newName.trim()
        require(cleanName.isNotEmpty() && cleanName.length <= 255) { "File name must be 1–255 characters." }
        require(cleanName != "." && cleanName != "..") { "Invalid file name." }
        require(cleanName.none { it == '/' || it == '\\' || it == '\u0000' }) { "File name cannot contain path separators." }
        val file = catalog.files.firstOrNull { it.fileId == fileId }
            ?: throw IllegalArgumentException("Vault file does not exist.")
        require(catalog.files.none {
            it.fileId != fileId && it.encryptedFolder == file.encryptedFolder &&
                it.encryptedName.equals(cleanName, ignoreCase = true)
        }) { "A file with this name already exists in this folder." }
        return catalog.copy(files = catalog.files.map {
            if (it.fileId == fileId) it.copy(encryptedName = cleanName) else it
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

    /** Moves a catalogue record into the encrypted recycle-bin metadata without deleting its object. */
    fun moveToRecycleBin(catalog: VaultCatalog, fileId: String, deletedAtEpochMillis: Long): VaultCatalog {
        require(deletedAtEpochMillis >= 0)
        val file = catalog.files.firstOrNull { it.fileId == fileId }
            ?: throw IllegalArgumentException("Vault file does not exist.")
        require(catalog.recycleBin.none { it.file.fileId == fileId }) {
            "Vault file is already in the recycle bin."
        }
        return catalog.copy(
            files = catalog.files.filterNot { it.fileId == fileId },
            recycleBin = catalog.recycleBin + VaultRecycleBinEntry(
                file = file,
                originalFolder = file.encryptedFolder,
                deletedAtEpochMillis = deletedAtEpochMillis
            )
        )
    }

    /** Restores the original record; if its former folder no longer exists, uses the required Files folder. */
    fun restoreFromRecycleBin(catalog: VaultCatalog, fileId: String): VaultCatalog {
        val entry = catalog.recycleBin.firstOrNull { it.file.fileId == fileId }
            ?: throw IllegalArgumentException("Recycle-bin entry does not exist.")
        val destination = entry.originalFolder?.takeIf { it in catalog.folders } ?: "Files"
        return catalog.copy(
            files = catalog.files + entry.file.copy(encryptedFolder = destination),
            recycleBin = catalog.recycleBin.filterNot { it.file.fileId == fileId }
        )
    }

    /** Removes one recycle-bin metadata entry; the caller decides whether its shared object is still referenced. */
    fun removeFromRecycleBin(catalog: VaultCatalog, fileId: String): VaultCatalog {
        require(catalog.recycleBin.any { it.file.fileId == fileId }) {
            "Recycle-bin entry does not exist."
        }
        return catalog.copy(recycleBin = catalog.recycleBin.filterNot { it.file.fileId == fileId })
    }

    /**
     * Returns encrypted object IDs that become unreferenced after removing the selected
     * recycle-bin entries. Active files and remaining recycle-bin entries keep shared
     * objects alive; remote copies are independent and are never modified here.
     */
    fun orphanedLocalEncryptedObjectIdsAfterRecycleBinRemoval(
        catalog: VaultCatalog,
        fileIds: Set<String>
    ): Set<String> {
        require(fileIds.isNotEmpty()) { "Select at least one recycle-bin entry." }
        val removedEntries = catalog.recycleBin.filter { it.file.fileId in fileIds }
        require(removedEntries.size == fileIds.size) { "A recycle-bin entry does not exist." }
        val candidates = removedEntries.mapNotNull { it.file.localEncryptedObjectId }.toSet()
        val retained = (
            catalog.files.mapNotNull { it.localEncryptedObjectId } +
                catalog.recycleBin.filterNot { it.file.fileId in fileIds }
                    .mapNotNull { it.file.localEncryptedObjectId }
            ).toSet()
        return candidates - retained
    }

    /**
     * Returns the encrypted object ID that becomes unreferenced after removing one active entry.
     * Remaining active files and all Recycle Bin entries keep shared objects alive.
     */
    fun orphanedLocalEncryptedObjectIdsAfterActiveRemoval(catalog: VaultCatalog, fileId: String): Set<String> {
        val removed = catalog.files.singleOrNull { it.fileId == fileId }
            ?: throw IllegalArgumentException("Vault file does not exist.")
        val candidate = removed.localEncryptedObjectId ?: return emptySet()
        val retained = (
            catalog.files.filterNot { it.fileId == fileId }.mapNotNull { it.localEncryptedObjectId } +
                catalog.recycleBin.mapNotNull { it.file.localEncryptedObjectId }
            ).toSet()
        return if (candidate in retained) emptySet() else setOf(candidate)
    }

    /** Removes the local Vault entry; callers must separately retain shared objects and complete remote deletions first. */
    fun removeLocalEntry(catalog: VaultCatalog, fileId: String): VaultCatalog =
        catalog.copy(files = catalog.files.filterNot { it.fileId == fileId })

    /** Renames a folder and every descendant path in encrypted catalogue metadata only. */
    // File payloads and opaque encrypted-object identifiers are intentionally untouched.
    fun renameFolder(catalog: VaultCatalog, path: String, newName: String): VaultCatalog {
        require(path in catalog.folders) { "Vault folder does not exist." }
        require(path !in VaultCatalog.DEFAULT_FOLDERS) { "Required Vault folders cannot be renamed." }
        val cleanName = newName.trim()
        require(cleanName.isNotEmpty() && cleanName.length <= 80) {
            "Folder name must be 1–80 characters."
        }
        require(cleanName != "." && cleanName != "..") { "Invalid folder name." }
        require(cleanName.none { it == '/' || it == '\\' || it == '\u0000' }) {
            "Folder name cannot contain path separators."
        }

        val parent = path.substringBeforeLast('/', "").takeIf { it.isNotBlank() }
        val renamedPath = listOfNotNull(parent, cleanName).joinToString("/")
        if (renamedPath == path) return catalog
        require(catalog.folders.none { candidate ->
            candidate != path && candidate.substringBeforeLast('/', "") == (parent ?: "") &&
                candidate.substringAfterLast('/').equals(cleanName, ignoreCase = true)
        }) { "A folder with this name already exists." }

        fun replacePrefix(value: String): String =
            if (value == path) renamedPath else value.replaceFirst("$path/", "$renamedPath/")

        return catalog.copy(
            folders = catalog.folders.map(::replacePrefix),
            files = catalog.files.map { file ->
                file.copy(encryptedFolder = file.encryptedFolder?.let(::replacePrefix))
            },
            recycleBin = catalog.recycleBin.map { entry ->
                entry.copy(
                    file = entry.file.copy(
                        encryptedFolder = entry.file.encryptedFolder?.let(::replacePrefix)
                    ),
                    originalFolder = entry.originalFolder?.let(::replacePrefix)
                )
            }
        )
    }

    /**
     * Deletes an empty folder tree only. Active files or recycle-bin entries anywhere
     * below it block deletion so a folder operation can never orphan Vault content.
     */
    fun deleteFolder(catalog: VaultCatalog, path: String, recursive: Boolean): VaultCatalog {
        require(path in catalog.folders && path !in VaultCatalog.DEFAULT_FOLDERS) {
            "Required Vault folders cannot be deleted."
        }
        val descendants = catalog.folders.filter { it == path || it.startsWith("$path/") }
        require(recursive || descendants.size == 1) { "Folder has subfolders." }
        require(catalog.files.none { file ->
            file.encryptedFolder?.let { folder -> descendants.any { folder == it || folder.startsWith("$it/") } } == true
        }) { "Move or delete the folder's files first." }
        require(catalog.recycleBin.none { entry ->
            listOfNotNull(entry.originalFolder, entry.file.encryptedFolder).any { folder ->
                descendants.any { folder == it || folder.startsWith("$it/") }
            }
        }) { "Restore or permanently remove recycle-bin items from this folder first." }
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
    private var storage: EncryptedVaultCatalogStorage = FileEncryptedVaultCatalogStorage(catalogFile)

    /** Internal injection seam for storage implementations and isolated transaction tests. */
    internal constructor(
        catalogFile: File,
        crypto: VaultFileCrypto,
        uploadsAllowedIfNew: Boolean,
        storage: EncryptedVaultCatalogStorage
    ) : this(catalogFile, crypto, uploadsAllowedIfNew) {
        this.storage = storage
    }
    fun load(passphrase: CharArray): VaultCatalog {
        try {
            return withCatalogLock(createParent = false) {
                val encryptedInput = storage.openCommitted(MAX_CATALOG_FILE_BYTES)
                    ?: return@withCatalogLock VaultCatalog(uploadsAllowed = uploadsAllowedIfNew)
                val plaintext = WipingByteArrayOutputStream()
                try {
                    encryptedInput.use { input ->
                        crypto.decrypt(input, plaintext, passphrase)
                    }
                    val decodedBytes = plaintext.copyBytes()
                    try {
                        decode(decodedBytes)
                    } finally {
                        decodedBytes.fill(0)
                    }
                } finally {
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
        var decoded: ByteArray? = null
        var plaintext: ByteArray? = null
        try {
            withCatalogLock(createParent = true) {
                val encryptedInput = storage.openCommitted(MAX_CATALOG_FILE_BYTES)
                val existing = if (encryptedInput != null) {
                    val output = WipingByteArrayOutputStream()
                    val decryptPassphrase = passphrase.copyOf()
                    try {
                        encryptedInput.use { input ->
                            crypto.decrypt(input, output, decryptPassphrase)
                        }
                        decoded = output.copyBytes()
                        decode(requireNotNull(decoded))
                    } finally {
                        // VaultFileCrypto consumes and wipes the supplied buffer.
                        decryptPassphrase.fill(0.toChar())
                        output.wipe()
                    }
                } else {
                    VaultCatalog(uploadsAllowed = uploadsAllowedIfNew)
                }
                val updated = VaultCatalogMutations.putFile(existing, file)
                plaintext = encode(updated)
                storage.writeAtomically { output ->
                    crypto.encrypt(ByteArrayInputStream(requireNotNull(plaintext)), output, passphrase)
                }
            }
        } finally {
            decoded?.fill(0)
            plaintext?.fill(0)
            passphrase.fill(0.toChar())
        }
    }

    fun save(catalog: VaultCatalog, passphrase: CharArray) {
        var plaintext: ByteArray? = null
        try {
            withCatalogLock(createParent = true) {
                plaintext = encode(catalog)
                storage.writeAtomically { output ->
                    crypto.encrypt(ByteArrayInputStream(requireNotNull(plaintext)), output, passphrase)
                }
            }
        } finally {
            plaintext?.fill(0)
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

    private fun encode(catalog: VaultCatalog): ByteArray {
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
                    }
                    out.writeNullableLong(file.automaticEnrollmentGenerationAtAdd)
                    out.writeNullableString(file.localEncryptedObjectId)
                    out.writeNullableString(entry.originalFolder)
                    out.writeLong(entry.deletedAtEpochMillis)
                }
            }
            return bytes.copyBytes()
        } finally {
            bytes.wipe()
        }
    }

    private fun decode(bytes: ByteArray): VaultCatalog {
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
                    copies += VaultDestinationCopy(
                        accountId, remoteId, status, uploaded, remoteSize, verifiedAt, error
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
                buildList(folderCount) { repeat(folderCount) { add(input.readString()) } }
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
                                add(VaultDestinationCopy(
                                    accountId, remoteId, status, input.readLong(),
                                    input.readNullableLong(), input.readNullableLong(), input.readNullableString()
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
            if (input.read() != -1) throw IOException("Unexpected trailing catalogue data.")
            return VaultCatalog(files, folders, uploadsAllowed, recycleBin)
            }
        } catch (error: EOFException) {
            throw IOException("Vault catalogue is truncated.", error)
        } finally {
            bytes.fill(0)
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

    companion object {
        private const val MAGIC = 0x48424331 // HBC1
        private const val MIN_SUPPORTED_FORMAT_VERSION = 1
        private const val FORMAT_VERSION = 6
        private const val MAX_FILES = 100_000
        private const val MAX_FOLDERS = 20_000
        private const val MAX_DESTINATIONS_PER_FILE = 128
        private const val MAX_STRING_BYTES = 1_048_576
        private const val MAX_CATALOG_FILE_BYTES = 128 * 1024 * 1024
        private val PROCESS_LOCKS = ConcurrentHashMap<String, ReentrantLock>()
    }

    private class WipingByteArrayOutputStream : ByteArrayOutputStream() {
        fun copyBytes(): ByteArray = toByteArray()

        fun wipe() {
            buf.fill(0)
            reset()
        }
    }
}
