package com.habib.storage.cloud

import android.content.Context
import java.io.File
import com.habib.storage.telegram.TelegramTdLibSessionRegistry
import com.habib.storage.telegram.TelegramVaultRecoveryStateStore

/**
 * Removes local data owned by one Telegram account slot. Remote Telegram files are
 * intentionally retained so deleting an app connection cannot destroy cloud backups.
 */
class TelegramAccountDataCleaner(context: Context) {
    private val app = context.applicationContext
    private val accounts = SharedPreferencesCloudAccountRepository(app)
    private val destinations = BackupDestinationRepository(app)
    private val queue = TelegramCloudUploadQueueStore(app)
    private val channels = TelegramCloudLegacyChannelRepository(app)
    private val vaultChannels = TelegramVaultChannelRepository(app)
    private val cloudChannelCache = TelegramCloudChannelCache(app)
    private val recovery = TelegramVaultRecoveryStateStore(app)
    private val metadata = TelegramCloudUploadCatalogMetadataStore(
        File(app.filesDir, "telegram_cloud_upload_staging")
    )

    suspend fun deleteAccount(accountId: String) {
        require(accountId.isNotBlank())
        TelegramCloudGallerySessionHolder.clear()
        // Keep the account-scoped work barrier active until the account record is
        // removed by the caller. A failed shutdown/cleanup remains safely blocked.
        TelegramTdLibSessionRegistry.beginAccountDeletion(app, accountId)
        cancelAccountWorkAndAwait(accountId)
        TelegramTdLibSessionRegistry.clearAccountSession(app, accountId)
        clearIdentityScopedData(accountId)
    }

    /** Pause all account-owned workers before a user changes the Telegram identity. */
    suspend fun beginIdentityChange(accountId: String) {
        require(accountId.isNotBlank())
        TelegramCloudGallerySessionHolder.clear()
        TelegramTdLibSessionRegistry.beginAccountDeletion(app, accountId)
        cancelAccountWorkAndAwait(accountId)
    }

    /** Finish a phone-number change while the account work barrier is still active. */
    suspend fun finishIdentityChange(accountId: String) {
        TelegramCloudGallerySessionHolder.clear()
        require(TelegramAccountDeletionGate.isDeleting(app, accountId)) {
            "Telegram account work must be paused before its identity can be changed."
        }
        clearIdentityScopedData(accountId)
        val account = accounts.getAccounts().firstOrNull { it.id == accountId }
            ?: error("Telegram account was not found.")
        accounts.saveAccount(
            account.copy(
                providerAccountId = null,
                accountHint = null,
                connectionState = CloudConnectionState.DISCONNECTED,
                connectedAtEpochMillis = null
            )
        )
        TelegramAccountDeletionGate.complete(app, accountId)
        VaultCloudBackupScheduler.reconcile(app)
    }

    /** Replace stale slot data before committing a newly authenticated Telegram identity. */
    suspend fun replaceIdentity(accountId: String, authenticatedTelegramUserId: String) {
        require(accountId.isNotBlank())
        TelegramCloudGallerySessionHolder.clear()
        require(authenticatedTelegramUserId.isNotBlank())
        TelegramTdLibSessionRegistry.beginAccountDeletion(app, accountId)
        cancelAccountWorkAndAwait(accountId)
        clearIdentityScopedData(accountId)
        val account = accounts.getAccounts().firstOrNull { it.id == accountId }
            ?: error("Telegram account was not found.")
        accounts.saveAccount(
            account.copy(
                providerAccountId = authenticatedTelegramUserId,
                accountHint = null,
                connectionState = CloudConnectionState.CONNECTED,
                connectedAtEpochMillis = System.currentTimeMillis()
            )
        )
        TelegramAccountDeletionGate.complete(app, accountId)
        VaultCloudBackupScheduler.reconcile(app)
    }

    /** Clear a duplicate slot and sign it out without allowing queued work to recreate its data. */
    suspend fun rejectDuplicateIdentity(accountId: String) {
        require(accountId.isNotBlank())
        TelegramCloudGallerySessionHolder.clear()
        TelegramTdLibSessionRegistry.beginAccountDeletion(app, accountId)
        cancelAccountWorkAndAwait(accountId)
        TelegramTdLibSessionRegistry.clearAccountSession(app, accountId)
        clearIdentityScopedData(accountId)
        val account = accounts.getAccounts().firstOrNull { it.id == accountId }
            ?: error("Telegram account was not found.")
        accounts.saveAccount(
            account.copy(
                providerAccountId = null,
                accountHint = null,
                connectionState = CloudConnectionState.ERROR,
                connectedAtEpochMillis = null
            )
        )
        TelegramAccountDeletionGate.complete(app, accountId)
        VaultCloudBackupScheduler.reconcile(app)
    }

    private suspend fun cancelAccountWorkAndAwait(accountId: String) {
        queue.getAll().filter { it.accountId == accountId }.forEach { job ->
            TelegramCloudUploadScheduler.cancelAndAwait(app, job.jobId)
        }
        // Vault backup is a shared worker for all selected destinations. Stop the
        // current batch, then reconciliation after destination removal will resume
        // work for every other account that remains selected.
        VaultCloudBackupScheduler.cancelAndAwait(app)
        // Cancellation was awaited, but a worker/publisher may still
        // hold a live lease (e.g. catalogue publish outside WorkManager).
        // Never forcibly release it and never delete under it: fail
        // with the true reason so delete/logout/identity can retry
        // after the lease stops or expires. Renewal is not blocked.
        queue.getAll().filter { it.accountId == accountId }
            .firstOrNull { it.hasLiveLease() }?.let { live ->
                throw IllegalStateException(
                    (uploadLeaseBlockedReason(live)
                        ?: "An upload worker is still running for this account.") +
                        " Account cleanup was stopped before anything was removed; try again after it stops or its lease expires."
                )
            }
    }

