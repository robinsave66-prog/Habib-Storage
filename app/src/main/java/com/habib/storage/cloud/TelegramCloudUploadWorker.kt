package com.habib.storage.cloud

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.provider.Settings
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
import androidx.work.workDataOf
import com.habib.storage.R
import com.habib.storage.AppUserPreferences
import com.habib.storage.telegram.TelegramApiCredentials
import com.habib.storage.telegram.TelegramSessionLocation
import com.habib.storage.telegram.TelegramTdLibSessionRegistry
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.delay

/** Resumes one already-encrypted Telegram Cloud upload without needing the user's password. */
internal class TelegramCloudUploadWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val jobId = inputData.getString(KEY_JOB_ID)?.takeIf { it.isNotBlank() }
            ?: return@withContext Result.failure(workDataOf(KEY_ERROR to "Upload job identifier is missing."))
        val store = TelegramCloudUploadQueueStore(applicationContext)
        val queued = try {
            store.get(jobId)
        } catch (failure: Exception) {
            return@withContext Result.failure(workDataOf(KEY_ERROR to (failure.message ?: "Upload queue is unreadable.")))
        } ?: return@withContext Result.success()

        if (TelegramAccountDeletionGate.isDeleting(applicationContext, queued.accountId)) {
            return@withContext Result.success()
        }
        if (queued.state == TelegramCloudUploadJobState.CATALOG_PENDING) {
            // The remote file is complete. Only an unlocked foreground session can publish
            // its encrypted catalogue entry using the Cloud password.
            return@withContext Result.success()
        }
        if (queued.state == TelegramCloudUploadJobState.VERIFIED) {
            store.remove(jobId)
            return@withContext Result.success()
        }
        if (queued.state in setOf(TelegramCloudUploadJobState.CANCELLED, TelegramCloudUploadJobState.PAUSED, TelegramCloudUploadJobState.FAILED)) {
            return@withContext Result.success()
        }

        val owner = "worker-" + id.toString()
        val job = store.claim(jobId, owner)
            ?: return@withContext Result.success()

        try {
            if (TelegramAccountDeletionGate.isDeleting(applicationContext, job.accountId)) {
                store.release(jobId, owner)
                return@withContext Result.success()
            }
            val account = SharedPreferencesCloudAccountRepository(applicationContext)
                .getAccounts().firstOrNull { it.id == job.accountId }
            if (account == null || account.provider != CloudProvider.TELEGRAM ||
                !account.enabled || account.connectionState != CloudConnectionState.CONNECTED) {
                finishOwnedJob(
                    store, jobId, owner, TelegramCloudUploadJobState.FAILED,
                    "The selected Telegram account is disconnected or needs sign-in. Reconnect it before retrying."
                )
                return@withContext Result.failure(
                    workDataOf(KEY_ERROR to "The selected Telegram account is disconnected or needs sign-in.")
                )
            }

            val stagingDirectory = File(applicationContext.filesDir, "telegram_cloud_upload_staging").canonicalFile
            val stagedFile = File(job.stagingPath).canonicalFile
            val stagedParent = stagedFile.parentFile
            val validLegacyPath = stagedParent == stagingDirectory
            val validJobPath = stagedParent?.parentFile == stagingDirectory &&
                stagedParent.name == "job-${job.jobId}"
            require((validLegacyPath || validJobPath) &&
                stagedFile.name == job.opaqueFileName &&
                stagedFile.name.matches(Regex("^[a-f0-9-]{16,80}\\.hsv$")) &&
                !java.nio.file.Files.isSymbolicLink(stagedFile.toPath()) &&
                stagedFile.isFile && stagedFile.length() == job.expectedSizeBytes) {
                "The encrypted staging file is missing or failed its integrity checks."
            }

            ensureNotificationChannel()
            setForeground(createForegroundInfo(account.displayName, 0))
            val client = TelegramTdLibSessionRegistry.getOrCreate(
                applicationContext,
                account.id
            )
            client.start(
                TelegramApiCredentials.fromBuildConfig(),
                TelegramSessionLocation.forAccount(account.id)
            )
            client.awaitReady()

            val remote = client.uploadEncryptedDocument(
                channelId = job.channelId,
                encryptedFile = stagedFile,
                opaqueFileName = job.opaqueFileName,
                existingMessageId = job.messageId,
                onMessageQueued = { messageId ->
                    val current = store.get(jobId)
                        ?: error("Upload job disappeared while Telegram was processing it.")
                    check(current.leaseOwner == owner) {
                        "The upload recovery lease was lost; encrypted staging was retained."
                    }
                    store.save(current.copy(
                        messageId = messageId,
                        state = TelegramCloudUploadJobState.UPLOADING,
                        updatedAtEpochMillis = System.currentTimeMillis()
                    ))
                },
                onProgress = { uploaded, total ->
                    val current = store.renewLease(jobId, owner)
                        ?: error("The upload recovery lease was lost; encrypted staging was retained.")
                    val updated = current.copy(
                        uploadedBytes = uploaded.coerceIn(0L, current.expectedSizeBytes),
                        state = TelegramCloudUploadJobState.UPLOADING,
                        updatedAtEpochMillis = System.currentTimeMillis()
                    )
                    store.save(updated)
                    val percent = (uploaded * 100L / total.coerceAtLeast(1L)).coerceIn(0L, 100L).toInt()
                    updateNotification(account.displayName, percent)
                }
            )

            check(remote.chatId == job.channelId &&
                remote.sizeBytes == job.expectedSizeBytes &&
                remote.messageId > 0L &&
                remote.remoteFileId.isNotBlank() &&
                remote.opaqueFileName == job.opaqueFileName) {
                "Telegram's remote encrypted upload did not pass verification."
            }
            val current = store.get(jobId)
                ?: error("Upload job disappeared before completion could be saved.")
            check(current.leaseOwner == owner) { "The upload recovery lease was lost before verification." }
            val uploadedAt = System.currentTimeMillis()
            if (current.catalogMetadataPath != null) {
                store.save(current.copy(
                    uploadedBytes = current.expectedSizeBytes,
                    state = TelegramCloudUploadJobState.CATALOG_PENDING,
                    remoteFileId = remote.remoteFileId,
                    remoteSizeBytes = remote.sizeBytes,
                    uploadedAtEpochMillis = uploadedAt,
                    lastError = null,
                    updatedAtEpochMillis = uploadedAt
                ))
                // Keep encrypted staging and password-encrypted metadata until foreground
                // catalogue publication has been verified.
                store.release(jobId, owner)
            } else {
                // Upgrade compatibility for queue records created by older app versions.
                store.save(current.copy(
                    uploadedBytes = current.expectedSizeBytes,
                    state = TelegramCloudUploadJobState.VERIFIED,
                    lastError = null,
                    updatedAtEpochMillis = uploadedAt
                ))
                check(stagedFile.delete() || !stagedFile.exists()) {
                    "The verified encrypted staging file could not be removed; it will be checked again."
                }
                if (validJobPath) check(stagedParent?.delete() != false) {
                    "The isolated encrypted staging directory could not be removed."
                }
                store.release(jobId, owner)
                store.remove(jobId)
            }
            updateNotification(account.displayName, 100, completed = true)
            Result.success()
        } catch (timeout: TimeoutCancellationException) {
            val failed = store.recordFailure(
                jobId, owner,
                "Telegram session was not ready yet; encrypted staging was retained."
            )
            if (failed == null || failed.state == TelegramCloudUploadJobState.PAUSED) {
                Result.success()
            } else if (failed.state == TelegramCloudUploadJobState.FAILED) {
                TelegramCloudUploadNotifications.showResult(
                    applicationContext, "Telegram upload stopped",
                    failed.lastError ?: "Upload stopped after repeated failures."
                )
                Result.failure(workDataOf(KEY_ERROR to (failed.lastError ?: "Upload retry limit reached.")))
            } else {
                Result.retry()
            }
        } catch (cancelled: CancellationException) {
            finishOwnedJob(
                store, jobId, owner, TelegramCloudUploadJobState.QUEUED,
                "Upload worker was interrupted; encrypted staging was retained."
            )
            throw cancelled
        } catch (failure: Exception) {
            val reason = failure.message ?: "Telegram Cloud upload recovery failed."
            val permanent = failure is IllegalArgumentException ||
                failure is SecurityException ||
                reason.contains("sign-in is required", ignoreCase = true) ||
                reason.contains("session is not connected", ignoreCase = true) ||
                reason.contains("staging file is missing", ignoreCase = true)
            if (permanent) {
                finishOwnedJob(store, jobId, owner, TelegramCloudUploadJobState.FAILED, reason)
                TelegramCloudUploadNotifications.showResult(applicationContext, "Telegram upload failed", reason.take(240))
                Result.failure(workDataOf(KEY_ERROR to reason.take(240)))
            } else {
                val failed = store.recordFailure(jobId, owner, reason)
                when {
                    failed == null || failed.state == TelegramCloudUploadJobState.PAUSED -> Result.success()
                    failed.state == TelegramCloudUploadJobState.FAILED -> {
                        TelegramCloudUploadNotifications.showResult(
                            applicationContext, "Telegram upload stopped",
                            failed.lastError ?: "Upload stopped after repeated failures."
                        )
                        Result.failure(workDataOf(KEY_ERROR to (failed.lastError ?: "Upload retry limit reached.")))
                    }
                    else -> Result.retry()
                }
            }
        }
    }

    private fun finishOwnedJob(
        store: TelegramCloudUploadQueueStore,
        jobId: String,
        owner: String,
        state: TelegramCloudUploadJobState,
        reason: String
    ) {
        runCatching {
            val current = store.get(jobId) ?: return
            if (current.leaseOwner != owner) return
            store.save(current.copy(
                state = state,
                lastError = reason.take(240),
                updatedAtEpochMillis = System.currentTimeMillis()
            ))
            store.release(jobId, owner)
        }
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = applicationContext.getSystemService(NotificationManager::class.java)
        if (manager.getNotificationChannel(NOTIFICATION_CHANNEL_ID) == null) {
            manager.createNotificationChannel(
                NotificationChannel(
                    NOTIFICATION_CHANNEL_ID,
                    "Telegram Cloud upload alerts",
                    NotificationManager.IMPORTANCE_DEFAULT
                ).apply {
                    description = "Sound and alerts for encrypted Telegram Cloud uploads."
                    setSound(
                        Settings.System.DEFAULT_NOTIFICATION_URI,
                        AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION).build()
                    )
                    enableVibration(true)
                }
            )
        }
    }

    private fun createForegroundInfo(accountName: String, percent: Int): ForegroundInfo {
        val notification = buildNotification(accountName, percent, completed = false)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(
                notificationId(),
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            ForegroundInfo(notificationId(), notification)
        }
    }

    private fun updateNotification(accountName: String, percent: Int, completed: Boolean = false) {
        runCatching {
            applicationContext.getSystemService(NotificationManager::class.java)
                .notify(notificationId(), buildNotification(accountName, percent, completed))
        }
    }

    private fun buildNotification(
        accountName: String,
        percent: Int,
        completed: Boolean
    ) = NotificationCompat.Builder(applicationContext, NOTIFICATION_CHANNEL_ID)
        .setSmallIcon(android.R.drawable.stat_sys_upload)
        .setSilent(!AppUserPreferences(applicationContext).areUploadNotificationAlertsEnabled())
        .setContentTitle(if (completed) "Telegram upload complete" else "Habib Storage · Telegram Cloud")
        .setContentText(
            if (completed) "Encrypted file uploaded. Catalogue sync will finish when Habib Storage is unlocked."
            else "Uploading to $accountName · $percent%"
        )
        .setProgress(100, percent.coerceIn(0, 100), false)
        .setOngoing(!completed)
        .setOnlyAlertOnce(true)
        .setAutoCancel(completed)
        .setPriority(NotificationCompat.PRIORITY_DEFAULT)
        .also { builder ->
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) builder.setSound(Settings.System.DEFAULT_NOTIFICATION_URI)
        }
        .build()

    private fun notificationId(): Int = id.hashCode().and(Int.MAX_VALUE).coerceAtLeast(1)

    companion object {
        const val KEY_JOB_ID = "telegram_cloud_upload_job_id"
        const val KEY_ERROR = "error"
        private const val NOTIFICATION_CHANNEL_ID = "telegram_cloud_upload_alerts_v2"
    }
}

