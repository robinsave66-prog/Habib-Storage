package com.habib.storage.vault

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.DataInputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.nio.CharBuffer
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Incremental, phone-local backup set.
 *
 * Encrypted object files are immutable and copied only once. Each successful run
 * publishes a new encrypted catalogue snapshot and a generation manifest last.
 * Incomplete generations are ignored by recovery because the manifest is the
 * commit record. The source Vault is never modified or pruned by this class.
 */
internal object LocalVaultBackupIntegrityPolicy {
    fun canAppendGeneration(
        manifestCount: Int,
        invalidManifestCount: Int,
        existingDataFileCount: Int
    ): Boolean = invalidManifestCount == 0 &&
        (manifestCount > 0 || existingDataFileCount == 0)
}

internal object LocalVaultBackupCleanupPolicy {
    fun canPrune(readableManifestCount: Int, unreadableManifestCount: Int): Boolean =
        readableManifestCount > 0 && unreadableManifestCount == 0

    // Preserve every committed generation until an explicit, user-approved retention
    // policy exists. A new Vault must never silently prune an older recovery set.
    fun isPruningEnabled(): Boolean = false
}

internal object LocalVaultBackupRefreshPolicy {
    fun canReuseLatestGeneration(
        forceRecoveryRefresh: Boolean,
        sameObjectSet: Boolean,
        catalogDigestMatches: Boolean
    ): Boolean = !forceRecoveryRefresh && sameObjectSet && catalogDigestMatches
}

internal class LocalVaultIncrementalBackupStore(private val context: Context) {
    data class Result(val fileCount: Int, val copiedObjects: Int, val copiedBytes: Long, val generation: Long)

    internal data class ObjectRecord(
        val id: String,
        val fileName: String,
        val size: Long,
        val digest: ByteArray
    )
    internal data class BackupManifest(
        val generation: Long,
        val catalogName: String,
        val catalogSize: Long,
        val catalogDigest: ByteArray,
        val recoveryName: String,
        val recoveryAuthName: String,
        val recoveryDigest: ByteArray,
        val recoveryAuthDigest: ByteArray?,
        val objects: List<ObjectRecord>
    )
    private data class RecoveryPair(val envelope: DocumentFile, val auth: DocumentFile)

    fun backup(
        treeUri: Uri,
        passphrase: CharArray,
        recoveryCode: CharArray,
        forceRecoveryRefresh: Boolean = false
    ): Result {
        if (!LocalVaultRestoreGate.tryAcquireBackup(context)) {
            passphrase.fill(0.toChar())
            recoveryCode.fill(0.toChar())
            throw IOException("Vault restore is in progress. Local backup was paused before writing any files.")
        }
        return try {
            backupWhileLocked(treeUri, passphrase, recoveryCode, forceRecoveryRefresh)
        } finally {
            LocalVaultRestoreGate.releaseBackup()
        }
    }

