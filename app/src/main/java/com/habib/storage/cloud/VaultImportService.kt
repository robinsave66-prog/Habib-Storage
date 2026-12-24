package com.habib.storage.cloud

import com.habib.storage.vault.VaultCatalogFile
import com.habib.storage.vault.VaultEncryptedStagedFileStore
import java.io.InputStream

/**
 * App-facing import boundary for Private Vault.
 *
 * The selected source stream is encrypted into app-private staging before the
 * encrypted catalogue is updated. The source is never moved or deleted. If
 * catalogue registration fails, the staged object is intentionally retained
 * for reconciliation rather than risking data loss.
 */
class VaultImportService(
    private val stage: (InputStream, CharArray) -> VaultEncryptedStagedFileStore.StoredObject,
    private val register: (
        VaultCatalogFile,
        VaultEncryptedStagedFileStore.StoredObject,
        CharArray
    ) -> VaultCatalogFile,
    private val clock: () -> Long = System::currentTimeMillis
) {
    fun import(
        source: InputStream,
        displayName: String,
        mimeType: String?,
        vaultPassphrase: CharArray,
        folder: String? = null,
        fileId: String = java.util.UUID.randomUUID().toString()
    ): VaultCatalogFile {
        require(displayName.isNotBlank()) { "A file name is required." }
        require(mimeType == null || mimeType.isNotBlank()) { "MIME type must be null or nonblank." }
        try {
            val staged = source.use { input -> stage(input, vaultPassphrase.copyOf()) }
            require(staged.objectId.isNotBlank()) { "Staging returned an empty object ID." }
            require(staged.originalSizeBytes >= 0L && staged.encryptedSizeBytes > 0L) {
                "Staging returned invalid file sizes."
            }

            require(fileId.isNotBlank()) { "A stable Vault file identity is required." }
            val entry = VaultCatalogFile(
                fileId = fileId,
                encryptedName = displayName,
                encryptedFolder = folder,
                encryptedMimeType = mimeType,
                createdAtEpochMillis = clock(),
                originalSizeBytes = staged.originalSizeBytes,
                encryptedObjectSizeBytes = staged.encryptedSizeBytes
            )
            return register(entry, staged, vaultPassphrase.copyOf())
        } finally {
            vaultPassphrase.fill('\u0000')
        }
    }
}
