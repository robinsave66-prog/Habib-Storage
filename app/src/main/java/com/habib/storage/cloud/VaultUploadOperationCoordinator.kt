package com.habib.storage.cloud

import com.habib.storage.vault.VaultCatalog
import com.habib.storage.vault.VaultCatalogFile
import com.habib.storage.vault.VaultCatalogMutations
import com.habib.storage.vault.VaultDestinationCopy
import com.habib.storage.vault.VaultRemoteCopyStatus
import java.io.InputStream

/** Persistence boundary kept small so the operation coordinator can be tested. */
interface VaultUploadCatalogAccess {
    fun load(passphrase: CharArray): VaultCatalog
    fun putFile(file: VaultCatalogFile, passphrase: CharArray)

    /** Updates one current entry; concrete encrypted stores override this atomically. */
    fun updateFile(
        fileId: String,
        passphrase: CharArray,
        mutation: (VaultCatalogFile) -> VaultCatalogFile
    ) {
        val latest = load(passphrase.copyOf())
        val current = latest.files.firstOrNull { it.fileId == fileId }
            ?: throw IllegalStateException("Vault catalogue entry disappeared.")
        putFile(mutation(current), passphrase)
    }
}

class EncryptedVaultUploadCatalogAccess(
    private val store: com.habib.storage.vault.EncryptedVaultCatalogStore
) : VaultUploadCatalogAccess {
    override fun load(passphrase: CharArray): VaultCatalog = store.load(passphrase)
    override fun putFile(file: VaultCatalogFile, passphrase: CharArray) =
        store.putFile(file, passphrase)

    override fun updateFile(
        fileId: String,
        passphrase: CharArray,
        mutation: (VaultCatalogFile) -> VaultCatalogFile
    ) {
        store.update(passphrase) { latest ->
            val current = latest.files.firstOrNull { it.fileId == fileId }
                ?: throw IllegalStateException("Vault catalogue entry disappeared.")
            VaultCatalogMutations.putFile(latest, mutation(current))
        }
    }
}

/** Encrypted staged-file operations required by the upload worker. */
interface VaultUploadStagedFiles {
    /** Read-only access for upload. */
    fun openEncrypted(objectId: String): InputStream
}

class EncryptedVaultUploadStagedFiles(
    private val store: com.habib.storage.vault.VaultEncryptedStagedFileStore
) : VaultUploadStagedFiles {
    override fun openEncrypted(objectId: String): InputStream = store.openEncrypted(objectId)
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

    /** Retry hook: providers may resume a previously recorded remote object instead of creating a copy. */
    fun uploadAndVerify(
        account: CloudAccount,
        file: VaultCatalogFile,
        encryptedBytes: InputStream,
        previousRemoteObjectId: String?
    ): VaultDestinationCopy = uploadAndVerify(account, file, encryptedBytes)
}

fun interface VaultUploadProviderResolver {
    fun resolve(provider: CloudProvider): VaultUploadProvider?
}

enum class VaultUploadOperationMode { MANUAL, AUTOMATIC }

data class VaultUploadOperationResult(
    val selectedDestinationIds: Set<String>,
    val verifiedDestinationIds: Set<String>,
    val failedDestinationIds: Set<String>,
    val skippedDestinationIds: Set<String>
)

