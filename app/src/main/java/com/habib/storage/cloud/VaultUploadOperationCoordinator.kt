package com.habib.storage.cloud

import com.habib.storage.vault.VaultCatalog
import com.habib.storage.vault.VaultCatalogFile
import com.habib.storage.vault.VaultDestinationCopy
import com.habib.storage.vault.VaultRemoteCopyStatus
import java.io.InputStream

/** Persistence boundary kept small so the operation coordinator can be tested. */
interface VaultUploadCatalogAccess {
    fun load(passphrase: CharArray): VaultCatalog
    fun putFile(file: VaultCatalogFile, passphrase: CharArray)
}

class EncryptedVaultUploadCatalogAccess(
    private val store: com.habib.storage.vault.EncryptedVaultCatalogStore
) : VaultUploadCatalogAccess {
    override fun load(passphrase: CharArray): VaultCatalog = store.load(passphrase)
    override fun putFile(file: VaultCatalogFile, passphrase: CharArray) =
        store.putFile(file, passphrase)
}

/** Encrypted staged-file operations required by the upload worker. */
interface VaultUploadStagedFiles {
    /** Read-only access for upload. */
    fun openEncrypted(objectId: String): InputStream

    /** Remove an encrypted local object only after the catalogue no longer references it. */
    fun deleteObject(objectId: String)
}

class EncryptedVaultUploadStagedFiles(
    private val store: com.habib.storage.vault.VaultEncryptedStagedFileStore
) : VaultUploadStagedFiles {
    override fun openEncrypted(objectId: String): InputStream = store.openEncrypted(objectId)

    override fun deleteObject(objectId: String) {
        store.deleteObject(objectId)
    }
}

/**
 * Provider adapter must upload the encrypted bytes unchanged and independently
 * verify the resulting remote object before returning a VERIFIED receipt.
 * Implementations must not return VERIFIED based only on a successful HTTP response.
 */
fun interface VaultUploadProvider {
    fun uploadAndVerify(
        account: CloudAccount,
        file: VaultCatalogFile,
        encryptedBytes: InputStream
    ): VaultDestinationCopy
}

fun interface VaultUploadProviderResolver {
    fun resolve(provider: CloudProvider): VaultUploadProvider?
}

enum class VaultUploadOperationMode { MANUAL, AUTOMATIC }

data class VaultUploadOperationResult(
    val selectedDestinationIds: Set<String>,
    val verifiedDestinationIds: Set<String>,
    val failedDestinationIds: Set<String>,
    val skippedDestinationIds: Set<String>,
    val localStorageReleased: Boolean
)

/**
 * Executes one file's explicitly selected destination set as a single operation.
 * The local encrypted object is released only after every selected destination has
 * a verified receipt and no other active or recycled Vault entry references it.
 * No provider implementation is supplied by this class.
 */
