package com.habib.storage.cloud

import com.habib.storage.vault.EncryptedVaultCatalogStore
import com.habib.storage.vault.VaultCatalogFile
import com.habib.storage.vault.VaultEncryptedStagedFileStore

/**
 * Registers a file after its encrypted staged object has been created.
 *
 * This is the import-to-catalogue boundary: capture the current backup mode
 * exactly once, persist it inside the encrypted catalogue, and never infer
 * eligibility later from the current mode alone.
 */
class VaultCatalogImportRegistrar(
    private val catalogStore: EncryptedVaultCatalogStore,
    private val uploadEnabled: Boolean = true,
    private val settingsProvider: () -> BackupSettings
) {
    fun registerImportedFile(
        encryptedFile: VaultCatalogFile,
        vaultPassphrase: CharArray
    ): VaultCatalogFile {
        val enrolledFile = if (uploadEnabled) {
            val enrollment = VaultUploadEnrollment.capture(
                fileId = encryptedFile.fileId,
                addedAtEpochMillis = encryptedFile.createdAtEpochMillis,
                settings = settingsProvider()
            )
            enrollment.applyTo(encryptedFile)
        } else {
            // Decoy Vault imports are permanently excluded from both manual and automatic
            // upload eligibility. They never inherit destinations or enrollment metadata.
            encryptedFile.copy(destinations = emptyList(), automaticEnrollmentGenerationAtAdd = null)
        }
        catalogStore.putFile(enrolledFile, vaultPassphrase)
        return enrolledFile
    }
    /**
     * Persists the opaque local object reference after encrypted staging.
     * If catalogue persistence fails, the staged object is deliberately retained
     * for safe reconciliation; the original source is never deleted here.
     */
    fun registerStagedFile(
        encryptedFile: VaultCatalogFile,
        stagedObject: VaultEncryptedStagedFileStore.StoredObject,
        vaultPassphrase: CharArray
    ): VaultCatalogFile {
        require(stagedObject.objectId.isNotBlank())
        require(stagedObject.originalSizeBytes == encryptedFile.originalSizeBytes) {
            "Staged object size does not match catalogue metadata."
        }
        val withLocalReference = encryptedFile.copy(
            encryptedObjectSizeBytes = stagedObject.encryptedSizeBytes,
            localEncryptedObjectId = stagedObject.objectId
        )
        return registerImportedFile(withLocalReference, vaultPassphrase)
    }

}
