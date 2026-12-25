package com.habib.storage.cloud

import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive

/** Resumes one already-encrypted Telegram Cloud upload without needing the user's password. */
internal class TelegramCloudUploadWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val jobId = inputData.getString(KEY_JOB_ID)?.takeIf { it.isNotBlank() }
            ?: return@withContext Result.failure(workDataOf(KEY_ERROR to "Upload job identifier is missing."))
        val store = TelegramCloudUploadQueueStore(applicationContext)
        // Expiry-aware from the start: recover expired leases (this
        // job included) and re-enqueue other recovered QUEUED jobs.
        runCatching {
            store.recoverExpiredLeases()
                .filter {
                    it.jobId != jobId &&
                        it.state == TelegramCloudUploadJobState.QUEUED
                }
                .forEach { recovered ->
                    runCatching {
                        TelegramCloudUploadScheduler.enqueue(
                            applicationContext, recovered.jobId,
                            replaceExisting = true
                        )
                    }.onFailure { failure ->
                        if (failure is CancellationException) throw failure
                        store.recordEnqueueFailure(
                            recovered.jobId,
                            failure.message ?: "WorkManager enqueue failed."
                        )
                    }
                }
        }
        var queued = try {
            store.get(jobId)
        } catch (failure: Exception) {
            return@withContext Result.failure(workDataOf(KEY_ERROR to (failure.message ?: "Upload queue is unreadable.")))
        } ?: return@withContext Result.success()

        if (queued.requiresRekeyBeforeUpload) {
            if (queued.state !in setOf(TelegramCloudUploadJobState.QUEUED, TelegramCloudUploadJobState.UPLOADING)) {
                return@withContext Result.success()
            }
            if (queued.hasLiveLease()) return@withContext Result.retry()
            if (TelegramAccountDeletionGate.isDeleting(applicationContext, queued.accountId)) {
                return@withContext Result.success()
            }
            val account = SharedPreferencesCloudAccountRepository(applicationContext)
                .getAccounts().firstOrNull { it.id == queued.accountId }
            if (account == null || account.provider != CloudProvider.TELEGRAM ||
                !account.enabled || account.connectionState != CloudConnectionState.CONNECTED
            ) {
                val reason = "Reconnect the selected Telegram account before safely retrying this old upload."
                store.failAutomaticRekey(jobId, reason)
                TelegramCloudUploadNotifications.showNeedsAttention(applicationContext, reason)
                return@withContext Result.failure(
                    workDataOf(KEY_ERROR to "The selected Telegram account is disconnected; old upload was not duplicated.")
                )
            }
            try {
                // Verify the durable local encrypted copy and its SHA-256 before touching
                // Telegram. If local data is missing/corrupt, preserve every old channel item.
                check(store.verifyStagingCopyForAutomaticRetry(jobId)) {
                    "The encrypted upload copy could not be verified; Telegram channel files were left untouched."
                }
                val cleanupClient = TelegramTdLibSessionRegistry.getOrCreate(applicationContext, account.id)
                cleanupClient.start(
                    TelegramApiCredentials.fromBuildConfig(),
                    TelegramSessionLocation.forAccount(account.id)
                )
                cleanupClient.awaitReady()
                // This scans the full private channel history and deletes only messages
                // matching the old opaque name + encrypted size. No other channel files
                // or catalogue snapshots are touched.
                cleanupClient.deletePendingEncryptedUpload(
                    channelId = queued.channelId,
                    messageId = queued.messageId,
                    expectedOpaqueFileName = queued.opaqueFileName,
                    expectedEncryptedSizeBytes = queued.expectedSizeBytes,
                    expectedRemoteFileId = null
                )
                queued = store.rekeyForAutomaticRetry(jobId)
                    ?: return@withContext Result.success()
            } catch (timeout: TimeoutCancellationException) {
                // Keep the old queue identity pending until Telegram can be reached
                // and every stale channel message can be removed safely.
                showQueuedNotification(store)
                return@withContext Result.retry()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                val reason = failure.message ?: "Could not safely clean the previous Telegram upload."
                val identityFailure = failure is SecurityException ||
                    failure is IllegalArgumentException ||
                    reason.contains("identity or size", ignoreCase = true) ||
                    reason.contains("not a private channel", ignoreCase = true) ||
                    reason.contains("encrypted upload copy is missing", ignoreCase = true) ||
                    reason.contains("catalogue metadata", ignoreCase = true) ||
                    reason.contains("SHA-256", ignoreCase = true) ||
                    reason.contains("staging directory is missing", ignoreCase = true)
                if (identityFailure) {
                    store.failAutomaticRekey(jobId, reason)
                    TelegramCloudUploadNotifications.showResult(
                        applicationContext, "Telegram retry stopped", reason.take(240)
                    )
                    return@withContext Result.failure(workDataOf(KEY_ERROR to reason.take(240)))
                }
                // A network/session failure never falls back to the old name. WorkManager
                // retries this same preflight until cleanup is verified.
                showQueuedNotification(store)
                return@withContext Result.retry()
            }
        }

        if (TelegramAccountDeletionGate.isDeleting(applicationContext, queued.accountId)) {
            return@withContext Result.success()
        }
        if (queued.state == TelegramCloudUploadJobState.CATALOG_PENDING) {
            // The remote file is complete. Only an unlocked foreground session can publish
            // its encrypted catalogue entry using the Cloud password.
            return@withContext Result.success()
        }
        if (queued.state == TelegramCloudUploadJobState.VERIFIED &&
            queued.hasLiveLease()
        ) {
            // Live owner may still be finalizing: never remove (which
            // would throw on the live lease) or fail it underneath.
            return@withContext Result.retry()
        }
        if (queued.state == TelegramCloudUploadJobState.VERIFIED) {
            val legacyFailure = store.failVerifiedJobsMissingCatalogMetadata()
                .firstOrNull { it.jobId == jobId }
            if (legacyFailure != null) {
                TelegramCloudUploadNotifications.showResult(
                    applicationContext,
                    "Telegram upload needs attention",
                    legacyFailure.lastError.orEmpty().take(240)
                )
                return@withContext Result.success()
            }
            store.remove(jobId)
            return@withContext Result.success()
        }
        if (queued.state in setOf(TelegramCloudUploadJobState.CANCELLED, TelegramCloudUploadJobState.PAUSED, TelegramCloudUploadJobState.FAILED)) {
            return@withContext Result.success()
        }

        val owner = "worker-" + id.toString()
        val job = store.claim(
            jobId, owner, leaseDurationMillis = LEASE_MILLIS
        ) ?: return@withContext Result.success()
        val workerTarget = telegramCloudUploadWorkerTarget(job)
        // Heartbeat: a long upload (or a silent Telegram wait with no
        // progress callbacks) must never lose its lease to recovery.
        val heartbeat = kotlinx.coroutines.CoroutineScope(
            currentCoroutineContext()
        ).launch {
            while (true) {
                delay(HEARTBEAT_MILLIS)
                check(store.renewLease(
                    jobId, owner, leaseDurationMillis = LEASE_MILLIS
                ) != null) {
                    "The upload recovery lease was lost; encrypted staging was retained."
                }
            }
        }

        try {
            val inputVerificationFailure = store.verifyClaimedUploadInputs(jobId, owner)
            // Hashing runs inside the store process lock and can starve
            // the heartbeat; renew explicitly right after it.
            check(store.renewLease(
                jobId, owner, leaseDurationMillis = LEASE_MILLIS
            ) != null) {
                "The upload recovery lease was lost; encrypted staging was retained."
            }
            if (inputVerificationFailure != null) {
                TelegramCloudUploadNotifications.showResult(
                    applicationContext, "Telegram upload stopped", inputVerificationFailure.take(240)
                )
                return@withContext Result.failure(
                    workDataOf(KEY_ERROR to inputVerificationFailure.take(240))
                )
            }
            if (TelegramAccountDeletionGate.isDeleting(applicationContext, workerTarget.accountId)) {
                store.release(jobId, owner)
                return@withContext Result.success()
            }
            val account = SharedPreferencesCloudAccountRepository(applicationContext)
                .getAccounts().firstOrNull { it.id == workerTarget.accountId }
            if (account == null || account.provider != CloudProvider.TELEGRAM ||
                !account.enabled || account.connectionState != CloudConnectionState.CONNECTED) {
                val reason = "The selected Telegram account is disconnected or needs sign-in. Reconnect it before retrying."
                finishOwnedJob(store, jobId, owner, TelegramCloudUploadJobState.FAILED, reason)
                TelegramCloudUploadNotifications.showNeedsAttention(applicationContext, reason)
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
            setForeground(createForegroundInfo(account.displayName, 0, 0L, job.expectedSizeBytes, store.getAll().count { it.state in setOf(TelegramCloudUploadJobState.QUEUED, TelegramCloudUploadJobState.UPLOADING) }))
            val client = TelegramTdLibSessionRegistry.getOrCreate(
                applicationContext,
                account.id
            )
            client.start(
                TelegramApiCredentials.fromBuildConfig(),
                TelegramSessionLocation.forAccount(workerTarget.accountId)
            )
            client.awaitReady()

            val remote = client.uploadEncryptedDocument(
                channelId = workerTarget.channelId,
                encryptedFile = stagedFile,
                opaqueFileName = job.opaqueFileName,
                existingMessageId = job.messageId,
                onMessageQueued = { messageId ->
                    val current = store.get(jobId)
                        ?: error("Upload job disappeared while Telegram was processing it.")
                    check(current.leaseOwner == owner && current.hasLiveLease()) {
                        "The upload recovery lease was lost; encrypted staging was retained."
                    }
                    store.save(current.copy(
                        messageId = messageId,
                        state = TelegramCloudUploadJobState.UPLOADING,
                        updatedAtEpochMillis = System.currentTimeMillis()
                    ))
                },
                onProgress = { uploaded, total ->
                    val current = store.renewLease(
                        jobId, owner, leaseDurationMillis = LEASE_MILLIS
                    )
                        ?: error("The upload recovery lease was lost; encrypted staging was retained.")
                    val updated = current.copy(
                        uploadedBytes = uploaded.coerceIn(0L, current.expectedSizeBytes),
                        state = TelegramCloudUploadJobState.UPLOADING,
                        updatedAtEpochMillis = System.currentTimeMillis()
                    )
                    store.save(updated)
                    val percent = (uploaded * 100L / total.coerceAtLeast(1L)).coerceIn(0L, 100L).toInt()
                    updateNotification(account.displayName, percent, uploaded, total, store.getAll().count { it.state in setOf(TelegramCloudUploadJobState.QUEUED, TelegramCloudUploadJobState.UPLOADING) })
                }
            )

            check(remote.chatId == workerTarget.channelId &&
                remote.sizeBytes == job.expectedSizeBytes &&
                remote.messageId > 0L &&
                remote.remoteFileId.isNotBlank() &&
                remote.opaqueFileName == job.opaqueFileName) {
                "Telegram's remote encrypted upload did not pass verification."
            }
            val current = store.get(jobId)
                ?: error("Upload job disappeared before completion could be saved.")
            check(current.leaseOwner == owner && current.hasLiveLease()) {
                "The upload recovery lease was lost before verification."
            }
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
                // Defensive fallback: never mark a remote upload VERIFIED if its encrypted
                // catalogue metadata is absent. Keep the local encrypted copy and explain
                // that the user must select the original file to create a new indexed upload.
                val reason = "Telegram received the encrypted file, but its catalogue metadata is missing. It was not added to Gallery; the local encrypted copy was retained. Select the original file and upload it again."
                finishOwnedJob(store, jobId, owner, TelegramCloudUploadJobState.FAILED, reason)
                TelegramCloudUploadNotifications.showResult(
                    applicationContext, "Upload needs attention", reason.take(240)
                )
                return@withContext Result.failure(workDataOf(KEY_ERROR to reason.take(240)))
            }
            TelegramCloudUploadNotifications.showComplete(applicationContext, store.getAll().count { it.state in setOf(TelegramCloudUploadJobState.QUEUED, TelegramCloudUploadJobState.UPLOADING) })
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
                showQueuedNotification(store)
                Result.retry()
            }
        } catch (cancelled: CancellationException) {
            finishOwnedJob(
                store, jobId, owner, TelegramCloudUploadJobState.QUEUED,
                "Upload worker was interrupted; encrypted staging was retained."
            )
            showQueuedNotification(store)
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
                    else -> {
                        showQueuedNotification(store)
                        Result.retry()
                    }
                }
            }
        } finally {
            heartbeat.cancel()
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
            if (current.leaseOwner != owner || !current.hasLiveLease()) return
            store.save(current.copy(
                state = state,
                requiresRekeyBeforeUpload = current.requiresRekeyBeforeUpload ||
                    state == TelegramCloudUploadJobState.QUEUED,
                lastError = reason.take(240),
                updatedAtEpochMillis = System.currentTimeMillis()
            ))
            store.release(jobId, owner)
        }
    }

    private fun ensureNotificationChannel() {
        TelegramCloudUploadNotifications.ensureChannel(applicationContext)
    }

    private fun showQueuedNotification(store: TelegramCloudUploadQueueStore) {
        val remaining = store.getAll().count {
            it.state in setOf(TelegramCloudUploadJobState.QUEUED, TelegramCloudUploadJobState.UPLOADING)
        }
        TelegramCloudUploadNotifications.showQueued(applicationContext, remainingFiles = remaining)
    }

    private fun createForegroundInfo(accountName: String, percent: Int, uploadedBytes: Long, totalBytes: Long, remainingFiles: Int): ForegroundInfo {
        val sizeText = "${formatUploadBytes(uploadedBytes)} / ${formatUploadBytes(totalBytes)}"
        val details = sizeText + if (remainingFiles > 1) " · $remainingFiles files remaining" else ""
        val notification = TelegramCloudUploadNotifications.buildProgressNotification(
            applicationContext, "Habib Storage · Telegram Cloud", "Uploading to $accountName · $percent%",
            percent, ongoing = true, subText = details
        )
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(TelegramCloudUploadNotifications.NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else ForegroundInfo(TelegramCloudUploadNotifications.NOTIFICATION_ID, notification)
    }

    private fun updateNotification(accountName: String, percent: Int, uploadedBytes: Long, totalBytes: Long, remainingFiles: Int) {
        TelegramCloudUploadNotifications.showProgress(
            applicationContext, "Uploading to $accountName · $percent%", percent, uploadedBytes, totalBytes, remainingFiles
        )
    }

    private fun formatUploadBytes(bytes: Long): String {
        val mb = bytes.toDouble() / (1024.0 * 1024.0)
        return if (mb >= 1.0) String.format(java.util.Locale.US, "%.1f MB", mb) else "${(bytes / 1024L).coerceAtLeast(1L)} KB"
    }

    companion object {
        const val LEASE_MILLIS = 15L * 60L * 1000L
        const val HEARTBEAT_MILLIS = 60_000L
        const val KEY_JOB_ID = "telegram_cloud_upload_job_id"
        const val KEY_ERROR = "error"
    }
}

