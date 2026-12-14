package com.habib.storage.cloud

import android.content.Context
import com.habib.storage.vault.EncryptedVaultCatalogStore
import com.habib.storage.vault.VaultCatalog
import com.habib.storage.vault.VaultEncryptedStagedFileStore
import com.habib.storage.vault.VaultFileCrypto
import com.habib.storage.vault.VaultKind
import com.habib.storage.vault.PendingVaultImportStore
import java.io.InputStream
import java.io.File
import java.io.FileOutputStream

data class OpenedPrivateVault(val catalog: VaultCatalog, val kind: VaultKind)

/** Private Vault pipeline backed only by Android no-backup app-private storage. */
class AndroidVaultImportServiceFactory(context: Context) {
    private val appContext = context.applicationContext
    private val pendingImports = PendingVaultImportStore(appContext)
    private val fakePasswordManager by lazy { FakeVaultPasswordManager(privateRoot()) }
    private val originalPasswordManager by lazy { OriginalVaultPasswordManager(privateRoot()) }

    fun create(kind: VaultKind = VaultKind.ORIGINAL): VaultImportService {
        val root = privateRoot()
        val crypto = VaultFileCrypto()
        val stagedStore = VaultEncryptedStagedFileStore(File(root, stagedDirectory(kind)), crypto)
        val catalogStore = EncryptedVaultCatalogStore(
            File(root, catalogFileName(kind)),
            crypto,
            uploadsAllowedIfNew = kind == VaultKind.ORIGINAL
        )
        val registrar = VaultCatalogImportRegistrar(
            catalogStore = catalogStore,
            settingsProvider = if (kind == VaultKind.ORIGINAL) {
                BackupSettingsRepository(appContext)::getSettings
            } else {
                { BackupSettings(mode = BackupSettings.MODE_MANUAL_ONLY) }
            },
            uploadEnabled = kind == VaultKind.ORIGINAL
        )
        return VaultImportService(
            stage = { input, passphrase -> stagedStore.store(input, passphrase) },
            register = { entry, stagedObject, passphrase ->
                registrar.registerStagedFile(entry, stagedObject, passphrase)
            }
        )
    }

    /**
     * Opens an existing encrypted catalogue or creates an empty one on first use.
     * The supplied password is consumed and cleared by the store.
     */
    fun enqueueLockedImport(
        source: InputStream,
        displayName: String,
        mimeType: String?,
        isVideo: Boolean,
        isAudio: Boolean = false
    ): String = pendingImports.enqueue(
        source = source,
        displayName = displayName,
        mimeType = mimeType,
        folder = when {
            isVideo -> PendingVaultImportStore.VIDEOS_FOLDER
            isAudio -> PendingVaultImportStore.AUDIO_FOLDER
            else -> PendingVaultImportStore.PICTURES_FOLDER
        }
    )

    fun pendingImportCount(): Int = pendingImports.pendingCount()

    fun openCatalog(vaultPassphrase: CharArray): VaultCatalog =
        openCatalogForKind(VaultKind.ORIGINAL, vaultPassphrase, processPendingImports = true)

    private fun openCatalogForKind(
        kind: VaultKind,
        vaultPassphrase: CharArray,
        processPendingImports: Boolean
    ): VaultCatalog {
        val file = File(privateRoot(), catalogFileName(kind))
        val store = EncryptedVaultCatalogStore(
            file,
            VaultFileCrypto(),
            uploadsAllowedIfNew = kind == VaultKind.ORIGINAL
        )
        try {
            val opened = if (file.isFile) store.load(vaultPassphrase.copyOf()) else {
                val emptyCatalog = VaultCatalog(uploadsAllowed = kind == VaultKind.ORIGINAL)
                store.save(emptyCatalog, vaultPassphrase.copyOf())
                emptyCatalog
            }
            if (processPendingImports && kind == VaultKind.ORIGINAL) {
                // The legacy gallery transfer queue belongs only to the Original Vault.
                // Decoy unlocks must never consume or expose these queued items.
                runCatching {
                    pendingImports.importAll { encryptedInput, metadata ->
                        create(VaultKind.ORIGINAL).import(
                            source = encryptedInput,
                            displayName = metadata.displayName,
                            mimeType = metadata.mimeType,
                            vaultPassphrase = vaultPassphrase.copyOf(),
                            folder = metadata.folder
                        )
                    }
                }
            }
            return if (processPendingImports) store.load(vaultPassphrase.copyOf()) else opened
        } finally {
            vaultPassphrase.fill('\u0000')
        }
    }

