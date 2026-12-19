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
    private val channels = TelegramCloudUploadChannelRepository(app)
    private val vaultChannels = TelegramVaultChannelRepository(app)
    private val cloudChannelCache = TelegramCloudChannelCache(app)
    private val recovery = TelegramVaultRecoveryStateStore(app)
    private val metadata = TelegramCloudUploadCatalogMetadataStore(
        File(app.filesDir, "telegram_cloud_upload_staging")
    )

    suspend fun deleteAccount(accountId: String) {
        require(accountId.isNotBlank())
        // Persist the barrier first. Workers, schedulers, and TDLib session access
        // must refuse this identity until the UI confirms the account record is gone.
        TelegramTdLibSessionRegistry.beginAccountDeletion(app, accountId)
        cancelAccountWorkAndAwait(accountId)
        // A failure here intentionally leaves the account record and deletion barrier
        // intact, allowing a later retry without permitting background recreation.
        TelegramTdLibSessionRegistry.clearAccountSession(app, accountId)
        clearIdentityScopedData(accountId)
    }

    private suspend fun cancelAccountWorkAndAwait(accountId: String) {
        queue.getAll().filter { it.accountId == accountId }.forEach { job ->
            TelegramCloudUploadScheduler.cancelAndAwait(app, job.jobId)
        }
        // Vault backup is a shared worker for all selected destinations. Stop the
        // current batch, then reconciliation after destination removal will resume
        // work for every other account that remains selected.
        VaultCloudBackupScheduler.cancelAndAwait(app)
    }

    suspend fun logoutAccount(accountId: String) {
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
    }

    /** Clears identity-scoped records independently so one failure cannot skip later cleanup. */
    fun clearIdentityScopedData(accountId: String) {
        require(accountId.isNotBlank())
        val failures = mutableListOf<String>()
        fun attempt(label: String, action: () -> Unit) {
            runCatching(action).onFailure { failures += "$label: ${it.message ?: it.javaClass.simpleName}" }
        }

        val pendingJobs = runCatching { queue.getAll().filter { it.accountId == accountId } }
            .onFailure { failures += "Upload queue: ${it.message ?: it.javaClass.simpleName}" }
            .getOrDefault(emptyList())
        pendingJobs.forEach { job ->
            attempt("Upload work cancellation") { TelegramCloudUploadScheduler.cancel(app, job.jobId) }
        }
        val jobs = runCatching { queue.removeForAccount(accountId) }
            .onFailure { failures += "Upload queue removal: ${it.message ?: it.javaClass.simpleName}" }
            .getOrDefault(emptyList())
        jobs.forEach { job ->
            attempt("Encrypted upload staging") {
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
            }
            attempt("Encrypted upload metadata") {
                metadata.delete(job.catalogMetadataPath, job.jobId)
            }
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