/**
 * Executes one file's explicitly selected destination set as a single operation.
 * Uploading creates independent cloud backup copies. The encrypted local object
 * and its catalogue reference are always retained for offline Original Vault access.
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
            val currentAccounts = accounts.getAccounts()
            val accountById = currentAccounts.associateBy { it.id }
            val destinationGenerations = currentAccounts.associate { it.id to it.vaultBackupGeneration }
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
                automaticDestinationIds = automaticDestinations,
                // A persisted UPLOADING state may belong to a process killed before
                // the provider completed. This execution reclaims it from local staging.
                retryInterruptedUploads = true,
                destinationGenerations = destinationGenerations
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
                    it.accountGeneration == (destinationGenerations[it.accountId] ?: 0L) &&
                    it.status == VaultRemoteCopyStatus.VERIFIED &&
                    !it.remoteObjectId.isNullOrBlank() &&
                    it.actualRemoteSizeBytes == selectedFile.encryptedObjectSizeBytes &&
                    it.lastVerifiedAtEpochMillis != null
            }.forEach { verified += it.accountId }

            tasks.forEach { task ->
                val previousCopy = selectedFile.destinations.firstOrNull {
                    it.accountId == task.destinationAccountId &&
                        it.accountGeneration == (destinationGenerations[task.destinationAccountId] ?: 0L)
                }
                val account = accountById[task.destinationAccountId]
                if (account == null || !account.enabled ||
                    account.connectionState != CloudConnectionState.CONNECTED) {
                    failed += task.destinationAccountId
                    persistCopy(
                        fileId, task.destinationAccountId,
                        VaultDestinationCopy(
                            accountId = task.destinationAccountId,
                            remoteObjectId = previousCopy?.remoteObjectId,
                            status = VaultRemoteCopyStatus.FAILED,
                            lastErrorCode = "DESTINATION_NOT_CONNECTED",
                            accountGeneration = destinationGenerations[task.destinationAccountId] ?: 0L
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
                            remoteObjectId = previousCopy?.remoteObjectId,
                            status = VaultRemoteCopyStatus.FAILED,
                            lastErrorCode = "PROVIDER_NOT_IMPLEMENTED",
                            accountGeneration = account.vaultBackupGeneration
                        ),
                        vaultPassphrase
                    )
                    return@forEach
                }

                persistCopy(
                    fileId, account.id,
                    VaultDestinationCopy(
                        accountId = account.id,
                        remoteObjectId = previousCopy?.remoteObjectId,
                        status = VaultRemoteCopyStatus.UPLOADING,
                        accountGeneration = account.vaultBackupGeneration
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
                        provider.uploadAndVerify(account, currentFile, input, previousCopy?.remoteObjectId)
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
                    val verifiedReceipt = receipt.copy(accountGeneration = account.vaultBackupGeneration)
                    persistCopy(fileId, account.id, verifiedReceipt, vaultPassphrase)

                    // A remote upload is not a successful Vault backup until the exact
                    // destination receipt is committed in the local encrypted catalogue.
                    val persistedCopy = catalog.load(vaultPassphrase.copyOf())
                        .files.firstOrNull { it.fileId == fileId }
                        ?.destinations?.singleOrNull { it.accountId == account.id }
                    check(
                        persistedCopy != null &&
                            persistedCopy.accountId == account.id &&
                            persistedCopy.accountGeneration == account.vaultBackupGeneration &&
                            persistedCopy.status == VaultRemoteCopyStatus.VERIFIED &&
                            persistedCopy.remoteObjectId == verifiedReceipt.remoteObjectId &&
                            persistedCopy.actualRemoteSizeBytes == currentFile.encryptedObjectSizeBytes &&
                            persistedCopy.lastVerifiedAtEpochMillis == verifiedReceipt.lastVerifiedAtEpochMillis
                    ) {
                        "Telegram upload completed, but its verified destination copy was not saved in the local Vault catalogue."
                    }
                    verified += account.id
                } catch (error: Exception) {
                    failed += account.id
                    persistCopy(
                        fileId, account.id,
                        VaultDestinationCopy(
                            accountId = account.id,
                            remoteObjectId = previousCopy?.remoteObjectId,
                            status = VaultRemoteCopyStatus.FAILED,
                            lastErrorCode = error.javaClass.simpleName.take(80),
                            accountGeneration = account.vaultBackupGeneration
                        ),
                        vaultPassphrase
                    )
                }
            }

            return VaultUploadOperationResult(
                selectedDestinationIds = selectedDestinations,
                verifiedDestinationIds = verified,
                failedDestinationIds = failed,
                skippedDestinationIds = skipped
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
        catalog.updateFile(fileId, passphrase.copyOf()) { current ->
            current.copy(
                destinations = current.destinations.filterNot { it.accountId == destinationId } + copy
            )
        }
    }
}