    suspend fun logoutAccount(accountId: String) {
        TelegramCloudGallerySessionHolder.clear()
        require(accountId.isNotBlank())
        TelegramTdLibSessionRegistry.beginAccountDeletion(app, accountId)
        cancelAccountWorkAndAwait(accountId)
        TelegramTdLibSessionRegistry.clearAccountSession(app, accountId)
        clearIdentityScopedData(accountId)
        val account = accounts.getAccounts().firstOrNull { it.id == accountId }
            ?: error("Telegram account was not found.")
        accounts.saveAccount(
            account.copy(
                connectionState = CloudConnectionState.DISCONNECTED,
                accountHint = null,
                providerAccountId = null,
                connectedAtEpochMillis = null
            )
        )
        TelegramAccountDeletionGate.complete(app, accountId)
        VaultCloudBackupScheduler.reconcile(app)
    }

    /** Clears identity-scoped records independently so one failure cannot skip later cleanup. */
    fun clearIdentityScopedData(accountId: String) {
        require(accountId.isNotBlank())
        val failures = mutableListOf<String>()
        fun attempt(label: String, action: () -> Unit): Boolean {
            var succeeded = true
            runCatching(action).onFailure {
                failures += "$label: ${it.message ?: it.javaClass.simpleName}"
                succeeded = false
            }
            return succeeded
        }

        val pendingJobs = runCatching { queue.getAll().filter { it.accountId == accountId } }
            .onFailure { failures += "Upload queue: ${it.message ?: it.javaClass.simpleName}" }
            .getOrDefault(emptyList())
        pendingJobs.forEach { job ->
            attempt("Upload work cancellation") { TelegramCloudUploadScheduler.cancel(app, job.jobId) }
        }
        // A live lease blocks staging/metadata/queue removal entirely:
        // deleting files under a running worker/publisher would corrupt
        // its work, and the lease must never be forcibly released.
        val liveLeaseJob = pendingJobs.firstOrNull { it.hasLiveLease() }
        if (liveLeaseJob != null) {
            failures += "Upload queue: " +
                (uploadLeaseBlockedReason(liveLeaseJob)
                    ?: "An upload worker is still running for this account.")
        }
        // Keep queue records until their local staging files and metadata have
        // been removed. If any file operation fails, a later retry can still find
        // the remaining work instead of leaving untracked encrypted staging files.
        var queueCleanupSucceeded = failures.isEmpty()
        (if (liveLeaseJob == null) pendingJobs else emptyList()).forEach { job ->
            if (!attempt("Encrypted upload staging") {
                val stagingRoot = File(app.filesDir, "telegram_cloud_upload_staging").canonicalFile
                val staged = File(job.stagingPath).canonicalFile
                val parent = staged.parentFile
                val validLegacy = parent == stagingRoot
                val validJob = parent?.parentFile == stagingRoot &&
                    parent.name == "job-${job.jobId}"
                if ((validLegacy || validJob) &&
                    staged.name.matches(Regex("^[a-f0-9-]{16,80}\\.hsv$"))) {
                    check(!staged.exists() || staged.delete()) {
                        "Could not remove a pending encrypted Telegram upload."
                    }
                    if (validJob) check(parent?.delete() != false) {
                        "Could not remove isolated upload staging."
                    }
                }
            }) {
                queueCleanupSucceeded = false
            }
            if (!attempt("Encrypted upload metadata") {
                metadata.delete(job.catalogMetadataPath, job.jobId)
            }) {
                queueCleanupSucceeded = false
            }
        }
        if (queueCleanupSucceeded) {
            attempt("Upload queue removal") { queue.removeForAccount(accountId) }
        }
        attempt("Cloud channel reference") {
            check(channels.removeChannelId(accountId)) { "Could not remove the saved Telegram Cloud channel reference." }
        }
        attempt("Vault channel reference") { vaultChannels.clearChannelId(accountId) }
        attempt("Cloud channel cache") {
            check(cloudChannelCache.remove(accountId)) { "Could not remove the encrypted Telegram Cloud channel cache." }
        }
        attempt("Vault recovery state") {
            check(recovery.delete(accountId)) { "Could not remove the saved Telegram Vault recovery state." }
        }
        attempt("Account backup generation") {
            accounts.getAccounts().firstOrNull { it.id == accountId }?.let { account ->
                accounts.saveAccount(account.copy(
                    vaultBackupGeneration = Math.addExact(account.vaultBackupGeneration, 1L)
                ))
            }
        }
        attempt("Backup destination reference") { destinations.removeAccountId(accountId) }
        attempt("Backup work reconciliation") { VaultCloudBackupScheduler.reconcile(app) }
        if (failures.isNotEmpty()) {
            throw IllegalStateException("Local cleanup had failures: ${failures.joinToString("; ")}")
        }
    }
}
