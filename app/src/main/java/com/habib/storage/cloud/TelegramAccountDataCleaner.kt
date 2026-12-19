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
        val failures = mutableListOf<String>()
        runCatching { TelegramTdLibSessionRegistry.clearAccountSession(app, accountId) }
            .onFailure { failures += "Telegram session: ${it.message ?: it.javaClass.simpleName}" }
        runCatching { clearIdentityScopedData(accountId) }
            .onFailure { failures += "Account data: ${it.message ?: it.javaClass.simpleName}" }
        if (failures.isNotEmpty()) {
            throw IllegalStateException("Some local account data could not be removed: ${failures.joinToString("; ")}")
        }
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

        val jobs = runCatching { queue.removeForAccount(accountId) }
            .onFailure { failures += "Upload queue: ${it.message ?: it.javaClass.simpleName}" }
            .getOrDefault(emptyList())
        jobs.forEach { job ->
            attempt("Upload work cancellation") { TelegramCloudUploadScheduler.cancel(app, job.jobId) }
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