class VaultUploadOperationCoordinator(
    private val catalog: VaultUploadCatalogAccess,
    private val stagedFiles: VaultUploadStagedFiles,
    private val accounts: CloudAccountRepository,
    private val settingsProvider: () -> BackupSettings,
    private val automaticDestinationIdsProvider: () -> Set<String>,
    private val providers: VaultUploadProviderResolver
) {
    @Synchronized
    fun execute(
        fileId: String,
        mode: VaultUploadOperationMode,
        manualDestinationIds: Set<String> = emptySet(),
        vaultPassphrase: CharArray
    ): VaultUploadOperationResult {
        require(fileId.isNotBlank())
        require(manualDestinationIds.none { it.isBlank() })
        require(mode == VaultUploadOperationMode.MANUAL || manualDestinationIds.isEmpty()) {
            "Manual destinations cannot be supplied for an automatic operation."
        }
        try {
            val settings = settingsProvider()
            val automaticDestinations = if (mode == VaultUploadOperationMode.AUTOMATIC) {
                automaticDestinationIdsProvider()
            } else emptySet()
            val initial = catalog.load(vaultPassphrase.copyOf())
            require(initial.uploadsAllowed) { "Uploads are disabled for this Vault." }
            val selectedFile = initial.files.firstOrNull { it.fileId == fileId }
                ?: throw IllegalArgumentException("Vault file was not found.")
            val selections = if (mode == VaultUploadOperationMode.MANUAL) {
                mapOf(fileId to manualDestinationIds)
            } else emptyMap()
            val plan = VaultUploadQueuePlanner.createPlan(
                catalog = initial,
                settings = settings,
                manualSelections = selections,
                automaticDestinationIds = automaticDestinations
            )
            val tasks = plan.tasks.filter { it.fileId == fileId }
            val selectedDestinations = when (mode) {
                VaultUploadOperationMode.MANUAL -> manualDestinationIds
                VaultUploadOperationMode.AUTOMATIC -> automaticDestinations
            }
            require(selectedDestinations.isNotEmpty()) { "No upload destinations were selected." }

            val verified = linkedSetOf<String>()
            val failed = linkedSetOf<String>()
            val skipped = plan.skipped.keys.filter { it.first == fileId }.map { it.second }.toMutableSet()

            // Existing verified copies count as complete for this selected operation.
            selectedFile.destinations.filter {
                it.accountId in selectedDestinations &&
                    it.status == VaultRemoteCopyStatus.VERIFIED &&
                    !it.remoteObjectId.isNullOrBlank() &&
                    it.actualRemoteSizeBytes == selectedFile.encryptedObjectSizeBytes &&
                    it.lastVerifiedAtEpochMillis != null
            }.forEach { verified += it.accountId }

            tasks.forEach { task ->
                val account = accounts.getAccounts().firstOrNull { it.id == task.destinationAccountId }
                if (account == null || !account.enabled ||
                    account.connectionState != CloudConnectionState.CONNECTED) {
                    failed += task.destinationAccountId
                    persistCopy(
                        fileId, task.destinationAccountId,
                        VaultDestinationCopy(
                            accountId = task.destinationAccountId,
                            remoteObjectId = null,
                            status = VaultRemoteCopyStatus.FAILED,
                            lastErrorCode = "DESTINATION_NOT_CONNECTED"
                        ),
                        vaultPassphrase
                    )
                    return@forEach
                }
                val provider = providers.resolve(account.provider)
                if (provider == null) {
                    failed += account.id
                    persistCopy(
                        fileId, account.id,
                        VaultDestinationCopy(
                            accountId = account.id,
                            remoteObjectId = null,
                            status = VaultRemoteCopyStatus.FAILED,
                            lastErrorCode = "PROVIDER_NOT_IMPLEMENTED"
                        ),
                        vaultPassphrase
                    )
                    return@forEach
                }

                persistCopy(
                    fileId, account.id,
                    VaultDestinationCopy(
                        accountId = account.id,
                        remoteObjectId = null,
                        status = VaultRemoteCopyStatus.UPLOADING
                    ),
                    vaultPassphrase
                )
                try {
                    val currentFile = catalog.load(vaultPassphrase.copyOf()).files
                        .firstOrNull { it.fileId == fileId }
                        ?: throw IllegalStateException("Vault catalogue entry disappeared.")
                    val localId = currentFile.localEncryptedObjectId
                        ?: throw IllegalStateException("Local encrypted original is unavailable.")
                    val receipt = stagedFiles.openEncrypted(localId).use { input ->
                        provider.uploadAndVerify(account, currentFile, input)
                    }
                    require(receipt.accountId == account.id) { "Provider returned a receipt for another account." }
                    require(receipt.status == VaultRemoteCopyStatus.VERIFIED) {
                        "Provider did not verify the uploaded remote object."
                    }
                    require(!receipt.remoteObjectId.isNullOrBlank()) { "Verified receipt has no remote object ID." }
                    require(receipt.actualRemoteSizeBytes == currentFile.encryptedObjectSizeBytes) {
                        "Remote object size does not match the encrypted staged object."
                    }
                    require(receipt.lastVerifiedAtEpochMillis != null) {
                        "Verified receipt has no verification timestamp."
                    }
                    persistCopy(fileId, account.id, receipt, vaultPassphrase)
                    verified += account.id
                } catch (error: Exception) {
                    failed += account.id
                    persistCopy(
                        fileId, account.id,
                        VaultDestinationCopy(
                            accountId = account.id,
                            remoteObjectId = null,
                            status = VaultRemoteCopyStatus.FAILED,
                            lastErrorCode = error.javaClass.simpleName.take(80)
                        ),
                        vaultPassphrase
                    )
                }
            }

            var localStorageReleased = false
            if (failed.isEmpty()) {
                val latest = catalog.load(vaultPassphrase.copyOf())
                val latestFile = latest.files.singleOrNull { it.fileId == fileId }
                val localObjectId = latestFile?.localEncryptedObjectId
                val everySelectedCopyVerified = latestFile != null && selectedDestinations.all { destinationId ->
                    latestFile.destinations.any { copy ->
                        copy.accountId == destinationId &&
                            copy.status == VaultRemoteCopyStatus.VERIFIED &&
                            !copy.remoteObjectId.isNullOrBlank() &&
                            copy.actualRemoteSizeBytes == latestFile.encryptedObjectSizeBytes &&
                            copy.lastVerifiedAtEpochMillis != null
                    }
                }
                if (everySelectedCopyVerified && !localObjectId.isNullOrBlank()) {
                    val sharedElsewhere = latest.files.any { other ->
                        other.fileId != fileId && other.localEncryptedObjectId == localObjectId
                    } || latest.recycleBin.any { entry ->
                        entry.file.localEncryptedObjectId == localObjectId
                    }
                    // Mark this entry remote-only first. Shared encrypted objects
                    // remain available to every other active or recycled entry.
                    catalog.putFile(
                        latestFile.copy(localEncryptedObjectId = null),
                        vaultPassphrase.copyOf()
                    )
                    if (!sharedElsewhere) {
                        // Delete only after the final catalogue reference is gone.
                        // If cleanup fails, restore this entry's local reference.
                        try {
                            stagedFiles.deleteObject(localObjectId)
                            localStorageReleased = true
                        } catch (cleanupFailure: Exception) {
                            try {
                                catalog.putFile(latestFile, vaultPassphrase.copyOf())
                            } catch (restoreFailure: Exception) {
                                cleanupFailure.addSuppressed(restoreFailure)
                                throw IllegalStateException(
                                    "Remote copies were verified, but local Vault cleanup could not be finalized safely.",
                                    cleanupFailure
                                )
                            }
                        }
                    }
                }
            }

            return VaultUploadOperationResult(
                selectedDestinationIds = selectedDestinations,
                verifiedDestinationIds = verified,
                failedDestinationIds = failed,
                skippedDestinationIds = skipped,
                localStorageReleased = localStorageReleased
            )
        } finally {
            vaultPassphrase.fill('\u0000')
        }
    }

    private fun persistCopy(
        fileId: String,
        destinationId: String,
        copy: VaultDestinationCopy,
        passphrase: CharArray
    ) {
        val current = catalog.load(passphrase.copyOf())
        val file = current.files.firstOrNull { it.fileId == fileId }
            ?: throw IllegalStateException("Vault catalogue entry disappeared.")
        val updated = file.copy(
            destinations = file.destinations.filterNot { it.accountId == destinationId } + copy
        )
        catalog.putFile(updated, passphrase.copyOf())
    }
}
