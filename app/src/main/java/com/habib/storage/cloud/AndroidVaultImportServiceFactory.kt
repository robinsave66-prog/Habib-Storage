package com.habib.storage.cloud

import android.content.Context
import com.habib.storage.vault.EncryptedVaultCatalogStore
import com.habib.storage.vault.VaultCatalog
import com.habib.storage.vault.VaultEncryptedStagedFileStore
import com.habib.storage.vault.VaultFileCrypto
import com.habib.storage.vault.PendingVaultImportStore
import java.io.InputStream
import java.io.File
import java.io.FileOutputStream

/** Private Vault pipeline backed only by Android no-backup app-private storage. */
class AndroidVaultImportServiceFactory(context: Context) {
    private val appContext = context.applicationContext
    private val pendingImports = PendingVaultImportStore(appContext)

    fun create(): VaultImportService {
        val root = privateRoot()
        val crypto = VaultFileCrypto()
        val stagedStore = VaultEncryptedStagedFileStore(File(root, STAGED_DIRECTORY), crypto)
        val catalogStore = EncryptedVaultCatalogStore(File(root, CATALOG_FILE), crypto)
        val registrar = VaultCatalogImportRegistrar(
            catalogStore = catalogStore,
            settingsProvider = BackupSettingsRepository(appContext)::getSettings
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
        isVideo: Boolean
    ): String = pendingImports.enqueue(
        source = source,
        displayName = displayName,
        mimeType = mimeType,
        folder = if (isVideo) PendingVaultImportStore.VIDEOS_FOLDER else PendingVaultImportStore.PHOTOS_FOLDER
    )

    fun pendingImportCount(): Int = pendingImports.pendingCount()

    fun openCatalog(vaultPassphrase: CharArray): VaultCatalog {
        val file = File(privateRoot(), CATALOG_FILE)
        val store = EncryptedVaultCatalogStore(file, VaultFileCrypto())
        try {
            val opened = if (file.isFile) store.load(vaultPassphrase.copyOf()) else {
                store.save(VaultCatalog(), vaultPassphrase.copyOf())
                VaultCatalog()
            }
            // A damaged/unavailable pending item must never prevent the user from unlocking
            // their existing Vault. Failed items stay encrypted in the queue for retry.
            runCatching {
                pendingImports.importAll { encryptedInput, metadata ->
                    create().import(
                        source = encryptedInput,
                        displayName = metadata.displayName,
                        mimeType = metadata.mimeType,
                        vaultPassphrase = vaultPassphrase.copyOf(),
                        folder = metadata.folder
                    )
                }
            }
            return store.load(vaultPassphrase.copyOf())
        } finally {
            vaultPassphrase.fill('\u0000')
        }
    }

    fun saveCatalog(catalog: VaultCatalog, vaultPassphrase: CharArray) {
        EncryptedVaultCatalogStore(File(privateRoot(), CATALOG_FILE), VaultFileCrypto())
            .save(catalog, vaultPassphrase)
    }

    fun deleteLocalEncryptedObject(objectId: String) {
        VaultEncryptedStagedFileStore(File(privateRoot(), STAGED_DIRECTORY))
            .deleteObject(objectId)
    }

    fun hasVault(): Boolean = File(privateRoot(), CATALOG_FILE).isFile

    /**
     * Decrypts an image only into this app's private cache for an in-app preview.
     * The caller must delete the returned file when the preview closes.
     */
    fun decryptImagePreview(
        objectId: String,
        previewExtension: String,
        vaultPassphrase: CharArray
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
                val staged = VaultEncryptedStagedFileStore(File(privateRoot(), STAGED_DIRECTORY))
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
        vaultPassphrase: CharArray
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
                val staged = VaultEncryptedStagedFileStore(File(privateRoot(), STAGED_DIRECTORY))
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
        vaultPassphrase: CharArray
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
                val staged = VaultEncryptedStagedFileStore(File(privateRoot(), STAGED_DIRECTORY))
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
        const val PREVIEW_DIRECTORY = "private_vault_previews"
        const val ABANDONED_PREVIEW_MAX_AGE_MS = 7L * 24 * 60 * 60 * 1000
        private val activePreviewPaths: MutableSet<String> =
            java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    }
}
