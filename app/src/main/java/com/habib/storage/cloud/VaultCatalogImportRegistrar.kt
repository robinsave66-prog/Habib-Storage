package com.habib.storage.cloud

import com.habib.storage.vault.EncryptedVaultCatalogStore
import com.habib.storage.vault.VaultCatalogFile

/**
 * Registers a file after its encrypted staged object has been created.
 *
 * This is the import-to-catalogue boundary: capture the current backup mode
 * exactly once, persist it inside the encrypted catalogue, and never infer
 * eligibility later from the current mode alone.
 */
class VaultCatalogImportRegistrar(
    private val catalogStore: EncryptedVaultCatalogStore,
    private val settingsProvider: () -> BackupSettings
) {
    fun registerImportedFile(
        encryptedFile: VaultCatalogFile,
        vaultPassphrase: CharArray
    ): VaultCatalogFile {
        val enrollment = VaultUploadEnrollment.capture(
            fileId = encryptedFile.fileId,
            addedAtEpochMillis = encryptedFile.createdAtEpochMillis,
            settings = settingsProvider()
        )
        val enrolledFile = enrollment.applyTo(encryptedFile)
        catalogStore.putFile(enrolledFile, vaultPassphrase)
        return enrolledFile
    }
}
