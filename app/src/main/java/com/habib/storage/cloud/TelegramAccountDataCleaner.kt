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
        TelegramTdLibSessionRegistry.clearAccountSession(app, accountId)
        clearIdentityScopedData(accountId)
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

    /** Clears old-user data while preserving the newly authenticated TDLib session. */
    fun clearIdentityScopedData(accountId: String) {
        require(accountId.isNotBlank())
        val jobs = queue.removeForAccount(accountId)
        jobs.forEach { job ->
            TelegramCloudUploadScheduler.cancel(app, job.jobId)
            val stagingRoot = File(app.filesDir, "telegram_cloud_upload_staging").canonicalFile
            val staged = File(job.stagingPath).canonicalFile
            if (staged.parentFile == stagingRoot &&
                staged.name.matches(Regex("^[a-f0-9-]{16,80}\\.hsv$"))) {
                check(!staged.exists() || staged.delete()) {
                    "Could not remove a pending encrypted Telegram upload."
                }
            }
            metadata.delete(job.catalogMetadataPath, job.jobId)
        }
        check(channels.removeChannelId(accountId)) {
            "Could not remove the saved Telegram Cloud channel reference."
        }
        vaultChannels.clearChannelId(accountId)
        check(cloudChannelCache.remove(accountId)) {
            "Could not remove the encrypted Telegram Cloud channel cache."
        }
        check(recovery.delete(accountId)) {
            "Could not remove the saved Telegram Vault recovery state."
        }
        accounts.getAccounts().firstOrNull { it.id == accountId }?.let { account ->
            accounts.saveAccount(account.copy(
                vaultBackupGeneration = Math.addExact(account.vaultBackupGeneration, 1L)
            ))
        }
        destinations.removeAccountId(accountId)
        // Rebuild shared backup work without clearing the user's Vault backup credential.
        VaultCloudBackupScheduler.reconcile(app)
    }
}
