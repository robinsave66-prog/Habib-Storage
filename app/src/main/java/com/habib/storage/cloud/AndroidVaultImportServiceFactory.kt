package com.habib.storage.cloud

import android.content.Context
import com.habib.storage.vault.EncryptedVaultCatalogStore
import com.habib.storage.vault.VaultEncryptedStagedFileStore
import com.habib.storage.vault.VaultFileCrypto
import java.io.File

/**
 * Creates the real Private Vault import pipeline using only Android's
 * no-backup app-private storage. Neither staged originals nor the catalogue
 * are placed in shared storage or included in Android Auto Backup.
 *
 * The caller must supply the Vault password for each import; this factory
 * never persists or caches it.
 */
class AndroidVaultImportServiceFactory(context: Context) {
    private val appContext = context.applicationContext

    fun create(): VaultImportService {
        val root = File(appContext.noBackupFilesDir, VAULT_DIRECTORY)
        if (!root.exists() && !root.mkdirs()) {
            throw IllegalStateException("Unable to create private Vault storage.")
        }
        check(root.isDirectory && root.canonicalFile == root.absoluteFile.canonicalFile) {
            "Private Vault storage path is not a directory."
        }

        val crypto = VaultFileCrypto()
        val stagedStore = VaultEncryptedStagedFileStore(File(root, STAGED_DIRECTORY), crypto)
        val catalogStore = EncryptedVaultCatalogStore(File(root, CATALOG_FILE), crypto)
        val settingsRepository = BackupSettingsRepository(appContext)
        val registrar = VaultCatalogImportRegistrar(
            catalogStore = catalogStore,
            settingsProvider = settingsRepository::getSettings
        )

        return VaultImportService(
            stage = { input, passphrase -> stagedStore.store(input, passphrase) },
            register = { entry, stagedObject, passphrase ->
                registrar.registerStagedFile(entry, stagedObject, passphrase)
            }
        )
    }

    private companion object {
        const val VAULT_DIRECTORY = "private_vault"
        const val STAGED_DIRECTORY = "staged"
        const val CATALOG_FILE = "catalog.enc"
    }
}
