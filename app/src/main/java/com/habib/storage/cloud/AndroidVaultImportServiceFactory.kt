package com.habib.storage.cloud

import android.content.Context
import com.habib.storage.vault.EncryptedVaultCatalogStore
import com.habib.storage.vault.VaultCatalog
import com.habib.storage.vault.VaultEncryptedStagedFileStore
import com.habib.storage.vault.VaultFileCrypto
import java.io.File

/** Private Vault pipeline backed only by Android no-backup app-private storage. */
class AndroidVaultImportServiceFactory(context: Context) {
    private val appContext = context.applicationContext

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
    fun openCatalog(vaultPassphrase: CharArray): VaultCatalog {
        val file = File(privateRoot(), CATALOG_FILE)
        val store = EncryptedVaultCatalogStore(file, VaultFileCrypto())
        return if (file.isFile) store.load(vaultPassphrase) else {
            store.save(VaultCatalog(), vaultPassphrase)
            VaultCatalog()
        }
    }

    fun hasVault(): Boolean = File(privateRoot(), CATALOG_FILE).isFile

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
    }
}