    /** Password routing: either credential opens only its matching encrypted catalogue. */
    fun openByPassword(vaultPassphrase: CharArray): OpenedPrivateVault {
        try {
            originalPasswordManager.recoverInterruptedMigration()
            val originalFile = File(privateRoot(), catalogFileName(VaultKind.ORIGINAL))
            if (!originalFile.isFile) {
                return OpenedPrivateVault(
                    openCatalogForKind(VaultKind.ORIGINAL, vaultPassphrase.copyOf(), processPendingImports = true),
                    VaultKind.ORIGINAL
                )
            }
            runCatching {
                openCatalogForKind(VaultKind.ORIGINAL, vaultPassphrase.copyOf(), processPendingImports = true)
            }.getOrNull()?.let { return OpenedPrivateVault(it, VaultKind.ORIGINAL) }

            // Only repair the Fake namespace after Original authentication failed;
            // a Fake Vault recovery issue must never prevent access to Original Vault.
            fakePasswordManager.recoverInterruptedMigration()
            val fakeFile = File(privateRoot(), catalogFileName(VaultKind.FAKE))
            if (fakeFile.isFile) {
                runCatching {
                    openCatalogForKind(VaultKind.FAKE, vaultPassphrase.copyOf(), processPendingImports = false)
                }.getOrNull()?.let { return OpenedPrivateVault(it, VaultKind.FAKE) }
            }
            throw IllegalArgumentException("Incorrect Vault password.")
        } finally {
            vaultPassphrase.fill('\u0000')
        }
    }

    /** Change the Original Vault password after re-encrypting its catalogue and local objects. */
    fun changeOriginalVaultPassword(currentPassphrase: CharArray, newPassphrase: CharArray) =
        OriginalVaultPasswordManager(privateRoot()).change(currentPassphrase, newPassphrase)

    /** Creates the separate decoy catalogue only after the Original password is verified. */
    fun createFakeVault(originalPassphrase: CharArray, fakePassphrase: CharArray) =
        fakePasswordManager.create(originalPassphrase, fakePassphrase)

    /** Change the Fake Vault password after authenticating both vault credentials. */
    fun changeFakeVaultPassword(
        originalPassphrase: CharArray,
        currentFakePassphrase: CharArray,
        newFakePassphrase: CharArray
    ) = fakePasswordManager.change(originalPassphrase, currentFakePassphrase, newFakePassphrase)

    /** Recover a forgotten Fake Vault password using the Original Vault credential. */
    fun recoverFakeVaultPassword(
        originalPassphrase: CharArray,
        newFakePassphrase: CharArray
    ) = fakePasswordManager.recover(originalPassphrase, newFakePassphrase)

    fun hasFakeVaultRecovery(): Boolean {
        fakePasswordManager.recoverInterruptedMigration()
        return File(privateRoot(), FAKE_RECOVERY_FILE).isFile
    }

    fun saveCatalog(
        catalog: VaultCatalog,
        vaultPassphrase: CharArray,
        kind: VaultKind = VaultKind.ORIGINAL
    ) {
        EncryptedVaultCatalogStore(
            File(privateRoot(), catalogFileName(kind)),
            VaultFileCrypto(),
            uploadsAllowedIfNew = kind == VaultKind.ORIGINAL
        )
            .save(catalog, vaultPassphrase)
    }

    fun deleteLocalEncryptedObject(objectId: String, kind: VaultKind = VaultKind.ORIGINAL) {
        VaultEncryptedStagedFileStore(File(privateRoot(), stagedDirectory(kind)))
            .deleteObject(objectId)
    }

    fun hasVault(): Boolean = File(privateRoot(), catalogFileName(VaultKind.ORIGINAL)).isFile

    fun hasFakeVault(): Boolean {
        fakePasswordManager.recoverInterruptedMigration()
        return File(privateRoot(), catalogFileName(VaultKind.FAKE)).isFile
    }