/** One unique, network-constrained recovery request per durable encrypted upload job. */
internal object TelegramCloudUploadScheduler {
    fun enqueue(context: Context, jobId: String, replaceExisting: Boolean = false) {
        require(jobId.isNotBlank())
        val app = context.applicationContext
        val store = TelegramCloudUploadQueueStore(app)
        val queued = runCatching { store.get(jobId) }.getOrNull()
            ?: return
        val blockedReason = when {
            queued.state !in setOf(
                TelegramCloudUploadJobState.QUEUED,
                TelegramCloudUploadJobState.UPLOADING
            ) -> "upload is ${queued.state.name.lowercase()}, not queued"
            queued.retryCount >= TelegramCloudUploadQueueStore.MAX_RETRIES ->
                "automatic retry limit (${TelegramCloudUploadQueueStore.MAX_RETRIES}) reached"
            TelegramAccountDeletionGate.isDeleting(app, queued.accountId) ->
                "Telegram account deletion is in progress"
            else -> null
        }
        if (blockedReason != null) {
            // Never silent: the reason lands in lastError (de-duplicated).
            runCatching { store.recordEnqueueFailure(jobId, blockedReason) }
            return
        }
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
            if (replaceExisting) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP,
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
        try {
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
        } catch (timeout: TimeoutCancellationException) {
            if (!kotlinx.coroutines.currentCoroutineContext().isActive) throw timeout
            throw UploadWorkerStopTimeoutException(
                "The upload worker did not stop within 30 seconds, so this action was not continued. The saved upload and its encrypted copy were kept; wait for the worker to stop or its lease to expire, then try again."
            )
        }
    }

