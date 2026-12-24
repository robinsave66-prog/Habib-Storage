package com.habib.storage.cloud

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.BatteryManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.delay
import com.habib.storage.vault.LocalVaultBackupScheduler
import com.habib.storage.vault.LocalVaultRestoreGate

/** Uploads enrolled Original Vault files using the opt-in Keystore-protected password. */
internal class VaultCloudBackupWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        if (!LocalVaultRestoreGate.tryAcquireBackup(applicationContext)) return Result.retry()
        return try {
            performBackup()
        } finally {
            LocalVaultRestoreGate.releaseBackup()
        }
    }

    private suspend fun performBackup(): Result = withContext(Dispatchers.IO) {
        val settings = BackupSettingsRepository(applicationContext).getSettings()
        if (!settings.automaticBackupEnabled) return@withContext Result.success()
        if (!settings.wifiEnabled && !settings.mobileDataEnabled) return@withContext Result.success()

        // Re-check live conditions as settings can change while an older request is queued.
        if (!VaultBackupNetworkPolicy.isAllowed(applicationContext, settings)) {
            return@withContext Result.retry()
        }
        if (settings.chargingRequired) {
            val battery = applicationContext.getSystemService(BatteryManager::class.java)
            if (battery?.isCharging != true) return@withContext Result.retry()
        }

        val credentials = try {
            VaultCloudBackupCredentialStore(applicationContext).loadOriginalVaultPassword()
        } catch (failure: Exception) {
            return@withContext Result.failure()
        } ?: return@withContext Result.failure()

        try {
            ensureNotificationChannel()
            setForeground(createForegroundInfo())
            val results = runAutomaticCloudUploadAndRefreshLocalBackup(
                upload = {
                    AndroidVaultImportServiceFactory(applicationContext)
                        .uploadAutomaticVaultFiles(credentials)
                },
                enqueueLocalBackup = {
                    // Upload receipts and failure states update the encrypted local catalogue.
                    // Queue a local generation after the cloud attempt so "Up to date" cannot
                    // refer to a snapshot from before those catalogue changes.
                    LocalVaultBackupScheduler.enqueue(applicationContext)
                }
            )
            val failed = results.sumOf { it.failedDestinationIds.size }
            val attempted = results.sumOf { it.selectedDestinationIds.size }
            if (failed > 0) {
                if (runAttemptCount < MAX_RETRIES) Result.retry()
                else Result.failure()
            } else {
                setProgress(androidx.work.workDataOf(KEY_ATTEMPTED to attempted))
                Result.success()
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: SecurityException) {
            Result.failure()
        } catch (failure: Exception) {
            if (runAttemptCount < MAX_RETRIES) Result.retry() else Result.failure()
        } finally {
            credentials.fill('\u0000')
        }
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = applicationContext.getSystemService(NotificationManager::class.java)
        if (manager.getNotificationChannel(NOTIFICATION_CHANNEL_ID) == null) {
            manager.createNotificationChannel(
                NotificationChannel(
                    NOTIFICATION_CHANNEL_ID,
                    "Private Vault automatic backup",
                    NotificationManager.IMPORTANCE_LOW
                ).apply { description = "Progress of encrypted Original Vault cloud backups." }
            )
        }
    }

    private fun createForegroundInfo(): ForegroundInfo {
        val notification = NotificationCompat.Builder(applicationContext, NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle("Habib Storage · Private Vault")
            .setContentText("Backing up encrypted Vault files to Telegram…")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            ForegroundInfo(NOTIFICATION_ID, notification)
        }
    }

    companion object {
        const val UNIQUE_WORK_NAME = "habib_storage_original_vault_automatic_cloud_backup"
        const val KEY_ATTEMPTED = "attempted_upload_destinations"
        private const val NOTIFICATION_CHANNEL_ID = "original_vault_cloud_backup"
        private const val NOTIFICATION_ID = 7319
        private const val MAX_RETRIES = 8
    }
}

/** Coalesces Vault changes into one durable, condition-aware automatic upload job. */
internal object VaultCloudBackupScheduler {
    @Synchronized
    fun enqueue(context: Context) {
        val app = context.applicationContext
        if (LocalVaultRestoreGate.isActive(app)) return
        val settings = BackupSettingsRepository(app).getSettings()
        if (!settings.automaticBackupEnabled) return
        if (!settings.wifiEnabled && !settings.mobileDataEnabled) return
        if (!VaultCloudBackupCredentialStore(app).hasCredential()) return

        val selected = BackupDestinationRepository(app).getSelectedAccountIds()
        val telegramAvailable = SharedPreferencesCloudAccountRepository(app).getAccounts().any {
            it.id in selected && !TelegramAccountDeletionGate.isDeleting(app, it.id) &&
                it.provider == CloudProvider.TELEGRAM && it.enabled &&
                it.connectionState == CloudConnectionState.CONNECTED
        }
        if (!telegramAvailable) return

        val request = OneTimeWorkRequestBuilder<VaultCloudBackupWorker>()
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(
                        when {
                            settings.wifiEnabled && settings.mobileDataEnabled -> NetworkType.CONNECTED
                            settings.wifiEnabled -> NetworkType.UNMETERED
                            settings.mobileDataEnabled -> NetworkType.METERED
                            else -> NetworkType.NOT_REQUIRED
                        }
                    )
                    .setRequiresCharging(settings.chargingRequired)
                    .build()
            )
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .build()
        WorkManager.getInstance(app).enqueueUniqueWork(
            VaultCloudBackupWorker.UNIQUE_WORK_NAME,
            ExistingWorkPolicy.APPEND_OR_REPLACE,
            request
        )
    }

    suspend fun cancelAndAwait(context: Context) {
        val workManager = WorkManager.getInstance(context.applicationContext)
        val name = VaultCloudBackupWorker.UNIQUE_WORK_NAME
        withTimeout(30_000L) {
            withContext(Dispatchers.IO) {
                workManager.cancelUniqueWork(name).result.get()
            }
            while (true) {
                val infos = withContext(Dispatchers.IO) {
                    workManager.getWorkInfosForUniqueWork(name).get()
                }
                if (infos.isEmpty() || infos.all { it.state.isFinished }) return@withTimeout
                delay(100L)
            }
        }
    }

    @Synchronized
    fun reconcile(context: Context) {
        val app = context.applicationContext
        WorkManager.getInstance(app).cancelUniqueWork(VaultCloudBackupWorker.UNIQUE_WORK_NAME)
        enqueue(app)
    }

    @Synchronized
    fun disable(context: Context) {
        val app = context.applicationContext
        VaultCloudBackupCredentialStore(app).clear()
        WorkManager.getInstance(app).cancelUniqueWork(VaultCloudBackupWorker.UNIQUE_WORK_NAME)
    }
}


/** Ensures local recovery is refreshed after every completed cloud upload attempt. */
internal fun <T> runAutomaticCloudUploadAndRefreshLocalBackup(
    upload: () -> T,
    enqueueLocalBackup: () -> Unit
): T = try {
    upload()
} finally {
    enqueueLocalBackup()
}