    private fun catalogFileName(kind: VaultKind): String =
        if (kind == VaultKind.ORIGINAL) CATALOG_FILE else FAKE_CATALOG_FILE

    private fun stagedDirectory(kind: VaultKind): String =
        if (kind == VaultKind.ORIGINAL) STAGED_DIRECTORY else FAKE_STAGED_DIRECTORY

    /**
     * Decrypts an image only into this app's private cache for an in-app preview.
     * The caller must delete the returned file when the preview closes.
     */
    fun decryptImagePreview(
        objectId: String,
        previewExtension: String,
        vaultPassphrase: CharArray,
        kind: VaultKind = VaultKind.ORIGINAL
    ): File {
        check(previewExtension in setOf("jpg", "jpeg", "png", "webp", "gif", "img")) {
            "Unsupported private preview image format."
        }
        val directory = File(appContext.cacheDir, PREVIEW_DIRECTORY)
        try {
            if (!directory.exists() && !directory.mkdirs()) {
                throw IllegalStateException("Unable to create private preview cache.")
            }
            check(directory.isDirectory && !java.nio.file.Files.isSymbolicLink(directory.toPath())) {
                "Preview cache is not a safe directory."
            }
            check(directory.canonicalFile.parentFile == appContext.cacheDir.canonicalFile) {
                "Preview cache escaped app-private storage."
            }
            // Remove abandoned previews left by a process termination.
            directory.listFiles().orEmpty().forEach { stale ->
                if (
                    stale.isFile &&
                    !java.nio.file.Files.isSymbolicLink(stale.toPath()) &&
                    stale.canonicalPath !in activePreviewPaths &&
                    System.currentTimeMillis() - stale.lastModified() > ABANDONED_PREVIEW_MAX_AGE_MS
                ) stale.delete()
            }
            val preview = File.createTempFile("vault-preview-", ".$previewExtension", directory)
            try {
                val staged = VaultEncryptedStagedFileStore(File(privateRoot(), stagedDirectory(kind)))
                staged.openEncrypted(objectId).use { encrypted ->
                    FileOutputStream(preview).use { output ->
                        VaultFileCrypto().decrypt(encrypted, output, vaultPassphrase.copyOf())
                        output.fd.sync()
                    }
                }
                check(preview.isFile && preview.length() > 0L) { "The encrypted image is empty." }
                activePreviewPaths.add(preview.canonicalPath)
                return preview
            } catch (failure: Exception) {
                preview.delete()
                throw failure
            }
        } finally {
            vaultPassphrase.fill('\u0000')
        }
    }


    /**
     * Decrypts a video only into app-private cache for in-app playback.
     * The caller must stop playback and delete the returned file when closed.
     */
    fun decryptVideoPreview(
        objectId: String,
        previewExtension: String,
        vaultPassphrase: CharArray,
        kind: VaultKind = VaultKind.ORIGINAL
    ): File {
        check(previewExtension in setOf("mp4", "m4v", "3gp", "webm", "mkv", "mov")) {
            "Unsupported private preview video format."
        }
        val directory = File(appContext.cacheDir, PREVIEW_DIRECTORY)
        try {
            if (!directory.exists() && !directory.mkdirs()) {
                throw IllegalStateException("Unable to create private preview cache.")
            }
            check(directory.isDirectory && !java.nio.file.Files.isSymbolicLink(directory.toPath())) {
                "Preview cache is not a safe directory."
            }
            check(directory.canonicalFile.parentFile == appContext.cacheDir.canonicalFile) {
                "Preview cache escaped app-private storage."
            }
            directory.listFiles().orEmpty().forEach { stale ->
                if (
                    stale.isFile &&
                    !java.nio.file.Files.isSymbolicLink(stale.toPath()) &&
                    stale.canonicalPath !in activePreviewPaths &&
                    System.currentTimeMillis() - stale.lastModified() > ABANDONED_PREVIEW_MAX_AGE_MS
                ) stale.delete()
            }
            val preview = File.createTempFile("vault-video-preview-", ".$previewExtension", directory)
            try {
                val staged = VaultEncryptedStagedFileStore(File(privateRoot(), stagedDirectory(kind)))
                staged.openEncrypted(objectId).use { encrypted ->
                    FileOutputStream(preview).use { output ->
                        VaultFileCrypto().decrypt(encrypted, output, vaultPassphrase.copyOf())
                        output.fd.sync()
                    }
                }
                check(preview.isFile && preview.length() > 0L) { "The encrypted video is empty." }
                activePreviewPaths.add(preview.canonicalPath)
                return preview
            } catch (failure: Exception) {
                preview.delete()
                throw failure
            }
        } finally {
            vaultPassphrase.fill('\u0000')
        }
    }