    fun reconcile(context: Context) {
        val app = context.applicationContext
        runCatching {
            val store = TelegramCloudUploadQueueStore(app)
            val recovered = store.recoverExpiredLeases()
            val recoveredIds = recovered.mapTo(mutableSetOf()) { it.jobId }
            recovered.forEach { job ->
                runCatching { enqueue(app, job.jobId, replaceExisting = true) }
                    .onFailure { failure ->
                        if (job.state == TelegramCloudUploadJobState.QUEUED) {
                            store.recordEnqueueFailure(
                                job.jobId,
                                failure.message ?: "WorkManager enqueue failed."
                            )
                        }
                    }
            }
            store.getAll()
                .filter {
                    it.jobId !in recoveredIds &&
                        it.state in setOf(TelegramCloudUploadJobState.QUEUED, TelegramCloudUploadJobState.UPLOADING) &&
                        it.retryCount < TelegramCloudUploadQueueStore.MAX_RETRIES
                }
                .forEach { job ->
                    runCatching { enqueue(app, job.jobId) }
                        .onFailure { failure ->
                            if (job.state == TelegramCloudUploadJobState.QUEUED) {
                                store.recordEnqueueFailure(
                                    job.jobId,
                                    failure.message ?: "WorkManager enqueue failed."
                                )
                            }
                        }
                }
        }
    }

    private const val UNIQUE_PREFIX = "habib_storage_telegram_cloud_upload_"
}


/** cancelAndAwait timed out: distinct from a lease/state failure. */
internal class UploadWorkerStopTimeoutException(message: String) :
    IllegalStateException(message)