/** One unique, network-constrained recovery request per durable encrypted upload job. */
internal object TelegramCloudUploadScheduler {
    fun enqueue(context: Context, jobId: String) {
        require(jobId.isNotBlank())
        val app = context.applicationContext
        val queued = runCatching { TelegramCloudUploadQueueStore(app).get(jobId) }.getOrNull()
        if (queued == null || queued.state !in setOf(TelegramCloudUploadJobState.QUEUED, TelegramCloudUploadJobState.UPLOADING) ||
            queued.retryCount >= TelegramCloudUploadQueueStore.MAX_RETRIES ||
            TelegramAccountDeletionGate.isDeleting(app, queued.accountId)) return
        val request = OneTimeWorkRequestBuilder<TelegramCloudUploadWorker>()
            .setInputData(workDataOf(TelegramCloudUploadWorker.KEY_JOB_ID to jobId))
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build()
            )
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30L, TimeUnit.SECONDS)
            .build()
        WorkManager.getInstance(app).enqueueUniqueWork(
            UNIQUE_PREFIX + jobId,
            ExistingWorkPolicy.KEEP,
            request
        )
    }

    fun cancel(context: Context, jobId: String) {
        require(jobId.isNotBlank())
        WorkManager.getInstance(context.applicationContext).cancelUniqueWork(UNIQUE_PREFIX + jobId)
    }

    suspend fun cancelAndAwait(context: Context, jobId: String) {
        require(jobId.isNotBlank())
        val workManager = WorkManager.getInstance(context.applicationContext)
        val name = UNIQUE_PREFIX + jobId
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

    fun reconcile(context: Context) {
        val app = context.applicationContext
        runCatching {
            TelegramCloudUploadQueueStore(app).getAll()
                .filter {
                    it.state in setOf(TelegramCloudUploadJobState.QUEUED, TelegramCloudUploadJobState.UPLOADING) &&
                        it.retryCount < TelegramCloudUploadQueueStore.MAX_RETRIES
                }
                .forEach { job -> runCatching { enqueue(app, job.jobId) } }
        }
    }

    private const val UNIQUE_PREFIX = "habib_storage_telegram_cloud_upload_"
}