    /**
     * Decrypts a PDF only into app-private cache for in-app rendering.
     * The caller must close its PdfRenderer and delete the returned file.
     */
    fun decryptPdfPreview(
        objectId: String,
        vaultPassphrase: CharArray,
        kind: VaultKind = VaultKind.ORIGINAL
    ): File {
        val directory = File(appContext.cacheDir, PREVIEW_DIRECTORY)
        try {
            if (!directory.exists() && !directory.mkdirs()) {
                throw IllegalStateException("Unable to create private preview cache.")
            }
            check(directory.isDirectory && !java.nio.file.Files.isSymbolicLink(directory.toPath())) {
                "Preview cache is not a safe directory."
            }
            check(directory.canonicalFile.parentFile == appContext.cacheDir.canonicalFile) {
                "Preview cache escaped app-private storage."
            }
            directory.listFiles().orEmpty().forEach { stale ->
                if (
                    stale.isFile &&
                    !java.nio.file.Files.isSymbolicLink(stale.toPath()) &&
                    stale.canonicalPath !in activePreviewPaths &&
                    System.currentTimeMillis() - stale.lastModified() > ABANDONED_PREVIEW_MAX_AGE_MS
                ) stale.delete()
            }
            val preview = File.createTempFile("vault-pdf-preview-", ".pdf", directory)
            try {
                val staged = VaultEncryptedStagedFileStore(File(privateRoot(), stagedDirectory(kind)))
                staged.openEncrypted(objectId).use { encrypted ->
                    FileOutputStream(preview).use { output ->
                        VaultFileCrypto().decrypt(encrypted, output, vaultPassphrase.copyOf())
                        output.fd.sync()
                    }
                }
                check(preview.isFile && preview.length() > 0L) { "The encrypted PDF is empty." }
                activePreviewPaths.add(preview.canonicalPath)
                return preview
            } catch (failure: Exception) {
                preview.delete()
                throw failure
            }
        } finally {
            vaultPassphrase.fill('\u0000')
        }
    }

    /** Releases a decrypted preview only when it belongs to this app's private preview cache. */
    fun releasePreviewFile(preview: File) {
        val directory = File(appContext.cacheDir, PREVIEW_DIRECTORY)
        val safePreview = runCatching { preview.canonicalFile }.getOrNull() ?: return
        if (safePreview.parentFile != directory.canonicalFile) return
        if (!safePreview.name.startsWith("vault-") || java.nio.file.Files.isSymbolicLink(safePreview.toPath())) return
        activePreviewPaths.remove(safePreview.path)
        safePreview.delete()
    }

    private fun privateRoot(): File {
        val root = File(appContext.noBackupFilesDir, VAULT_DIRECTORY)
        if (!root.exists() && !root.mkdirs()) {
            throw IllegalStateException("Unable to create private Vault storage.")
        }
        check(root.isDirectory && root.canonicalFile == root.absoluteFile.canonicalFile) {
            "Private Vault storage path is not a directory."
        }
        return root
    }

    private companion object {
        const val VAULT_DIRECTORY = "private_vault"
        const val STAGED_DIRECTORY = "staged"
        const val CATALOG_FILE = "catalog.enc"
        const val FAKE_CATALOG_FILE = "decoy_catalog.enc"
        const val FAKE_STAGED_DIRECTORY = "decoy_staged"
        const val FAKE_RECOVERY_FILE = "decoy_recovery.enc"
        const val PREVIEW_DIRECTORY = "private_vault_previews"
        const val ABANDONED_PREVIEW_MAX_AGE_MS = 7L * 24 * 60 * 60 * 1000
        private val activePreviewPaths: MutableSet<String> =
            java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    }
}
