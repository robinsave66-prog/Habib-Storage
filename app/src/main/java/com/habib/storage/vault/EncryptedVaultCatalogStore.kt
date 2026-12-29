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
    val recycleBin: List<VaultRecycleBinEntry> = emptyList(),
    /** Stable namespace identity carried inside the encrypted catalogue and all new backups. */
    val vaultId: String = UUID.randomUUID().toString()
) {
    init {
        require(runCatching { UUID.fromString(vaultId).toString() == vaultId }.getOrDefault(false)) {
            "Vault catalogue identity is invalid."
        }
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
    val lastErrorCode: String? = null,
    /** Account-slot generation prevents replicas from a previous Telegram identity being counted. */
    val accountGeneration: Long = 0L
) {
    init {
        require(accountId.isNotBlank())
        require(accountGeneration >= 0L)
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

/**
 * Immutable request values captured at the UI event boundary before asynchronous
 * catalogue persistence begins. They intentionally contain no Compose state.
 */
data class VaultFolderCreateSnapshot(val parentPath: String?, val name: String) {
    fun apply(catalog: VaultCatalog): VaultCatalog =
        VaultCatalogMutations.createFolder(catalog, parentPath, name)
}

data class VaultFolderRenameSnapshot(val path: String, val name: String) {
    fun apply(catalog: VaultCatalog): VaultCatalog =
        VaultCatalogMutations.renameFolder(catalog, path, name)
}

data class VaultFileRenameSnapshot(val fileId: String, val name: String) {
    fun apply(catalog: VaultCatalog): VaultCatalog =
        VaultCatalogMutations.renameFile(catalog, fileId, name)
}

/** Keeps an already-open folder (or descendant) selected after its path is renamed. */
fun renamedVaultFolderNavigationPath(
    currentPath: String?,
    request: VaultFolderRenameSnapshot
): String? {
    val openPath = currentPath ?: return null
    if (openPath != request.path && !openPath.startsWith("${request.path}/")) return currentPath
    val parent = request.path.substringBeforeLast('/', "").takeIf { it.isNotBlank() }
    return listOfNotNull(parent, request.name).joinToString("/") + openPath.removePrefix(request.path)
}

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
        require(cleanName.isNotEmpty() && cleanName.codePointCount(0, cleanName.length) <= 80) {
            "Folder name must be 1–80 characters."
        }
        require(cleanName != "." && cleanName != "..") { "Invalid folder name." }
        require(cleanName.none { it == '/' || it == '\\' || it == '\u0000' }) {
            "Folder name cannot contain path separators."
        }
        require(parentPath == null || parentPath in catalog.folders) { "Parent folder does not exist." }
        if (parentPath == null) {
            require(VaultCatalog.DEFAULT_FOLDERS.none { it.equals(cleanName, ignoreCase = true) } &&
                !("Photos".equals(cleanName, ignoreCase = true))
            ) { "Default Vault folder names are reserved." }
        }
        require(catalog.folders.none { candidate ->
            candidate.substringBeforeLast('/', "") == (parentPath ?: "") &&
                candidate.substringAfterLast('/').equals(cleanName, ignoreCase = true)
        }) { "A folder with this name already exists." }
        val path = listOfNotNull(parentPath?.takeIf { it.isNotBlank() }, cleanName).joinToString("/")
        require(isValidVaultFolderPath(path))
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
        require(cleanName.isNotEmpty() && cleanName.codePointCount(0, cleanName.length) <= 80) {
            "Folder name must be 1–80 characters."
        }
        require(cleanName != "." && cleanName != "..") { "Invalid folder name." }
        require(cleanName.none { it == '/' || it == '\\' || it == '\u0000' }) {
            "Folder name cannot contain path separators."
        }

        val parent = path.substringBeforeLast('/', "").takeIf { it.isNotBlank() }
        if (parent == null) {
            require(VaultCatalog.DEFAULT_FOLDERS.none { it.equals(cleanName, ignoreCase = true) } &&
                !("Photos".equals(cleanName, ignoreCase = true))
            ) { "Default Vault folder names are reserved." }
        }
        val renamedPath = listOfNotNull(parent, cleanName).joinToString("/")
        if (renamedPath == path) return catalog
        require(catalog.folders.none { candidate ->
            candidate != path && candidate.substringBeforeLast('/', "") == (parent ?: "") &&
                candidate.substringAfterLast('/').equals(cleanName, ignoreCase = true)
        }) { "A folder with this name already exists." }

        // Replace the path prefix literally; folder names are user text and may
        // contain Unicode or replacement-like symbols such as "$1".
        fun replacePrefix(value: String): String = when {
            value == path -> renamedPath
            value.startsWith("$path/") -> renamedPath + value.substring(path.length)
            else -> value
        }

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
        (catalog.files + catalog.recycleBin.map { it.file }).forEach { file ->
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
                    ?: throw IOException("Vault catalogue is missing. Restore your previous Vault backup before continuing; a new empty Vault was not created.")
                val plaintext = WipingByteArrayOutputStream()
                val migrationPassword = passphrase.copyOf()
                try {
                    encryptedInput.use { input ->
                        crypto.decrypt(input, plaintext, passphrase)
                    }
                    val decodedBytes = plaintext.copyBytes()
                    try {
                        val needsIdentityMigration = VaultCatalogCodec.needsIdentityMigration(decodedBytes)
                        val catalog = VaultCatalogCodec.decode(decodedBytes)
                        if (needsIdentityMigration) {
                            val upgraded = VaultCatalogCodec.encode(catalog)
                            val encryptPassword = migrationPassword.copyOf()
                            try {
                                storage.writeAtomically { output ->
                                    crypto.encrypt(ByteArrayInputStream(upgraded), output, encryptPassword)
                                }
                            } finally {
                                encryptPassword.fill(0.toChar())
                                upgraded.fill(0)
                            }
                        }
                        catalog
                    } finally {
                        decodedBytes.fill(0)
                    }
                } finally {
                    migrationPassword.fill(0.toChar())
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
                        VaultCatalogCodec.decode(requireNotNull(decoded))
                    } finally {
                        // VaultFileCrypto consumes and wipes the supplied buffer.
                        decryptPassphrase.fill(0.toChar())
                        output.wipe()
                    }
                } else {
                    throw IOException(
                        "Vault catalogue is missing. Restore your previous Vault backup before continuing; a new empty Vault was not created."
                    )
                }
                val updated = VaultCatalogMutations.putFile(existing, file)
                plaintext = VaultCatalogCodec.encode(updated)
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

    /**
     * Applies a catalogue mutation to the latest committed state while holding
     * the cross-process lock for the complete read-modify-write transaction.
     */
    fun update(passphrase: CharArray, mutation: (VaultCatalog) -> VaultCatalog): VaultCatalog {
        var decoded: ByteArray? = null
        var plaintext: ByteArray? = null
        try {
            return withCatalogLock(createParent = true) {
                val encryptedInput = storage.openCommitted(MAX_CATALOG_FILE_BYTES)
                val current = if (encryptedInput != null) {
                    val output = WipingByteArrayOutputStream()
                    val decryptPassphrase = passphrase.copyOf()
                    try {
                        encryptedInput.use { input -> crypto.decrypt(input, output, decryptPassphrase) }
                        decoded = output.copyBytes()
                        VaultCatalogCodec.decode(requireNotNull(decoded))
                    } finally {
                        decryptPassphrase.fill(0.toChar())
                        output.wipe()
                    }
                } else {
                    throw IOException(
                        "Vault catalogue is missing. Restore your previous Vault backup before continuing; a new empty Vault was not created."
                    )
                }
                val updated = mutation(current)
                plaintext = VaultCatalogCodec.encode(updated)
                storage.writeAtomically { output ->
                    crypto.encrypt(ByteArrayInputStream(requireNotNull(plaintext)), output, passphrase)
                }
                updated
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
                plaintext = VaultCatalogCodec.encode(catalog)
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

    companion object {
        private const val MAX_CATALOG_FILE_BYTES = 128 * 1024 * 1024
        private val PROCESS_LOCKS = ConcurrentHashMap<String, ReentrantLock>()
    }

}