    private fun backupWhileLocked(
        treeUri: Uri,
        passphrase: CharArray,
        recoveryCode: CharArray,
        forceRecoveryRefresh: Boolean
    ): Result {
        require(treeUri.scheme == "content" &&
            treeUri.authority == "com.android.externalstorage.documents" &&
            treeUri.path?.contains("/tree/") == true) {
            "Automatic Vault backup supports phone-local storage only. Cloud locations are blocked."
        }
        val root = File(context.noBackupFilesDir, "private_vault")
        require(root.isDirectory && !java.nio.file.Files.isSymbolicLink(root.toPath())) {
            "Original Vault storage is unavailable or unsafe."
        }
        val liveCatalog = File(root, "catalog.enc")
        val staged = File(root, "staged")
        require(liveCatalog.isFile && !java.nio.file.Files.isSymbolicLink(liveCatalog.toPath())) {
            "Original Vault catalogue was not found or is unsafe."
        }
        require(staged.isDirectory && !java.nio.file.Files.isSymbolicLink(staged.toPath()) || !staged.exists()) {
            "Original Vault encrypted storage is unsafe."
        }

        val snapshotDir = File(context.cacheDir, "local-vault-backup-${UUID.randomUUID()}")
        if (!snapshotDir.mkdirs() || !snapshotDir.isDirectory ||
            java.nio.file.Files.isSymbolicLink(snapshotDir.toPath())) {
            throw IOException("Could not prepare a safe backup snapshot.")
        }
        val pass = passphrase
        val code = recoveryCode
        try {
            val snapshotCatalog = File(snapshotDir, "catalog.enc")
            // Migrate the live catalogue once so a legacy Vault receives one stable ID;
            // then snapshot the committed ciphertext and read that exact snapshot.
            EncryptedVaultCatalogStore(liveCatalog, VaultFileCrypto(), true).load(pass.copyOf())
            copyFile(liveCatalog, snapshotCatalog)
            val catalog = EncryptedVaultCatalogStore(snapshotCatalog, VaultFileCrypto(), true)
                .load(pass.copyOf())
            val ids = (catalog.files.mapNotNull { it.localEncryptedObjectId } +
                catalog.recycleBin.mapNotNull { it.file.localEncryptedObjectId }).toSortedSet()
            require(ids.size <= MAX_OBJECTS) { "This Vault contains too many local objects for a supported recovery backup." }

            val tree = DocumentFile.fromTreeUri(context, treeUri)
                ?: throw IOException("The selected phone folder is no longer available.")
            val backupFolder = resolveBackupFolder(tree, create = true)
            // Validate every existing commit record before writing anything. Falling back to
            // an older manifest is useful for Restore, but must never authorize a new backup
            // to hide a damaged newer generation.
            val manifestDocuments = backupFolder.listFiles().filter {
                it.isFile && it.name?.startsWith("manifest-") == true && it.name?.endsWith(".bin") == true
            }.sortedByDescending { it.name.orEmpty() }
            val existingDataFiles = backupFolder.listFiles().count { it.isFile } +
                (backupFolder.findFile("objects")?.takeIf { it.isDirectory }?.listFiles()?.count { it.isFile } ?: 0)
            val latest = validateExistingBackupSet(backupFolder, manifestDocuments, existingDataFiles)
            val needsOwnerMarker = verifyBackupSetOwner(backupFolder, latest, catalog, pass)
            val objectFolder = backupFolder.findFile("objects")?.takeIf { it.isDirectory }
                ?: backupFolder.createDirectory("objects")
                ?: throw IOException("Could not create the encrypted object folder.")

            val crypto = VaultFileCrypto()
            if (latest != null) {
                val currentCatalogDigest = sha256(snapshotCatalog)
                try {
                    val sameObjectSet = latest.objects.map { it.id }.toSet() == ids
                    val catalogDigestMatches = latest.catalogDigest.contentEquals(currentCatalogDigest)
                    if (LocalVaultBackupRefreshPolicy.canReuseLatestGeneration(
                            forceRecoveryRefresh = forceRecoveryRefresh,
                            sameObjectSet = sameObjectSet,
                            catalogDigestMatches = catalogDigestMatches
                        )) {
                        if (needsOwnerMarker) publishOwnerMarker(backupFolder, catalog.vaultId)
                        runCatching { cleanupCommittedGenerations(backupFolder, objectFolder) }
                        return Result(ids.size, 0, 0L, latest.generation)
                    }
                    if (ids.isEmpty() && (!sameObjectSet || !catalogDigestMatches)) {
                        throw IOException(
                            "This folder already contains a previous Vault backup. The current Vault is empty, so backup was stopped to protect the existing backup. Choose a new folder or restore the previous Vault first."
                        )
                    }
                } finally {
                    currentCatalogDigest.fill(0)
                    latest.catalogDigest.fill(0)
                    latest.recoveryDigest.fill(0)
                    latest.recoveryAuthDigest?.fill(0)
                    latest.objects.forEach { it.digest.fill(0) }
                }
            }
            val nextGeneration = latest?.let { Math.addExact(it.generation, 1L) } ?: 1L
            val catalogGeneration = maxOf(System.currentTimeMillis().coerceAtLeast(1L), nextGeneration)
            val catalogName = "catalog-$catalogGeneration-${UUID.randomUUID()}.enc"
            val catalogDoc = copyVerifiedDocument(snapshotCatalog, backupFolder, catalogName)
            val recoverySuffix = "$catalogGeneration-${UUID.randomUUID()}"
            val recoveryName = "recovery-$recoverySuffix.enc"
            val recoveryAuthName = "recovery-auth-$recoverySuffix.enc"
            val recoveryPair = createRecoveryEnvelope(
                backupFolder, snapshotDir, recoveryName, recoveryAuthName,
                pass.copyOf(), code.copyOf(), crypto
            )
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
                val targetName = "$id-${digest.toHex()}.vault"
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
                records += ObjectRecord(id, targetName, source.length(), digest)
            }

            val recoveryDigest = sha256Document(recoveryPair.envelope)
            val recoveryAuthDigest = sha256Document(recoveryPair.auth)
            val catalogDigest = sha256Document(catalogDoc)
            val manifestName = "manifest-$catalogGeneration-${UUID.randomUUID()}.bin"
            val manifestBytes = encodeManifest(
                catalogGeneration, catalogName, catalogDoc.length(), catalogDigest,
                recoveryName, recoveryAuthName, recoveryDigest, recoveryAuthDigest, records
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
                val publishedManifest = context.contentResolver.openInputStream(manifestDoc.uri)?.use { it.readBytes() }
                    ?: throw IOException("Could not verify the committed local backup manifest.")
                try {
                    require(publishedManifest.contentEquals(manifestBytes)) {
                        "Local backup manifest integrity verification failed."
                    }
                } finally { publishedManifest.fill(0) }
                val verifiedGeneration = newestCompleteManifest(backupFolder)
                try {
                    require(verifiedGeneration.generation == catalogGeneration) {
                        "The new local backup generation was not the newest fully verified generation."
                    }
                } finally {
                    verifiedGeneration.catalogDigest.fill(0)
                    verifiedGeneration.recoveryDigest.fill(0)
                    verifiedGeneration.recoveryAuthDigest?.fill(0)
                    verifiedGeneration.objects.forEach { it.digest.fill(0) }
                }
            } finally {
                recoveryDigest.fill(0)
                recoveryAuthDigest.fill(0)
                catalogDigest.fill(0)
                manifestBytes.fill(0)
                records.forEach { it.digest.fill(0) }
            }
            if (needsOwnerMarker) publishOwnerMarker(backupFolder, catalog.vaultId)
            // Keep the newest two committed generations for rollback while pruning stale copies.
            runCatching { cleanupCommittedGenerations(backupFolder, objectFolder) }
            return Result(ids.size, copiedObjects, copiedBytes, catalogGeneration)
        } finally {
            pass.fill('\u0000')
            code.fill('\u0000')
            snapshotDir.deleteRecursively()
        }
    }

    /**
     * Detects an existing local recovery set without creating folders or changing files.
     * The UI uses this before configuring a destination so it can warn the user.
     */
    fun hasExistingBackupContent(treeUri: Uri): Boolean {
        require(LocalVaultBackupLocationPolicy.isPhoneLocalTree(treeUri)) {
            "Choose the phone-local backup folder. Cloud locations are not supported."
        }
        val tree = DocumentFile.fromTreeUri(context, treeUri)
            ?: throw IOException("The selected phone folder is unavailable.")
        val appFolder = when (tree.name) {
            "Habib Storage" -> tree
            "Local Vault Recovery" -> null
            else -> tree.findFile("Habib Storage")?.takeIf { it.isDirectory }
        }
        val backupFolder = if (tree.name == "Local Vault Recovery") tree
            else appFolder?.findFile("Local Vault Recovery")?.takeIf { it.isDirectory }
        if (backupFolder != null) {
            return backupFolder.listFiles().any { item ->
                item.isFile || (item.isDirectory && item.listFiles().any { child -> child.isFile })
            }
        }
        if (appFolder != null) {
            return appFolder.listFiles().any { item ->
                item.isFile && item.name.orEmpty().startsWith("Habib-Storage-Vault-Recovery")
            }
        }
        return tree.listFiles().any { item ->
            item.isFile && item.name.orEmpty().startsWith("Habib-Storage-Vault-Recovery")
        }
    }

    /**
     * Restores the newest complete committed generation directly from the local
     * folder. A ZIP stream is synthesized through a bounded pipe so the complete
     * backup is not duplicated into a second temporary archive on the phone.
     */
    fun restore(
        treeUri: Uri,
        passwordOrRecoveryCode: CharArray,
        existingVaultPassphrase: CharArray? = null,
        beforePublish: ((CharArray) -> Unit)? = null
    ): LocalVaultRecoveryArchive.RestoreResult {
        try {
            return restoreInternal(treeUri, passwordOrRecoveryCode, existingVaultPassphrase, beforePublish)
        } finally {
            passwordOrRecoveryCode.fill('\u0000')
            existingVaultPassphrase?.fill('\u0000')
        }
    }

    private fun restoreInternal(
        treeUri: Uri,
        passwordOrRecoveryCode: CharArray,
        existingVaultPassphrase: CharArray?,
        beforePublish: ((CharArray) -> Unit)?
    ): LocalVaultRecoveryArchive.RestoreResult {
        require(treeUri.scheme == "content" &&
            treeUri.authority == "com.android.externalstorage.documents" &&
            treeUri.path?.contains("/tree/") == true) {
            "Choose the phone-local backup folder. Cloud locations are not supported."
        }
        val tree = DocumentFile.fromTreeUri(context, treeUri)
            ?: throw IOException("The selected local backup folder is unavailable.")
        val backupFolder = resolveBackupFolder(tree, create = false)
        val manifest = newestCompleteManifest(backupFolder)
        val items = mutableListOf<Pair<String, DocumentFile>>()
        val catalog = backupFolder.findFile(manifest.catalogName)
            ?: throw IOException("The committed encrypted catalogue is missing.")
        items += "catalog.enc" to catalog
        items += "recovery.enc" to (backupFolder.findFile(manifest.recoveryName)
            ?: throw IOException("Recovery-code envelope is missing."))
        items += "recovery-auth.enc" to (backupFolder.findFile(manifest.recoveryAuthName)
            ?: throw IOException("Recovery-code authentication file is missing."))
        val objectFolder = backupFolder.findFile("objects")
            ?: throw IOException("Encrypted backup objects are missing.")
        manifest.objects.forEach { item ->
            val doc = objectFolder.findFile(item.fileName)
                ?: throw IOException("An encrypted Vault object is missing from the backup.")
            items += "objects/${item.id}.vault" to doc
        }

        val zipManifest = ByteArrayOutputStream()
        DataOutputStream(zipManifest).use { out ->
            out.write("HABIBVAULTRECOVERY".toByteArray(Charsets.US_ASCII))
            out.writeInt(1)
            out.writeInt(VaultKind.ORIGINAL.ordinal)
            out.writeInt(items.size)
            items.forEach { (name, doc) ->
                out.writeUTF(name)
                out.writeLong(doc.length())
                val digest = sha256Document(doc)
                try {
                    out.writeInt(digest.size)
                    out.write(digest)
                } finally { digest.fill(0) }
            }
        }
        val manifestBytes = zipManifest.toByteArray()
        val pipeIn = PipedInputStream(128 * 1024)
        val pipeOut = PipedOutputStream(pipeIn)
        val writerFailure = java.util.concurrent.atomic.AtomicReference<Throwable?>(null)
        val writer = Thread({
            try {
                ZipOutputStream(BufferedOutputStream(pipeOut)).use { zip ->
                    zip.putNextEntry(ZipEntry("manifest.bin"))
                    zip.write(manifestBytes)
                    zip.closeEntry()
                    items.forEach { (name, doc) ->
                        zip.putNextEntry(ZipEntry(name))
                        context.contentResolver.openInputStream(doc.uri)?.use { it.copyTo(zip) }
                            ?: throw IOException("Could not read a local backup item.")
                        zip.closeEntry()
                    }
                    zip.finish()
                }
            } catch (failure: Throwable) {
                writerFailure.set(failure)
                runCatching { pipeOut.close() }
            } finally {
                manifestBytes.fill(0)
            }
        }, "local-vault-incremental-restore").apply { isDaemon = true; start() }

        var restoreFailure: Throwable? = null
        try {
            return LocalVaultRecoveryArchive(
                File(context.noBackupFilesDir, "private_vault"),
                VaultKind.ORIGINAL
            ).restore(BufferedInputStream(pipeIn), passwordOrRecoveryCode, existingVaultPassphrase, beforePublish)
        } catch (failure: Throwable) {
            restoreFailure = failure
            throw failure
        } finally {
            runCatching { pipeIn.close() }
            writer.join()
            manifestBytes.fill(0)
            val writeFailure = writerFailure.get()
            if (restoreFailure == null && writeFailure != null) {
                throw IOException("Could not read the complete local incremental backup.", writeFailure)
            }
        }
    }

    /**
     * A sidecar binds this backup folder to the stable ID encrypted inside its catalogue.
     * The generation manifest and legacy archive formats remain byte-for-byte unchanged.
     * For pre-identity catalogues, adoption is allowed only when random file/object IDs
     * overlap; otherwise ownership is ambiguous and backup fails closed.
     */
    /**
     * A sidecar binds this backup folder to the stable ID encrypted inside its catalogue.
     * The generation manifest and legacy archive formats remain byte-for-byte unchanged.
     * For pre-identity catalogues, adoption is allowed only when random file/object IDs
     * overlap; otherwise ownership is ambiguous and backup fails closed.
     */
    private fun verifyBackupSetOwner(
        folder: DocumentFile,
        latest: BackupManifest?,
        current: VaultCatalog,
        passphrase: CharArray
    ): Boolean {
        val marker = folder.findFile(OWNER_MARKER_NAME)
        if (marker != null) {
            require(readOwnerMarker(marker) == current.vaultId) {
                "This Local Vault backup folder belongs to a different Vault. Backup was stopped; the previous recovery set was not changed. Restore that Vault from this folder or choose a new empty folder."
            }
            return false
        }
        if (latest != null) {
            val previousCatalog = folder.findFile(latest.catalogName)
                ?: throw IOException("The previous Vault catalogue is missing; backup ownership cannot be verified.")
            val plaintext = WipingByteArrayOutputStream()
            val password = passphrase.copyOf()
            try {
                context.contentResolver.openInputStream(previousCatalog.uri)?.use { input ->
                    VaultFileCrypto().decrypt(input, plaintext, password)
                } ?: throw IOException("Could not read the previous Vault catalogue to verify backup ownership.")
                val bytes = plaintext.copyBytes()
                try {
                    val legacyIdentity = VaultCatalogCodec.needsIdentityMigration(bytes)
                    val previous = VaultCatalogCodec.decode(bytes)
                    val previousFileIds = (previous.files.map { it.fileId } + previous.recycleBin.map { it.file.fileId }).toSet()
                    val currentFileIds = (current.files.map { it.fileId } + current.recycleBin.map { it.file.fileId }).toSet()
                    val previousObjectIds = (previous.files.mapNotNull { it.localEncryptedObjectId } +
                        previous.recycleBin.mapNotNull { it.file.localEncryptedObjectId }).toSet()
                    val currentObjectIds = (current.files.mapNotNull { it.localEncryptedObjectId } +
                        current.recycleBin.mapNotNull { it.file.localEncryptedObjectId }).toSet()
                    val sameVault = LocalVaultBackupOwnerPolicy.matches(
                        currentVaultId = current.vaultId,
                        backupVaultId = previous.vaultId,
                        legacyIdentity = legacyIdentity,
                        currentFileIds = currentFileIds,
                        backupFileIds = previousFileIds,
                        currentObjectIds = currentObjectIds,
                        backupObjectIds = previousObjectIds
                    )
                    require(sameVault) {
                        "This backup folder contains a different or unverifiable Vault. The current Vault identity does not match its previous backup, so a new generation was blocked and all previous recovery files were preserved. Restore the original Vault from this folder or choose a new empty folder."
                    }
                } finally {
                    bytes.fill(0)
                }
            } catch (failure: Exception) {
                if (failure.message?.contains("different or unverifiable Vault") == true) throw failure
                throw IOException(
                    "Could not authenticate the existing backup folder with this Vault. It may belong to a different Vault; no backup files were changed.",
                    failure
                )
            } finally {
                password.fill(0.toChar())
                plaintext.wipe()
            }
        }
        return true
    }

    /** Called only after a successful restore from this exact selected backup folder. */
    fun claimBackupSetOwner(treeUri: Uri, vaultId: String) {
        require(vaultId.isNotBlank())
        val tree = DocumentFile.fromTreeUri(context, treeUri)
            ?: throw IOException("The selected phone folder is unavailable.")
        val folder = resolveBackupFolder(tree, create = false)
        publishOwnerMarker(folder, vaultId)
    }

    private fun publishOwnerMarker(folder: DocumentFile, vaultId: String) {
        val existing = folder.findFile(OWNER_MARKER_NAME)
        if (existing != null) {
            require(readOwnerMarker(existing) == vaultId) {
                "This Local Vault backup folder belongs to a different Vault. Existing recovery files were left untouched."
            }
            return
        }
        val core = ByteArrayOutputStream().also { bytes ->
            DataOutputStream(bytes).use { output ->
                output.write(OWNER_MARKER_MAGIC)
                output.writeInt(1)
                output.writeUTF(vaultId)
            }
        }.toByteArray()
        val digest = MessageDigest.getInstance("SHA-256").digest(core)
        val payload = ByteArrayOutputStream().also { bytes ->
            bytes.write(core)
            DataOutputStream(bytes).use { output ->
                output.writeInt(digest.size)
                output.write(digest)
            }
        }.toByteArray()
        val pendingName = OWNER_MARKER_NAME + ".pending-" + UUID.randomUUID().toString()
        val pending = folder.createFile("application/octet-stream", pendingName)
            ?: throw IOException("Could not create the Vault ownership marker.")
        try {
            context.contentResolver.openOutputStream(pending.uri, "w")?.use { output ->
                output.write(payload)
                output.flush()
            } ?: throw IOException("Could not write the Vault ownership marker.")
            require(pending.length() == payload.size.toLong() && readOwnerMarker(pending) == vaultId) {
                "Vault ownership marker verification failed."
            }
            require(pending.renameTo(OWNER_MARKER_NAME)) {
                "Could not safely publish the Vault ownership marker."
            }
        } catch (failure: Exception) {
            pending.delete()
            throw failure
        } finally {
            core.fill(0)
            digest.fill(0)
            payload.fill(0)
        }
    }

    private fun readOwnerMarker(marker: DocumentFile): String {
        val bytes = context.contentResolver.openInputStream(marker.uri)?.use { input ->
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(128)
            try {
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    require(output.size() + count <= 256) { "The Vault ownership marker is too large." }
                    output.write(buffer, 0, count)
                }
                output.toByteArray()
            } finally { buffer.fill(0) }
        } ?: throw IOException("Could not read the Vault ownership marker.")
        try {
            DataInputStream(ByteArrayInputStream(bytes)).use { input ->
                val magic = ByteArray(OWNER_MARKER_MAGIC.size)
                input.readFully(magic)
                require(magic.contentEquals(OWNER_MARKER_MAGIC) && input.readInt() == 1) {
                    "The Vault ownership marker is invalid."
                }
                val id = input.readUTF()
                require(runCatching { UUID.fromString(id).toString() == id }.getOrDefault(false)) {
                    "The Vault ownership marker is invalid."
                }
                val digestSize = input.readInt()
                require(digestSize == 32) { "The Vault ownership marker is invalid." }
                val storedDigest = ByteArray(digestSize).also(input::readFully)
                try {
                    require(input.read() == -1) { "The Vault ownership marker contains unexpected data." }
                    val core = ByteArrayOutputStream().also { coreBytes ->
                        DataOutputStream(coreBytes).use { output ->
                            output.write(OWNER_MARKER_MAGIC)
                            output.writeInt(1)
                            output.writeUTF(id)
                        }
                    }.toByteArray()
                    val actualDigest = MessageDigest.getInstance("SHA-256").digest(core)
                    try {
                        require(storedDigest.contentEquals(actualDigest)) {
                            "The Vault ownership marker failed integrity verification."
                        }
                    } finally {
                        core.fill(0)
                        actualDigest.fill(0)
                    }
                } finally { storedDigest.fill(0) }
                return id
            }
        } catch (failure: Exception) {
            throw IOException(
                "Could not verify this backup folder's Vault identity. Backup was stopped to protect the previous recovery set.",
                failure
            )
        } finally {
            bytes.fill(0)
        }
    }

    private fun validateExistingBackupSet(
        folder: DocumentFile,
        manifests: List<DocumentFile>,
        existingDataFileCount: Int
    ): BackupManifest? {
        if (manifests.isEmpty()) {
            if (!LocalVaultBackupIntegrityPolicy.canAppendGeneration(0, 0, existingDataFileCount)) {
                throw IOException(
                    "This folder contains old or incomplete Vault backup files but no valid manifest. " +
                        "A new backup was stopped to protect those files. Restore from a verified backup or choose a new folder."
                )
            }
            return null
        }

        var newest: BackupManifest? = null
        manifests.forEach { document ->
            val parsed = try {
                val bytes = context.contentResolver.openInputStream(document.uri)?.use { input ->
                    val output = ByteArrayOutputStream()
                    val buffer = ByteArray(16 * 1024)
                    try {
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            if (output.size().toLong() + count > MAX_MANIFEST_BYTES) {
                                throw IOException("Local backup manifest is too large.")
                            }
                            output.write(buffer, 0, count)
                        }
                        output.toByteArray()
                    } finally {
                        buffer.fill(0)
                    }
                } ?: throw IOException("Could not read the existing local backup manifest.")
                try { decodeManifest(bytes) } finally { bytes.fill(0) }
            } catch (failure: Exception) {
                check(!LocalVaultBackupIntegrityPolicy.canAppendGeneration(manifests.size, 1, existingDataFileCount)) {
                    "Unexpected local backup validation state."
                }
                throw IOException(
                    "Existing Vault backup manifest '${document.name}' is damaged or unreadable. " +
                        "A new backup was stopped so the previous backup cannot be hidden or overwritten. " +
                        "Use Restore to check older verified generations, or choose a different folder.",
                    failure
                )
            }
            try {
                verifyManifestFiles(folder, parsed)
            } catch (failure: Exception) {
                parsed.catalogDigest.fill(0)
                parsed.recoveryDigest.fill(0)
                parsed.recoveryAuthDigest?.fill(0)
                parsed.objects.forEach { it.digest.fill(0) }
                throw IOException(
                    "Existing Vault backup '${document.name}' failed an integrity check: ${failure.message ?: "a required file is missing"}. " +
                        "A new backup was stopped and the existing files were left untouched.",
                    failure
                )
            }
            if (newest == null) {
                newest = parsed
            } else {
                parsed.catalogDigest.fill(0)
                parsed.recoveryDigest.fill(0)
                parsed.recoveryAuthDigest?.fill(0)
                parsed.objects.forEach { it.digest.fill(0) }
            }
        }
        return newest
    }

    private fun newestCompleteManifest(folder: DocumentFile): BackupManifest {
        val candidates = folder.listFiles()
            .filter { it.isFile && it.name?.startsWith("manifest-") == true && it.name?.endsWith(".bin") == true }
            .sortedByDescending { it.name.orEmpty() }
        var lastFailure: Throwable? = null
        candidates.forEach { doc ->
            try {
                val bytes = context.contentResolver.openInputStream(doc.uri)?.use { input ->
                    val out = ByteArrayOutputStream()
                    val buffer = ByteArray(16 * 1024)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        if (out.size().toLong() + count > MAX_MANIFEST_BYTES) {
                            throw IOException("Local backup manifest is too large.")
                        }
                        out.write(buffer, 0, count)
                    }
                    buffer.fill(0)
                    out.toByteArray()
                } ?: throw IOException("Could not read a local backup manifest.")
                val parsed = try { decodeManifest(bytes) } finally { bytes.fill(0) }
                verifyManifestFiles(folder, parsed)
                return parsed
            } catch (failure: Exception) {
                lastFailure = failure
            }
        }
        throw IOException(
            "No complete, verified local Vault backup generation was found.",
            lastFailure
        )
    }

    private fun verifyManifestFiles(folder: DocumentFile, manifest: BackupManifest) {
        val catalog = folder.findFile(manifest.catalogName)
            ?: throw IOException("A committed catalogue snapshot is missing.")
        require(catalog.length() == manifest.catalogSize) { "Committed catalogue size does not match." }
        val catalogHash = sha256Document(catalog)
        try { require(catalogHash.contentEquals(manifest.catalogDigest)) { "Committed catalogue integrity check failed." } }
        finally { catalogHash.fill(0) }

        val recovery = folder.findFile(manifest.recoveryName)
            ?: throw IOException("Recovery envelope is missing.")
        val recoveryHash = sha256Document(recovery)
        try { require(recoveryHash.contentEquals(manifest.recoveryDigest)) { "Recovery envelope integrity check failed." } }
        finally { recoveryHash.fill(0) }

        val recoveryAuth = folder.findFile(manifest.recoveryAuthName)
            ?: throw IOException("Recovery authentication file is missing.")
        manifest.recoveryAuthDigest?.let { expected ->
            val authHash = sha256Document(recoveryAuth)
            try { require(authHash.contentEquals(expected)) { "Recovery authentication integrity check failed." } }
            finally { authHash.fill(0) }
        }

        val objects = folder.findFile("objects")
            ?: throw IOException("Encrypted backup object folder is missing.")
        manifest.objects.forEach { item ->
            val objectDoc = objects.findFile(item.fileName)
                ?: throw IOException("A committed encrypted object is missing.")
            require(objectDoc.length() == item.size) { "Committed object size does not match." }
            val hash = sha256Document(objectDoc)
            try { require(hash.contentEquals(item.digest)) { "Committed object integrity check failed." } }
            finally { hash.fill(0) }
        }
    }

    private fun cleanupCommittedGenerations(folder: DocumentFile, objectFolder: DocumentFile) {
        // Keep every previously committed generation. In particular, an empty or
        // newly-created Vault must not remove the only usable older recovery set.
        if (!LocalVaultBackupCleanupPolicy.isPruningEnabled()) return
        var unreadableManifestCount = 0
        val parsed = folder.listFiles()
            .filter { it.isFile && it.name?.startsWith("manifest-") == true && it.name?.endsWith(".bin") == true }
            .mapNotNull { document ->
                try {
                    val bytes = context.contentResolver.openInputStream(document.uri)?.use { input ->
                        val out = ByteArrayOutputStream()
                        val buffer = ByteArray(16 * 1024)
                        try {
                            while (true) {
                                val count = input.read(buffer)
                                if (count < 0) break
                                if (out.size().toLong() + count > MAX_MANIFEST_BYTES) {
                                    throw IOException("Manifest is too large.")
                                }
                                out.write(buffer, 0, count)
                            }
                            out.toByteArray()
                        } finally {
                            buffer.fill(0)
                        }
                    } ?: throw IOException("Manifest is unavailable.")
                    val manifest = try { decodeManifest(bytes) } finally { bytes.fill(0) }
                    verifyManifestFiles(folder, manifest)
                    document to manifest
                } catch (_: Exception) {
                    // An unreadable manifest may be the only remaining pointer to valid
                    // encrypted data. Never delete it or prune any backup objects around it.
                    unreadableManifestCount++
                    null
                }
            }
            .sortedByDescending { it.second.generation }
        if (!LocalVaultBackupCleanupPolicy.canPrune(parsed.size, unreadableManifestCount)) {
            parsed.forEach { (_, manifest) ->
                manifest.catalogDigest.fill(0)
                manifest.recoveryDigest.fill(0)
                manifest.recoveryAuthDigest?.fill(0)
                manifest.objects.forEach { it.digest.fill(0) }
            }
            return
        }
        val keep = parsed.take(2)
        val keepManifestNames = keep.mapNotNull { it.first.name }.toSet()
        val keepCatalogNames = keep.map { it.second.catalogName }.toSet()
        val keepObjectNames = keep.flatMap { it.second.objects }.map { it.fileName }.toSet()
        val keepRecoveryNames = keep.flatMap {
            listOf(it.second.recoveryName, it.second.recoveryAuthName)
        }.toSet()

        parsed.drop(2).forEach { it.first.delete() }
        folder.listFiles().filter {
            it.isFile && it.name?.startsWith("manifest-") == true &&
                it.name?.endsWith(".bin") == true && it.name.orEmpty() !in keepManifestNames
        }.forEach { it.delete() }
        folder.listFiles().filter {
            it.isFile && it.name?.startsWith("catalog-") == true &&
                it.name?.endsWith(".enc") == true && it.name.orEmpty() !in keepCatalogNames
        }.forEach { it.delete() }
        objectFolder.listFiles().filter {
            it.isFile && it.name?.endsWith(".vault") == true &&
                it.name.orEmpty() !in keepObjectNames
        }.forEach { it.delete() }
        folder.listFiles().filter {
            it.isFile && (it.name?.startsWith("recovery-") == true) &&
                it.name.orEmpty() !in keepRecoveryNames
        }.forEach { it.delete() }

        parsed.forEach { (_, manifest) ->
            manifest.catalogDigest.fill(0)
            manifest.recoveryDigest.fill(0)
            manifest.recoveryAuthDigest?.fill(0)
            manifest.objects.forEach { it.digest.fill(0) }
        }
    }

    internal fun decodeManifest(bytes: ByteArray): BackupManifest {
        DataInputStream(ByteArrayInputStream(bytes)).use { input ->
            val magic = ByteArray(MAGIC.size)
            input.readFully(magic)
            require(magic.contentEquals(MAGIC)) { "Unsupported local Vault backup manifest." }
            val version = input.readInt()
            require(version in 1..VERSION) { "Unsupported local Vault backup version." }
            val generation = input.readLong()
            require(generation > 0L)
            val catalogName = input.readUTF()
            require(catalogName.matches(Regex("catalog-[0-9]+-[0-9a-fA-F-]{36}\\.enc"))) {
                "Invalid local Vault catalogue path."
            }
            val catalogSize = input.readLong()
            require(catalogSize > 0L)
            val catalogDigest = readDigest(input)
            val recoveryName: String
            val recoveryAuthName: String
            val recoveryDigest: ByteArray
            val recoveryAuthDigest: ByteArray?
            if (version >= 2) {
                recoveryName = input.readUTF()
                recoveryAuthName = input.readUTF()
                require(recoveryName.matches(Regex("recovery-[0-9]+-[0-9a-fA-F-]{36}\\.enc")))
                require(recoveryAuthName.matches(Regex("recovery-auth-[0-9]+-[0-9a-fA-F-]{36}\\.enc")))
                recoveryDigest = readDigest(input)
                recoveryAuthDigest = readDigest(input)
            } else {
                recoveryName = "recovery.enc"
                recoveryAuthName = "recovery-auth.enc"
                recoveryDigest = readDigest(input)
                recoveryAuthDigest = null
            }
            val count = input.readInt()
            require(count in 0..MAX_OBJECTS)
            val seen = mutableSetOf<String>()
            val objects = List(count) {
                val id = input.readUTF()
                require(runCatching { UUID.fromString(id).toString() == id }.getOrDefault(false))
                require(seen.add(id)) { "Duplicate encrypted object in local backup manifest." }
                val fileName = if (version >= 2) input.readUTF() else "$id.vault"
                if (version >= 2) {
                    require(fileName.matches(Regex("${Regex.escape(id)}-[0-9a-f]{64}\\.vault")))
                }
                val size = input.readLong()
                require(size > 0L)
                ObjectRecord(id, fileName, size, readDigest(input))
            }
            require(input.available() == 0) { "Unexpected data in local backup manifest." }
            return BackupManifest(
                generation, catalogName, catalogSize, catalogDigest,
                recoveryName, recoveryAuthName, recoveryDigest, recoveryAuthDigest, objects
            )
        }
    }

    private fun readDigest(input: DataInputStream): ByteArray {
        require(input.readInt() == 32) { "Invalid local backup digest." }
        return ByteArray(32).also(input::readFully)
    }

    private fun resolveBackupFolder(tree: DocumentFile, create: Boolean): DocumentFile {
        if (tree.name == "Local Vault Recovery" && tree.isDirectory) return tree
        val existingAppFolder = if (tree.name == "Habib Storage" && tree.isDirectory) {
            tree
        } else {
            tree.findFile("Habib Storage")?.takeIf { it.isDirectory }
        }
        val appFolder = existingAppFolder ?: if (create) {
            tree.createDirectory("Habib Storage")
                ?: throw IOException("Could not create the Habib Storage folder.")
        } else {
            throw IOException("Habib Storage backup folder was not found.")
        }
        val existingBackupFolder = appFolder.findFile("Local Vault Recovery")?.takeIf { it.isDirectory }
        return existingBackupFolder ?: if (create) {
            appFolder.createDirectory("Local Vault Recovery")
                ?: throw IOException("Could not create the Local Vault Recovery folder.")
        } else {
            throw IOException("Local Vault Recovery folder was not found.")
        }
    }

    /**
     * Each committed generation gets its own password-wrapped envelope pair.
     * This lets a password rotation publish a new pair without invalidating the
     * previous committed generation or overwriting its recovery material.
     */
    private fun createRecoveryEnvelope(
        folder: DocumentFile,
        temp: File,
        envelopeName: String,
        authName: String,
        passphrase: CharArray,
        recoveryCode: CharArray,
        crypto: VaultFileCrypto
    ): RecoveryPair {
        val envelopeFile = File(temp, envelopeName)
        val authFile = File(temp, authName)
        val passwordBytes = encodeChars(passphrase)
        try {
            FileOutputStream(envelopeFile).use { output ->
                crypto.encrypt(ByteArrayInputStream(passwordBytes), output, recoveryCode.copyOf())
                output.fd.sync()
            }
            val envelopeHash = sha256(envelopeFile)
            try {
                FileOutputStream(authFile).use { output ->
                    crypto.encrypt(ByteArrayInputStream(envelopeHash), output, passphrase.copyOf())
                    output.fd.sync()
                }
            } finally {
                envelopeHash.fill(0)
            }
            val envelope = copyVerifiedDocument(envelopeFile, folder, envelopeName)
            val auth = copyVerifiedDocument(authFile, folder, authName)
            return RecoveryPair(envelope, auth)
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
        }
    }

    internal fun encodeManifest(
        generation: Long,
        catalogName: String,
        catalogSize: Long,
        catalogDigest: ByteArray,
        recoveryName: String,
        recoveryAuthName: String,
        recoveryDigest: ByteArray,
        recoveryAuthDigest: ByteArray,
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
            out.writeUTF(recoveryName)
            out.writeUTF(recoveryAuthName)
            out.writeInt(recoveryDigest.size)
            out.write(recoveryDigest)
            out.writeInt(recoveryAuthDigest.size)
            out.write(recoveryAuthDigest)
            out.writeInt(objects.size)
            objects.forEach {
                out.writeUTF(it.id)
                out.writeUTF(it.fileName)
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
        return ByteArray(encoded.remaining()).also { encoded.get(it) }.also { if (encoded.hasArray()) encoded.array().fill(0) }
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

    private fun ByteArray.toHex(): String =
        joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private companion object {
        const val VERSION = 2
        private const val OWNER_MARKER_NAME = "vault-owner.bin"
        private val OWNER_MARKER_MAGIC = "HABIBVAULTOWNER".toByteArray(Charsets.US_ASCII)
        const val MAX_OBJECTS = 99_997
        const val MAX_MANIFEST_BYTES = 16 * 1024 * 1024
        val MAGIC = "HABIBLOCALVAULT".toByteArray(Charsets.US_ASCII)
    }
}
