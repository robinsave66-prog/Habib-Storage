package com.habib.storage.cloud

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.UUID
import java.security.MessageDigest

/** Durable state for one encrypted Cloud Storage copy sent to one Telegram account. */
enum class TelegramCloudUploadJobState {
    QUEUED,
    UPLOADING,
    PAUSED,
    FAILED,
    VERIFIED,
    CATALOG_PENDING,
    CANCELLED
}

/**
 * Contains no source filename, source URI, password, or plaintext file content.
 * stagingPath must point to an opaque encrypted .hsv file in app-private storage.
 */
internal data class TelegramCloudUploadWorkerTarget(
    val accountId: String,
    val channelId: Long
)

/** Immutable destination copied from the durable queue row and used by the Worker. */
internal fun telegramCloudUploadWorkerTarget(
    job: TelegramCloudUploadJob
): TelegramCloudUploadWorkerTarget = TelegramCloudUploadWorkerTarget(
    accountId = job.accountId,
    channelId = job.channelId
)

data class TelegramCloudUploadJob(
    val jobId: String = UUID.randomUUID().toString(),
    val accountId: String,
    val channelId: Long,
    val opaqueFileName: String,
    val stagingPath: String,
    val expectedSizeBytes: Long,
    /** SHA-256 captured when the encrypted staging copy first enters the durable queue. */
    val stagingSha256: String? = null,
    val messageId: Long? = null,
    val uploadedBytes: Long = 0L,
    val retryCount: Int = 0,
    val state: TelegramCloudUploadJobState = TelegramCloudUploadJobState.QUEUED,
    val lastError: String? = null,
    val leaseOwner: String? = null,
    val leaseExpiresAtEpochMillis: Long? = null,
    val catalogMetadataPath: String? = null,
    /** SHA-256 captured for encrypted catalogue metadata before remote retry cleanup. */
    val catalogMetadataSha256: String? = null,
    val remoteFileId: String? = null,
    val remoteSizeBytes: Long? = null,
    val uploadedAtEpochMillis: Long? = null,
    /** Old queue entries and automatic retries require remote cleanup + a fresh opaque name. */
    val requiresRekeyBeforeUpload: Boolean = false,
    val createdAtEpochMillis: Long = System.currentTimeMillis(),
    val updatedAtEpochMillis: Long = createdAtEpochMillis
) {
    init {
        require(jobId.isNotBlank() && accountId.isNotBlank())
        require(channelId != 0L)
        require(opaqueFileName.matches(Regex("^[a-f0-9-]{16,80}\\.hsv$")))
        require(stagingPath.isNotBlank())
        require(expectedSizeBytes > 0L)
        require(messageId == null || messageId > 0L)
        require(uploadedBytes in 0L..expectedSizeBytes)
        require(retryCount >= 0)
        require((leaseOwner == null) == (leaseExpiresAtEpochMillis == null))
        require(leaseOwner == null || leaseOwner.isNotBlank())
        require(remoteSizeBytes == null || remoteSizeBytes > 0L)
        require(uploadedAtEpochMillis == null || uploadedAtEpochMillis > 0L)
        require(remoteFileId == null || remoteFileId.isNotBlank())
        require(state != TelegramCloudUploadJobState.CATALOG_PENDING ||
            (messageId != null && remoteFileId != null && remoteSizeBytes != null && uploadedAtEpochMillis != null && catalogMetadataPath != null))
    }
}

internal fun TelegramCloudUploadJob.hasLiveLease(
    nowEpochMillis: Long = System.currentTimeMillis()
): Boolean = leaseOwner != null &&
    (leaseExpiresAtEpochMillis ?: 0L) > nowEpochMillis

internal fun TelegramCloudUploadJob.hasExpiredLease(
    nowEpochMillis: Long = System.currentTimeMillis()
): Boolean = leaseOwner != null &&
    (leaseExpiresAtEpochMillis ?: 0L) <= nowEpochMillis

/** Append a note without overwriting the real saved reason (240 cap). */
internal fun appendUploadLastErrorNote(existing: String?, note: String): String {
    val current = existing?.takeIf { it.isNotBlank() } ?: return note.take(240)
    // Cause first and never squeezed out by a long note: the note is
    // shortened to at most 100 chars, the real cause keeps the rest.
    // De-duplicate on that same truncated note: checking the full note
    // never matches what was actually saved, so every repeat appended
    // another copy and gradually squeezed the real cause out.
    val shortNote = note.take(100)
    if (current.contains(shortNote)) return current.take(240)
    val room = (240 - shortNote.length - 1).coerceAtLeast(0)
    return (current.take(room) + " " + shortNote).take(240)
}

/**
 * Truthful enqueue-failure note. Automatic retry happens only for a
 * QUEUED job under the retry limit whose account is not being deleted
 * (the reconcile poll re-enqueues exactly those); every other case
 * says so and names the manual way back instead of promising a retry
 * that will never happen.
 */
internal fun enqueueFailureNote(
    state: TelegramCloudUploadJobState,
    retryCount: Int,
    accountDeleting: Boolean,
    reason: String
): String {
    val cleanReason = reason.trim().let { trimmed ->
        when {
            trimmed.isEmpty() -> "WorkManager enqueue failed."
            trimmed.last() in ".!?" -> trimmed
            else -> "$trimmed."
        }
    }
    return when {
        state == TelegramCloudUploadJobState.QUEUED &&
            retryCount < TelegramCloudUploadQueueStore.MAX_RETRIES &&
            !accountDeleting ->
            "Upload worker could not be restarted: $cleanReason " +
                "It will be retried automatically."
        accountDeleting ->
            "Upload worker was not restarted: $cleanReason " +
                "It will not be retried automatically while the Telegram " +
                "account deletion is in progress."
        state == TelegramCloudUploadJobState.QUEUED ->
            "Upload worker was not restarted: $cleanReason " +
                "It will not be retried automatically; use Retry to try again."
        state == TelegramCloudUploadJobState.UPLOADING ->
            "Upload worker was not restarted: $cleanReason " +
                "It will not be retried automatically while this upload " +
                "is uploading."
        else ->
            "Upload worker was not restarted: $cleanReason " +
                "It will not be retried automatically while this upload " +
                "is ${state.name.lowercase()}; use Retry to try again."
    }
}

internal fun catalogPendingFallbackError(job: TelegramCloudUploadJob): String =
    job.lastError?.takeIf { it.isNotBlank() }
        ?: "The encrypted file is already in Telegram, but its Cloud catalogue entry has not been published yet. Retry Sync to publish it, or Delete to discard this saved task."

/** Why Retry/Delete is blocked (live) or recovering (expired), any state. */
internal fun uploadLeaseBlockedReason(
    job: TelegramCloudUploadJob,
    nowEpochMillis: Long = System.currentTimeMillis()
): String? = when {
    job.hasLiveLease(nowEpochMillis) ->
        if (job.state == TelegramCloudUploadJobState.CATALOG_PENDING) {
            "A catalogue publisher is still running for this item. Retry Sync and Delete stay disabled until it stops or its lease expires."
        } else {
            "An upload worker is still running for this item. Retry and Delete stay disabled until it stops or its lease expires."
        }
    job.hasExpiredLease(nowEpochMillis) ->
        "The previous worker/publisher lease expired and this item is recovering. Retry and Delete are available again."
    else -> null
}

/**
 * Separate persistent queue for ordinary Telegram Cloud Storage uploads.
 * It deliberately does not read or write Private Vault catalogs or credentials.
 */
class TelegramCloudUploadQueueStore(context: Context) {
    private val appContext = context.applicationContext
    private val preferences = appContext.getSharedPreferences(
        "telegram_cloud_upload_queue_v1",
        Context.MODE_PRIVATE
    )
    private val stagingDirectory = File(
        appContext.filesDir,
        "telegram_cloud_upload_staging"
    ).canonicalFile

    /** Durable deletion markers prevent an older worker snapshot from resurrecting a removed job. */
    private fun readDeletedJobIds(): Set<String> {
        val encoded = preferences.getString(KEY_DELETED_JOB_IDS, null) ?: return emptySet()
        return runCatching {
            val array = JSONArray(encoded)
            buildSet { for (index in 0 until array.length()) add(array.getString(index)) }
        }.getOrElse {
            throw IllegalStateException("Saved Telegram Cloud upload deletion markers are invalid; they were not overwritten.", it)
        }
    }

    private fun clearExpiredLeaseForUserAction(current: TelegramCloudUploadJob, nowEpochMillis: Long = System.currentTimeMillis()): TelegramCloudUploadJob {
        if (current.leaseOwner == null) return current
        check((current.leaseExpiresAtEpochMillis ?: 0L) <= nowEpochMillis) {
            "This upload is still active. Wait for its current worker or catalogue publication to stop."
        }
        return current.copy(leaseOwner = null, leaseExpiresAtEpochMillis = null, updatedAtEpochMillis = nowEpochMillis)
    }

    fun getAll(): List<TelegramCloudUploadJob> = synchronized(processLock) {
        readAll()
    }

    private fun readAll(): List<TelegramCloudUploadJob> {
        val encoded = preferences.getString(KEY_JOBS, null) ?: return emptyList()
        return try {
            val array = JSONArray(encoded)
            buildList(array.length()) {
                for (index in 0 until array.length()) {
                    add(array.getJSONObject(index).toJob())
                }
            }.sortedBy { it.createdAtEpochMillis }
        } catch (error: Exception) {
            throw IllegalStateException(
                "Saved Telegram Cloud upload queue is invalid; it was not overwritten.",
                error
            )
        }
    }

    fun get(jobId: String): TelegramCloudUploadJob? = synchronized(processLock) {
        readAll().firstOrNull { it.jobId == jobId }
    }

    /**
     * Verify encrypted staging and catalogue metadata after claim and before TDLib sends
     * the file. Any integrity failure becomes a visible terminal failure, with the
     * encrypted staging copy retained and no Telegram message created.
     */
    fun verifyClaimedUploadInputs(jobId: String, owner: String): String? = synchronized(processLock) {
        val jobs = readAll().toMutableList()
        val index = jobs.indexOfFirst { it.jobId == jobId }
        if (index < 0) return@synchronized "The saved upload disappeared before integrity verification."
        val current = jobs[index]
        check(current.leaseOwner == owner && current.hasLiveLease()) {
            "The upload recovery lease was lost before integrity verification."
        }
        val failure = runCatching {
            val metadataPath = current.catalogMetadataPath
                ?: error("Encrypted catalogue metadata path is missing.")
            validateCatalogMetadataPath(metadataPath, current.jobId)
            val metadataFile = File(metadataPath).canonicalFile
            check(metadataFile.isFile && metadataFile.length() > 0L) {
                "Encrypted catalogue metadata file is missing or empty."
            }
            val trustedMetadataDigest = current.catalogMetadataSha256
            check(!trustedMetadataDigest.isNullOrBlank()) {
                "Encrypted catalogue metadata has no trusted SHA-256 baseline."
            }
            check(sha256(metadataFile) == trustedMetadataDigest) {
                "Encrypted catalogue metadata failed its SHA-256 integrity check."
            }

            validateStagingPath(current.stagingPath)
            val stagedFile = File(current.stagingPath).canonicalFile
            check(stagedFile.isFile && stagedFile.length() == current.expectedSizeBytes) {
                "The encrypted staging file is missing or incomplete."
            }
            if (!current.stagingSha256.isNullOrBlank()) {
                check(sha256(stagedFile) == current.stagingSha256) {
                    "The encrypted staging file failed its SHA-256 integrity check."
                }
            }
        }.exceptionOrNull() ?: return@synchronized null

        val reason = (failure.message ?: "Encrypted upload inputs failed integrity verification.") +
            " Telegram channel files were left untouched; the local encrypted staging copy was retained."
        jobs[index] = current.copy(
            state = TelegramCloudUploadJobState.FAILED,
            lastError = reason.take(240),
            leaseOwner = null,
            leaseExpiresAtEpochMillis = null,
            updatedAtEpochMillis = System.currentTimeMillis()
        )
        persist(jobs)
        reason.take(240)
    }

    fun save(jobInput: TelegramCloudUploadJob) = synchronized(processLock) {
        val jobs = getAll().toMutableList()
        validateStagingPath(jobInput.stagingPath)
        validateCatalogMetadataPath(jobInput.catalogMetadataPath, jobInput.jobId)
        check(jobInput.jobId !in readDeletedJobIds()) {
            "This upload was deleted and cannot be restored by an older queue snapshot."
        }
        val previousRecord = jobs.firstOrNull { it.jobId == jobInput.jobId }
        val stagingDigest = jobInput.stagingSha256 ?: previousRecord?.stagingSha256 ?:
            if (previousRecord == null) sha256(File(jobInput.stagingPath))
            else runCatching { sha256(File(jobInput.stagingPath)) }.getOrNull()
        val metadataDigest = if (previousRecord == null) {
            jobInput.catalogMetadataPath?.let { path -> sha256(File(path)) }
        } else {
            previousRecord.catalogMetadataSha256
        }
        val job = jobInput.copy(stagingSha256 = stagingDigest, catalogMetadataSha256 = metadataDigest)
        validateStagingPath(job.stagingPath)
        validateCatalogMetadataPath(job.catalogMetadataPath, job.jobId)
        if (previousRecord == null && job.catalogMetadataPath != null) {
            require(!job.catalogMetadataSha256.isNullOrBlank()) {
                "Encrypted catalogue metadata integrity digest could not be recorded for the new upload."
            }
        }
        require(jobs.none {
            it.jobId != job.jobId &&
                it.accountId == job.accountId &&
                it.opaqueFileName == job.opaqueFileName
        }) { "This encrypted file is already queued for the selected Telegram account." }

        val index = jobs.indexOfFirst { it.jobId == job.jobId }
        if (index >= 0) {
            val previous = jobs[index]
            require(previous.accountId == job.accountId &&
                previous.channelId == job.channelId &&
                previous.opaqueFileName == job.opaqueFileName &&
                previous.stagingPath == job.stagingPath &&
                previous.expectedSizeBytes == job.expectedSizeBytes) {
                "A queued upload's identity and encrypted staging file cannot be replaced."
            }
            // Reject stale snapshots. Progress and retry counters are monotonic, and a
            // persisted pause cannot be undone by an older worker/foreground callback.
            if (job.updatedAtEpochMillis < previous.updatedAtEpochMillis) return@synchronized
            val terminal = setOf(
                TelegramCloudUploadJobState.VERIFIED,
                TelegramCloudUploadJobState.CATALOG_PENDING,
                TelegramCloudUploadJobState.CANCELLED
            )
            val merged = when {
                previous.state in terminal && job.state !in terminal -> previous
                previous.state == TelegramCloudUploadJobState.PAUSED &&
                    job.state in setOf(TelegramCloudUploadJobState.QUEUED, TelegramCloudUploadJobState.UPLOADING) -> previous.copy(
                        uploadedBytes = maxOf(previous.uploadedBytes, job.uploadedBytes),
                        retryCount = maxOf(previous.retryCount, job.retryCount),
                        // A newer snapshot that explicitly cleared the
                        // error/lease wins; an equal/older one does not
                        // resurrect or erase the persisted values.
                        lastError = if (job.updatedAtEpochMillis > previous.updatedAtEpochMillis) {
                            job.lastError
                        } else {
                            job.lastError ?: previous.lastError
                        },
                        requiresRekeyBeforeUpload = previous.requiresRekeyBeforeUpload || job.requiresRekeyBeforeUpload,
                        updatedAtEpochMillis = maxOf(previous.updatedAtEpochMillis, job.updatedAtEpochMillis)
                    )
                job.updatedAtEpochMillis == previous.updatedAtEpochMillis &&
                    statePriority(job.state) < statePriority(previous.state) -> previous
                else -> job.copy(
                    uploadedBytes = maxOf(previous.uploadedBytes, job.uploadedBytes),
                    retryCount = maxOf(previous.retryCount, job.retryCount),
                    messageId = job.messageId ?: previous.messageId,
                    remoteFileId = job.remoteFileId ?: previous.remoteFileId,
                    remoteSizeBytes = job.remoteSizeBytes ?: previous.remoteSizeBytes,
                    uploadedAtEpochMillis = job.uploadedAtEpochMillis ?: previous.uploadedAtEpochMillis,
                    requiresRekeyBeforeUpload = previous.requiresRekeyBeforeUpload || job.requiresRekeyBeforeUpload,
                    catalogMetadataSha256 = previous.catalogMetadataSha256,
                    // A snapshot save NEVER changes the lease, live or
                    // expired, whatever its timestamp or owner: a stale
                    // snapshot must not clear, replace, extend or
                    // resurrect it. Lease changes happen only through
                    // the explicit claim/renew/release/recordFailure/
                    // recover/clearExpired APIs.
                    leaseOwner = previous.leaseOwner,
                    leaseExpiresAtEpochMillis = previous.leaseExpiresAtEpochMillis
                )
            }
            jobs[index] = merged
        } else {
            jobs += job
        }
        persist(jobs)
    }

    fun pauseForAccounts(accountIds: Set<String>): List<TelegramCloudUploadJob> = synchronized(processLock) {
        if (accountIds.isEmpty()) return@synchronized emptyList()
        val jobs = readAll().toMutableList()
        val paused = mutableListOf<TelegramCloudUploadJob>()
        val now = System.currentTimeMillis()
        jobs.indices.forEach { index ->
            val current = jobs[index]
            if (current.accountId in accountIds && current.state in setOf(
                    TelegramCloudUploadJobState.QUEUED,
                    TelegramCloudUploadJobState.UPLOADING
                )) {
                val updated = current.copy(
                    state = TelegramCloudUploadJobState.PAUSED,
                    requiresRekeyBeforeUpload = true,
                    lastError = appendUploadLastErrorNote(
                        current.lastError, "Paused by the user."
                    ),
                    updatedAtEpochMillis = now
                )
                jobs[index] = updated
                paused += updated
            }
        }
        if (paused.isNotEmpty()) persist(jobs)
        paused
    }

    /** Resume is explicit: app startup and queue reconciliation never call this. */
    fun resumePausedForAccounts(accountIds: Set<String>): List<TelegramCloudUploadJob> = synchronized(processLock) {
        if (accountIds.isEmpty()) return@synchronized emptyList()
        val jobs = readAll().toMutableList()
        val resumed = mutableListOf<TelegramCloudUploadJob>()
        val now = System.currentTimeMillis()
        jobs.indices.forEach { index ->
            val current = jobs[index]
            if (current.accountId in accountIds && current.state == TelegramCloudUploadJobState.PAUSED) {
                val updated = current.copy(
                    state = TelegramCloudUploadJobState.QUEUED,
                    retryCount = 0,
                    requiresRekeyBeforeUpload = true,
                    // Keep the real failure cause visible after resume
                    // until a later outcome replaces it.
                    lastError = current.lastError,
                    updatedAtEpochMillis = now
                )
                jobs[index] = updated
                resumed += updated
            }
        }
        if (resumed.isNotEmpty()) persist(jobs)
        resumed
    }

    /** Records one failed attempt atomically with its lease release. */
    fun recordFailure(jobId: String, owner: String, reason: String): TelegramCloudUploadJob? =
        synchronized(processLock) {
            val jobs = readAll().toMutableList()
            val index = jobs.indexOfFirst { it.jobId == jobId }
            // Owner match is enough even if the lease just expired:
            // the real cause must land in lastError instead of being
            // dropped. A different (live) owner still blocks.
            if (index < 0 || jobs[index].leaseOwner != owner) {
                return@synchronized null
            }
            val current = jobs[index]
            val attempts = current.retryCount + 1
            val exhausted = attempts >= MAX_RETRIES
            val updated = current.copy(
                retryCount = attempts,
                requiresRekeyBeforeUpload = !exhausted,
                state = when {
                    exhausted -> TelegramCloudUploadJobState.FAILED
                    current.state == TelegramCloudUploadJobState.PAUSED -> TelegramCloudUploadJobState.PAUSED
                    else -> TelegramCloudUploadJobState.QUEUED
                },
                lastError = if (exhausted) "Stopped after $MAX_RETRIES failed attempts: $reason".take(240)
                    else reason.take(240),
                leaseOwner = null,
                leaseExpiresAtEpochMillis = null,
                updatedAtEpochMillis = System.currentTimeMillis()
            )
            jobs[index] = updated
            persist(jobs)
            updated
        }

    fun removeForAccount(accountId: String): List<TelegramCloudUploadJob> = synchronized(processLock) {
        require(accountId.isNotBlank())
        val jobs = readAll()
        val removed = jobs.filter { it.accountId == accountId }
        // Atomic: a live lease anywhere in this account blocks the
        // whole removal and nothing is deleted; the lease is never
        // forcibly released here.
        removed.firstOrNull { it.hasLiveLease() }?.let { live ->
            throw IllegalStateException(
                uploadLeaseBlockedReason(live)
                    ?: "An upload worker is still running for this account."
            )
        }
        if (removed.isNotEmpty()) persist(
            jobs.filterNot { it.accountId == accountId },
            readDeletedJobIds() + removed.map { it.jobId }
        )
        removed
    }

    /** Re-keys an inactive upload retry with a fresh opaque name and no stale remote message reference. */
    fun retry(jobId: String): TelegramCloudUploadJob? = synchronized(processLock) {
        val jobs = readAll().toMutableList()
        val index = jobs.indexOfFirst { it.jobId == jobId }
        if (index < 0) return@synchronized null
        var current = jobs[index]
        if (current.state !in setOf(
                TelegramCloudUploadJobState.FAILED,
                TelegramCloudUploadJobState.CANCELLED,
                TelegramCloudUploadJobState.PAUSED,
                TelegramCloudUploadJobState.QUEUED,
                // UPLOADING with an expired lease is recoverable;
                // clearExpiredLeaseForUserAction still blocks a live one.
                TelegramCloudUploadJobState.UPLOADING
            )) {
            return@synchronized null
        }
        current = clearExpiredLeaseForUserAction(current)
        jobs[index] = current
        validateStagingPath(current.stagingPath)
        validateCatalogMetadataPath(current.catalogMetadataPath, current.jobId)
        val stagedFile = File(current.stagingPath).canonicalFile
        val sharedStagingFile = jobs.indices.any { otherIndex ->
            otherIndex != index && File(jobs[otherIndex].stagingPath).canonicalFile == stagedFile
        }
        check(stagedFile.isFile && stagedFile.length() == current.expectedSizeBytes) {
            "The encrypted upload copy is missing or incomplete. Select the original file and upload it again."
        }
        val sourceDigest = sha256(stagedFile)
        check(current.stagingSha256 == null || sourceDigest == current.stagingSha256) {
            "The encrypted upload copy failed its SHA-256 integrity check."
        }
        val freshOpaqueName = newTelegramCloudOpaqueFileName()
        val freshStagedFile = File(stagedFile.parentFile ?: error("Upload staging directory is missing."), freshOpaqueName)
        check(!freshStagedFile.exists()) { "A fresh encrypted upload staging name is already in use." }
        try {
            FileInputStream(stagedFile).use { source ->
                FileOutputStream(freshStagedFile).use { destination ->
                    source.copyTo(destination)
                    destination.fd.sync()
                }
            }
        } catch (failure: Exception) {
            freshStagedFile.delete()
            throw failure
        }
        check(freshStagedFile.isFile && freshStagedFile.length() == current.expectedSizeBytes) {
            freshStagedFile.delete()
            "The fresh encrypted retry copy failed its size check."
        }
        val retried = current.copy(
            opaqueFileName = freshOpaqueName,
            stagingPath = freshStagedFile.canonicalPath,
            messageId = null,
            uploadedBytes = 0L,
            retryCount = 0,
            state = TelegramCloudUploadJobState.QUEUED,
            lastError = null,
            leaseOwner = null,
            leaseExpiresAtEpochMillis = null,
            remoteFileId = null,
            remoteSizeBytes = null,
            uploadedAtEpochMillis = null,
            requiresRekeyBeforeUpload = false,
            updatedAtEpochMillis = System.currentTimeMillis()
        )
        jobs[index] = retried
        try {
            persist(jobs)
        } catch (failure: Exception) {
            freshStagedFile.delete()
            throw failure
        }
        if (!sharedStagingFile) runCatching { stagedFile.delete() }
        retried
    }

    /**
     * Verify both durable encrypted inputs before a user-triggered retry is allowed to
     * delete any Telegram message. The metadata digest is captured when the queue record
     * is first saved and is retained across store recreation and progress updates.
     */
    fun verifyStagingAndMetadataForManualRetry(jobId: String): Boolean = synchronized(processLock) {
        val jobs = readAll().toMutableList()
        val index = jobs.indexOfFirst { it.jobId == jobId }
        if (index < 0) return@synchronized false
        var current = jobs[index]
        check(current.state in setOf(
            TelegramCloudUploadJobState.FAILED,
            TelegramCloudUploadJobState.CANCELLED,
            TelegramCloudUploadJobState.PAUSED,
            TelegramCloudUploadJobState.QUEUED,
            TelegramCloudUploadJobState.UPLOADING
        )) { "This upload is not in a retryable state." }
        // Expiry-aware: a live lease blocks, an expired lease is
        // cleared (persisted) and verification proceeds.
        current = clearExpiredLeaseForUserAction(current)
        jobs[index] = current
        try {
            check(!current.catalogMetadataPath.isNullOrBlank()) {
                "Encrypted catalogue metadata is missing for this older upload. It cannot be safely retried or listed in Gallery; Telegram channel files were left untouched. Select the original file and upload it again."
            }
            validateStagingPath(current.stagingPath)
            validateCatalogMetadataPath(current.catalogMetadataPath, current.jobId)
            val stagedFile = File(current.stagingPath).canonicalFile
            check(stagedFile.isFile && stagedFile.length() == current.expectedSizeBytes) {
                "The encrypted staging copy is missing or incomplete."
            }
            val stagedDigest = sha256(stagedFile)
            check(current.stagingSha256 == null || stagedDigest == current.stagingSha256) {
                "The encrypted staging copy failed its SHA-256 integrity check."
            }
            var metadataDigest = current.catalogMetadataSha256
            if (current.catalogMetadataPath != null) {
                val metadataFile = File(current.catalogMetadataPath).canonicalFile
                check(metadataFile.isFile && metadataFile.length() > 0L) {
                    "Encrypted catalogue metadata is missing or empty."
                }
                val actualMetadataDigest = sha256(metadataFile)
                check(!metadataDigest.isNullOrBlank() && actualMetadataDigest == metadataDigest) {
                    "Encrypted catalogue metadata failed its SHA-256 integrity check."
                }
                metadataDigest = actualMetadataDigest
            }
            if (current.stagingSha256 == null || current.catalogMetadataSha256 != metadataDigest ||
                jobs[index].leaseOwner != current.leaseOwner
            ) {
                jobs[index] = current.copy(
                    stagingSha256 = current.stagingSha256 ?: stagedDigest,
                    catalogMetadataSha256 = metadataDigest,
                    updatedAtEpochMillis = System.currentTimeMillis()
                )
                persist(jobs)
            }
            true
        } catch (failure: Exception) {
            val reason = failure.message ?: "Encrypted retry data could not be verified."
            jobs[index] = current.copy(
                state = TelegramCloudUploadJobState.FAILED,
                leaseOwner = null,
                leaseExpiresAtEpochMillis = null,
                lastError = appendUploadLastErrorNote(
                    current.lastError, "Manual re-key stopped: $reason"
                ),
                updatedAtEpochMillis = System.currentTimeMillis()
            )
            persist(jobs)
            throw IllegalStateException(
                "$reason Telegram channel files were left untouched.",
                failure
            )
        }
    }

    /** Validate the app-private encrypted copy before any stale Telegram message is deleted. */
    fun verifyStagingCopyForAutomaticRetry(jobId: String): Boolean = synchronized(processLock) {
        val found = readAll().firstOrNull { it.jobId == jobId } ?: return@synchronized false
        if (found.state !in setOf(TelegramCloudUploadJobState.QUEUED, TelegramCloudUploadJobState.UPLOADING) ||
            !found.requiresRekeyBeforeUpload || found.hasLiveLease()
        ) return@synchronized false
        val current = clearExpiredLeaseForUserAction(found)
        if (current.leaseOwner != found.leaseOwner) {
            val jobs = readAll().toMutableList()
            val index = jobs.indexOfFirst { it.jobId == jobId }
            if (index >= 0) {
                jobs[index] = current
                persist(jobs)
            }
        }
        try {
            check(!current.catalogMetadataPath.isNullOrBlank()) {
                "Encrypted catalogue metadata is missing for this older upload. Telegram channel files were left untouched; select the original file and upload it again."
            }
            validateStagingPath(current.stagingPath)
            validateCatalogMetadataPath(current.catalogMetadataPath, current.jobId)
            val stagedFile = File(current.stagingPath).canonicalFile
            check(stagedFile.isFile && stagedFile.length() == current.expectedSizeBytes) {
                "The encrypted upload copy is missing or incomplete; Telegram channel files were left untouched."
            }
            val actualDigest = sha256(stagedFile)
            check(current.stagingSha256 == null || actualDigest == current.stagingSha256) {
                "The encrypted upload copy failed its SHA-256 integrity check; Telegram channel files were left untouched."
            }
            var metadataDigest = current.catalogMetadataSha256
            current.catalogMetadataPath?.let { path ->
                val metadataFile = File(path).canonicalFile
                check(metadataFile.isFile && metadataFile.length() > 0L) {
                    "Encrypted catalogue metadata is missing or empty; Telegram channel files were left untouched."
                }
                val actualMetadataDigest = sha256(metadataFile)
                check(!metadataDigest.isNullOrBlank() && actualMetadataDigest == metadataDigest) {
                    "Encrypted catalogue metadata failed its SHA-256 integrity check; Telegram channel files were left untouched."
                }
                metadataDigest = actualMetadataDigest
            }
            if (current.stagingSha256 == null || current.catalogMetadataSha256 != metadataDigest) {
                val jobs = readAll().toMutableList()
                val index = jobs.indexOfFirst { it.jobId == jobId }
                if (index >= 0) {
                    jobs[index] = jobs[index].copy(
                        stagingSha256 = jobs[index].stagingSha256 ?: actualDigest,
                        catalogMetadataSha256 = metadataDigest
                    )
                    persist(jobs)
                }
            }
            true
        } catch (failure: Exception) {
            val reason = failure.message ?: "Encrypted upload retry data could not be verified."
            val jobs = readAll().toMutableList()
            val index = jobs.indexOfFirst { it.jobId == jobId }
            if (index >= 0 && !jobs[index].hasLiveLease()) {
                jobs[index] = jobs[index].copy(
                    state = TelegramCloudUploadJobState.FAILED,
                    leaseOwner = null,
                    leaseExpiresAtEpochMillis = null,
                    lastError = appendUploadLastErrorNote(
                        jobs[index].lastError, "Automatic re-key stopped: $reason"
                    ),
                    updatedAtEpochMillis = System.currentTimeMillis()
                )
                persist(jobs)
            }
            throw IllegalStateException("$reason Telegram channel files were left untouched.", failure)
        }
    }

    /** Validate pending catalogue metadata before attempting foreground publication. */
    fun verifyPendingCatalogMetadata(jobId: String, owner: String? = null): Boolean = synchronized(processLock) {
        val jobs = readAll().toMutableList()
        val index = jobs.indexOfFirst { it.jobId == jobId }
        if (index < 0) return@synchronized false
        val current = jobs[index]
        if (current.state != TelegramCloudUploadJobState.CATALOG_PENDING) return@synchronized false
        val now = System.currentTimeMillis()
        if (owner != null && current.leaseOwner != owner &&
            current.hasLiveLease(now)
        ) {
            // Another live publisher owns it; do not mutate.
            return@synchronized false
        } else if (owner == null && current.leaseOwner != null &&
            (current.leaseExpiresAtEpochMillis ?: 0L) > now
        ) {
            // Ownerless verification is a read-only preflight. Never mutate a job
            // while a catalogue publisher still owns its live lease.
            return@synchronized false
        }
        try {
            val path = current.catalogMetadataPath
                ?: error("Encrypted catalogue metadata is missing.")
            validateCatalogMetadataPath(path, current.jobId)
            val metadataFile = File(path).canonicalFile
            check(metadataFile.isFile && metadataFile.length() > 0L) {
                "Encrypted catalogue metadata is missing or empty."
            }
            val trustedBaseline = current.catalogMetadataSha256
            check(!trustedBaseline.isNullOrBlank()) {
                "Encrypted catalogue metadata has no trusted SHA-256 baseline. It cannot be published or retried; Telegram channel files were left untouched."
            }
            val actualDigest = sha256(metadataFile)
            check(actualDigest == trustedBaseline) {
                "Encrypted catalogue metadata failed its SHA-256 integrity check. Telegram channel files were left untouched."
            }
            if (owner != null && !current.hasLiveLease(now)) {
                // Lease expired during verification: keep the reason
                // visible instead of silently returning success.
                jobs[index] = current.copy(
                    lastError = appendUploadLastErrorNote(
                        current.lastError,
                        "Catalogue publisher lease expired during metadata verification; Retry Sync is available."
                    ),
                    leaseOwner = null,
                    leaseExpiresAtEpochMillis = null,
                    updatedAtEpochMillis = System.currentTimeMillis()
                )
                persist(jobs)
                return@synchronized false
            }
            true
        } catch (failure: Exception) {
            jobs[index] = current.copy(
                state = TelegramCloudUploadJobState.FAILED,
                requiresRekeyBeforeUpload = false,
                lastError = appendUploadLastErrorNote(
                    current.lastError,
                    "Catalogue recovery stopped: " +
                        (failure.message ?: "Encrypted catalogue metadata is corrupt.")
                ),
                leaseOwner = null,
                leaseExpiresAtEpochMillis = null,
                updatedAtEpochMillis = System.currentTimeMillis()
            )
            persist(jobs)
            false
        }
    }

    /**
     * Re-keys a queued automatic retry only after the worker has removed every verified
     * Telegram message carrying the previous opaque name. Preserve retryCount so this
     * path cannot reset or bypass the finite automatic retry budget.
     */
    fun rekeyForAutomaticRetry(jobId: String): TelegramCloudUploadJob? = synchronized(processLock) {
        val jobs = readAll().toMutableList()
        val index = jobs.indexOfFirst { it.jobId == jobId }
        if (index < 0) return@synchronized null
        val current = jobs[index]
        if (current.state !in setOf(TelegramCloudUploadJobState.QUEUED, TelegramCloudUploadJobState.UPLOADING) ||
            !current.requiresRekeyBeforeUpload
        ) return@synchronized null
        // Live lease blocks; expired lease is cleared by the re-key copy.
        check(!current.hasLiveLease()) {
            "This upload is still being processed and cannot be re-keyed yet."
        }
        validateStagingPath(current.stagingPath)
        validateCatalogMetadataPath(current.catalogMetadataPath, current.jobId)
        val stagedFile = File(current.stagingPath).canonicalFile
        val sharedStagingFile = jobs.indices.any { otherIndex ->
            otherIndex != index && File(jobs[otherIndex].stagingPath).canonicalFile == stagedFile
        }
        check(stagedFile.isFile && stagedFile.length() == current.expectedSizeBytes) {
            "The encrypted upload copy is missing or incomplete. Select the original file and upload it again."
        }
        val sourceDigest = sha256(stagedFile)
        check(current.stagingSha256 == null || sourceDigest == current.stagingSha256) {
            "The encrypted upload copy failed its SHA-256 integrity check."
        }
        val freshOpaqueName = newTelegramCloudOpaqueFileName()
        val freshStagedFile = File(stagedFile.parentFile ?: error("Upload staging directory is missing."), freshOpaqueName)
        check(!freshStagedFile.exists()) { "A fresh encrypted upload staging name is already in use." }
        try {
            FileInputStream(stagedFile).use { source ->
                FileOutputStream(freshStagedFile).use { destination ->
                    source.copyTo(destination)
                    destination.fd.sync()
                }
            }
            check(freshStagedFile.isFile && freshStagedFile.length() == current.expectedSizeBytes &&
                sha256(freshStagedFile) == sourceDigest
            ) {
                "The fresh encrypted retry copy failed its size or SHA-256 integrity check."
            }
            val retried = current.copy(
                stagingSha256 = sourceDigest,
                opaqueFileName = freshOpaqueName,
                stagingPath = freshStagedFile.canonicalPath,
                messageId = null,
                uploadedBytes = 0L,
                state = TelegramCloudUploadJobState.QUEUED,
                lastError = null,
                leaseOwner = null,
                leaseExpiresAtEpochMillis = null,
                remoteFileId = null,
                remoteSizeBytes = null,
                uploadedAtEpochMillis = null,
                requiresRekeyBeforeUpload = false,
                updatedAtEpochMillis = System.currentTimeMillis()
            )
            jobs[index] = retried
            persist(jobs)
            if (!sharedStagingFile) runCatching { stagedFile.delete() }
            retried
        } catch (failure: Exception) {
            freshStagedFile.delete()
            throw failure
        }
    }

    /** Mark a queued job as failed when remote cleanup is unsafe or its identity cannot be verified. */
    fun failAutomaticRekey(jobId: String, reason: String): Boolean = synchronized(processLock) {
        val jobs = readAll().toMutableList()
        val index = jobs.indexOfFirst { it.jobId == jobId }
        if (index < 0) return@synchronized false
        val current = jobs[index]
        if (!current.requiresRekeyBeforeUpload || current.hasLiveLease()) {
            return@synchronized false
        }
        jobs[index] = current.copy(
            state = TelegramCloudUploadJobState.FAILED,
            leaseOwner = null,
            leaseExpiresAtEpochMillis = null,
            lastError = appendUploadLastErrorNote(current.lastError, reason),
            updatedAtEpochMillis = System.currentTimeMillis()
        )
        persist(jobs)
        true
    }

    /**
     * A user action may release a catalogue lease only after its recorded expiry.
     * Cancellation requests do not prove that a remote publisher has stopped.
     */
    fun releaseCatalogPendingLeaseAfterWorkerStopped(jobId: String): Boolean = synchronized(processLock) {
        val jobs = readAll().toMutableList()
        val index = jobs.indexOfFirst { it.jobId == jobId }
        if (index < 0) return@synchronized false
        val current = jobs[index]
        if (current.state != TelegramCloudUploadJobState.CATALOG_PENDING) return@synchronized false
        if (current.leaseOwner == null) return@synchronized true
        val now = System.currentTimeMillis()
        if ((current.leaseExpiresAtEpochMillis ?: 0L) > now) return@synchronized false
        jobs[index] = current.copy(
            leaseOwner = null,
            leaseExpiresAtEpochMillis = null,
            lastError = appendUploadLastErrorNote(
                current.lastError,
                "The previous catalogue publication lease expired. Retry Sync and Delete are available."
            ),
            updatedAtEpochMillis = now
        )
        persist(jobs)
        true
    }

    /** Removes one inactive queue item and only its validated app-private encrypted staging data. */
    fun removeAndDelete(jobId: String): Boolean = synchronized(processLock) {
        val jobs = readAll().toMutableList()
        val index = jobs.indexOfFirst { it.jobId == jobId }
        if (index < 0) return@synchronized false
        val current = clearExpiredLeaseForUserAction(jobs[index])
        jobs[index] = current
        validateStagingPath(current.stagingPath)
        validateCatalogMetadataPath(current.catalogMetadataPath, current.jobId)
        val stagedFile = File(current.stagingPath).canonicalFile
        val stagedParent = stagedFile.parentFile
        val isolatedJobDirectory = stagedParent != null &&
            stagedParent.parentFile == stagingDirectory &&
            stagedParent.name == "job-${current.jobId}"
        if (stagedFile.exists()) {
            check(stagedFile.isFile && stagedFile.delete()) {
                "The encrypted staging copy could not be deleted. The queue item was kept."
            }
        }
        if (isolatedJobDirectory) {
            val jobDirectory = requireNotNull(stagedParent)
            if (jobDirectory.exists()) {
                check(jobDirectory.delete() || !jobDirectory.exists()) {
                    "The encrypted staging folder could not be deleted. The queue item was kept."
                }
            }
        }
        TelegramCloudUploadCatalogMetadataStore(stagingDirectory)
            .delete(current.catalogMetadataPath, current.jobId)
        jobs.removeAt(index)
        persist(jobs, readDeletedJobIds() + jobId)
        true
    }

    /** Atomically finalizes a foreground upload only while its original lease is still owned. */
    fun removeOwned(
        jobId: String,
        owner: String,
        expectedState: TelegramCloudUploadJobState
    ): Boolean = synchronized(processLock) {
        val jobs = readAll().toMutableList()
        val index = jobs.indexOfFirst { it.jobId == jobId }
        if (index < 0) return@synchronized false
        val current = jobs[index]
        check(current.state == expectedState && current.leaseOwner == owner &&
            (current.leaseExpiresAtEpochMillis ?: 0L) > System.currentTimeMillis()
        ) { "This upload no longer owns its processing lease; the queue record was retained." }
        jobs.removeAt(index)
        persist(jobs, readDeletedJobIds() + jobId)
        true
    }

    fun remove(jobId: String): Boolean = synchronized(processLock) {
        val jobs = readAll().toMutableList()
        val index = jobs.indexOfFirst { it.jobId == jobId }
        if (index < 0) return@synchronized false
        val current = clearExpiredLeaseForUserAction(jobs[index])
        jobs.removeAt(index)
        persist(jobs, readDeletedJobIds() + current.jobId)
        true
    }

    /**
     * Recovers uploads whose worker lease expired. The encrypted staging file and
     * metadata remain untouched; the caller must enqueue a replacement WorkManager job.
     */
    fun recoverExpiredLeases(nowEpochMillis: Long = System.currentTimeMillis()): List<TelegramCloudUploadJob> =
        synchronized(processLock) {
            val jobs = readAll().toMutableList()
            val recovered = mutableListOf<TelegramCloudUploadJob>()
            jobs.indices.forEach { index ->
                val current = jobs[index]
                val hasExpiredLease = current.leaseOwner != null &&
                    (current.leaseExpiresAtEpochMillis ?: 0L) <= nowEpochMillis
                val orphanedUploadLease = current.state == TelegramCloudUploadJobState.UPLOADING && current.leaseOwner == null
                if (hasExpiredLease || orphanedUploadLease) {
                    val expiredUploadLease = current.state == TelegramCloudUploadJobState.UPLOADING
                    val updated = current.copy(
                        state = if (expiredUploadLease) TelegramCloudUploadJobState.QUEUED else current.state,
                        leaseOwner = null,
                        leaseExpiresAtEpochMillis = null,
                        requiresRekeyBeforeUpload = if (expiredUploadLease) true else current.requiresRekeyBeforeUpload,
                        lastError = appendUploadLastErrorNote(
                            current.lastError,
                            when (current.state) {
                                TelegramCloudUploadJobState.UPLOADING -> "Previous upload worker stopped responding. The encrypted copy was retained and safely re-queued."
                                TelegramCloudUploadJobState.CATALOG_PENDING -> "Previous catalogue publication lease expired. The encrypted upload and Telegram copy were retained; Retry Sync and Delete are available again."
                                else -> "An expired processing lease was released. Retry and Delete are available again."
                            }
                        ),
                        updatedAtEpochMillis = nowEpochMillis
                    )
                    jobs[index] = updated
                    recovered += updated
                }
            }
            if (recovered.isNotEmpty()) persist(jobs)
            recovered
        }

    /**
     * Older workers could persist VERIFIED before catalogue metadata was mandatory.
     * Keep those records visible as FAILED instead of silently removing an upload that
     * can never be listed in the encrypted Gallery catalogue.
     */
    fun failVerifiedJobsMissingCatalogMetadata(
        nowEpochMillis: Long = System.currentTimeMillis()
    ): List<TelegramCloudUploadJob> = synchronized(processLock) {
        val jobs = readAll().toMutableList()
        val failed = mutableListOf<TelegramCloudUploadJob>()
        jobs.indices.forEach { index ->
            val current = jobs[index]
            // A live lease owner may still be finalizing this row;
            // never fail it underneath the owner.
            if (current.state == TelegramCloudUploadJobState.VERIFIED &&
                !current.hasLiveLease(nowEpochMillis)
            ) {
                val metadataFailure = runCatching {
                    val path = current.catalogMetadataPath
                        ?: error("Encrypted catalogue metadata path is missing.")
                    validateCatalogMetadataPath(path, current.jobId)
                    val metadataFile = File(path).canonicalFile
                    check(metadataFile.isFile && metadataFile.length() > 0L) {
                        "Encrypted catalogue metadata file is missing or empty."
                    }
                    val actualDigest = sha256(metadataFile)
                    check(!current.catalogMetadataSha256.isNullOrBlank() &&
                        actualDigest == current.catalogMetadataSha256
                    ) { "Encrypted catalogue metadata failed its SHA-256 integrity check." }
                }.exceptionOrNull()
                if (metadataFailure != null) {
                    val updated = current.copy(
                        state = TelegramCloudUploadJobState.FAILED,
                        requiresRekeyBeforeUpload = false,
                        lastError = appendUploadLastErrorNote(
                            current.lastError,
                            "An older app version marked this Telegram upload complete, but its encrypted catalogue metadata is unavailable or invalid: " +
                                (metadataFailure.message ?: "metadata verification failed") +
                                " The Telegram file was retained and cannot appear in Gallery. Select the original file and upload it again."
                        ),
                        leaseOwner = null,
                        leaseExpiresAtEpochMillis = null,
                        updatedAtEpochMillis = nowEpochMillis
                    )
                    jobs[index] = updated
                    failed += updated
                }
            }
        }
        if (failed.isNotEmpty()) persist(jobs)
        failed
    }

    /** Atomically claims a completed upload while its encrypted catalogue entry is published. */
    fun claimCatalogPending(
        jobId: String,
        owner: String,
        leaseDurationMillis: Long = 15L * 60L * 1000L,
        nowEpochMillis: Long = System.currentTimeMillis()
    ): TelegramCloudUploadJob? = synchronized(processLock) {
        require(owner.isNotBlank() && leaseDurationMillis > 0L)
        val jobs = readAll().toMutableList()
        val index = jobs.indexOfFirst { it.jobId == jobId }
        if (index < 0) return@synchronized null
        val current = jobs[index]
        if (current.state != TelegramCloudUploadJobState.CATALOG_PENDING) return@synchronized null
        if (TelegramAccountDeletionGate.isDeleting(appContext, current.accountId)) {
            return@synchronized null
        }
        if (current.leaseOwner != null &&
            (current.leaseExpiresAtEpochMillis ?: 0L) > nowEpochMillis
        ) return@synchronized null
        val claimed = current.copy(
            leaseOwner = owner,
            leaseExpiresAtEpochMillis = nowEpochMillis + leaseDurationMillis,
            updatedAtEpochMillis = nowEpochMillis
        )
        jobs[index] = claimed
        persist(jobs)
        claimed
    }

    /** A catalogue publish must still own a live lease immediately before and after the remote write. */
    fun isCatalogPendingLeaseOwned(
        jobId: String,
        owner: String,
        nowEpochMillis: Long = System.currentTimeMillis()
    ): Boolean = synchronized(processLock) {
        val current = readAll().firstOrNull { it.jobId == jobId } ?: return@synchronized false
        current.state == TelegramCloudUploadJobState.CATALOG_PENDING &&
            current.leaseOwner == owner &&
            (current.leaseExpiresAtEpochMillis ?: 0L) > nowEpochMillis
    }

    /** Save a publish diagnostic and release the lease without changing the pending remote upload. */
    fun recordCatalogPendingFailure(jobId: String, owner: String, reason: String): Boolean =
        synchronized(processLock) {
            val jobs = readAll().toMutableList()
            val index = jobs.indexOfFirst { it.jobId == jobId }
            if (index < 0) return@synchronized false
            val current = jobs[index]
            if (current.state != TelegramCloudUploadJobState.CATALOG_PENDING ||
                current.leaseOwner != owner
            ) return@synchronized false
            jobs[index] = current.copy(
                lastError = appendUploadLastErrorNote(current.lastError, reason),
                leaseOwner = null,
                leaseExpiresAtEpochMillis = null,
                updatedAtEpochMillis = System.currentTimeMillis()
            )
            persist(jobs)
            true
        }

    /** Remove a pending row only after its current publisher still owns the live lease. */
    fun removeCatalogPending(jobId: String, owner: String): Boolean = synchronized(processLock) {
        val jobs = readAll().toMutableList()
        val index = jobs.indexOfFirst { it.jobId == jobId }
        if (index < 0) return@synchronized false
        val current = jobs[index]
        check(current.state == TelegramCloudUploadJobState.CATALOG_PENDING &&
            current.leaseOwner == owner &&
            (current.leaseExpiresAtEpochMillis ?: 0L) > System.currentTimeMillis()
        ) { "Catalogue publication no longer owns this upload lease; the pending record was retained." }
        jobs.removeAt(index)
        persist(jobs, readDeletedJobIds() + jobId)
        true
    }

    /** Prevents a foreground upload and recovery worker from sending one job concurrently. */
    fun claim(jobId: String, owner: String, leaseDurationMillis: Long = DEFAULT_LEASE_MILLIS,
              nowEpochMillis: Long = System.currentTimeMillis()): TelegramCloudUploadJob? =
        synchronized(processLock) {
            require(owner.isNotBlank() && leaseDurationMillis > 0L)
            val jobs = readAll().toMutableList()
            val index = jobs.indexOfFirst { it.jobId == jobId }
            if (index < 0) return@synchronized null
            val current = jobs[index]
            if (TelegramAccountDeletionGate.isDeleting(appContext, current.accountId)) {
                return@synchronized null
            }
            if (current.requiresRekeyBeforeUpload) return@synchronized null
            if (current.state in setOf(
                    TelegramCloudUploadJobState.PAUSED,
                    TelegramCloudUploadJobState.FAILED,
                    TelegramCloudUploadJobState.VERIFIED,
                    TelegramCloudUploadJobState.CATALOG_PENDING,
                    TelegramCloudUploadJobState.CANCELLED
                )) return@synchronized null
            if (current.leaseOwner != null &&
                (current.leaseExpiresAtEpochMillis ?: 0L) > nowEpochMillis &&
                current.leaseOwner != owner) return@synchronized null
            val claimed = current.copy(leaseOwner = owner,
                leaseExpiresAtEpochMillis = nowEpochMillis + leaseDurationMillis,
                updatedAtEpochMillis = nowEpochMillis)
            jobs[index] = claimed
            persist(jobs)
            claimed
        }

    fun renewLease(jobId: String, owner: String, leaseDurationMillis: Long = DEFAULT_LEASE_MILLIS,
                   nowEpochMillis: Long = System.currentTimeMillis()): TelegramCloudUploadJob? =
        synchronized(processLock) {
            require(owner.isNotBlank() && leaseDurationMillis > 0L)
            val jobs = readAll().toMutableList()
            val index = jobs.indexOfFirst { it.jobId == jobId }
            if (index < 0) return@synchronized null
            val current = jobs[index]
            if (current.leaseOwner != owner ||
                (current.leaseExpiresAtEpochMillis ?: 0L) <= nowEpochMillis
            ) return@synchronized null
            val renewed = current.copy(
                leaseExpiresAtEpochMillis = nowEpochMillis + leaseDurationMillis,
                updatedAtEpochMillis = nowEpochMillis)
            jobs[index] = renewed
            persist(jobs)
            renewed
        }

    fun isLeaseOwned(
        jobId: String,
        owner: String,
        nowEpochMillis: Long = System.currentTimeMillis()
    ): Boolean = synchronized(processLock) {
        val current = readAll().firstOrNull { it.jobId == jobId }
            ?: return@synchronized false
        current.leaseOwner == owner && current.hasLiveLease(nowEpochMillis)
    }

    /**
     * A recovered QUEUED job whose WorkManager enqueue failed stays
     * QUEUED (next poll retries the enqueue) with the failure visible
     * in lastError instead of silently stalling.
     */
    fun recordEnqueueFailure(jobId: String, reason: String): Boolean =
        synchronized(processLock) {
            val jobs = readAll().toMutableList()
            val index = jobs.indexOfFirst { it.jobId == jobId }
            if (index < 0) return@synchronized false
            val current = jobs[index]
            if (current.state !in setOf(
                    TelegramCloudUploadJobState.QUEUED,
                    TelegramCloudUploadJobState.UPLOADING,
                    TelegramCloudUploadJobState.FAILED,
                    TelegramCloudUploadJobState.PAUSED
                )
            ) {
                return@synchronized false
            }
            val note = enqueueFailureNote(
                state = current.state,
                retryCount = current.retryCount,
                accountDeleting = TelegramAccountDeletionGate.isDeleting(
                    appContext, current.accountId
                ),
                reason = reason
            )
            // De-duplicate on the truncated note that is actually
            // saved (see appendUploadLastErrorNote), never the full
            // note, so repeats cannot append copies over the cause.
            if (current.lastError?.contains(note.take(100)) == true) {
                return@synchronized true
            }
            jobs[index] = current.copy(
                lastError = appendUploadLastErrorNote(current.lastError, note),
                updatedAtEpochMillis = System.currentTimeMillis()
            )
            persist(jobs)
            true
        }

    fun release(jobId: String, owner: String): Boolean = synchronized(processLock) {
        val jobs = readAll().toMutableList()
        val index = jobs.indexOfFirst { it.jobId == jobId }
        if (index < 0 || jobs[index].leaseOwner != owner) return@synchronized false
        jobs[index] = jobs[index].copy(leaseOwner = null, leaseExpiresAtEpochMillis = null,
            updatedAtEpochMillis = System.currentTimeMillis())
        persist(jobs)
        true
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                if (read > 0) digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { byte -> "%02x".format(byte) }
    }

    private fun validateStagingPath(path: String) {
        val candidate = File(path).canonicalFile
        val prefix = stagingDirectory.path + File.separator
        val parent = candidate.parentFile
        val isLegacyPath = parent == stagingDirectory
        val isJobPath = parent?.parentFile == stagingDirectory &&
            parent.name.matches(Regex("^job-[0-9a-fA-F-]{36}$"))
        require(candidate.path.startsWith(prefix) &&
            (isLegacyPath || isJobPath) &&
            candidate.name.matches(Regex("^[a-f0-9-]{16,80}\\.hsv$"))) {
            "Upload queue accepts only opaque encrypted files inside private Cloud staging."
        }
    }

    private fun validateCatalogMetadataPath(path: String?, jobId: String) {
        if (path == null) return
        val candidate = File(path).canonicalFile
        require(candidate.parentFile == stagingDirectory &&
            candidate.name == "catalog-meta-" +
                UUID.nameUUIDFromBytes(jobId.toByteArray()).toString() + ".hsc") {
            "Upload queue accepts only encrypted catalog metadata inside private Cloud staging."
        }
    }

    private fun persist(jobs: List<TelegramCloudUploadJob>, deletedJobIds: Set<String>? = null) {
        val array = JSONArray()
        jobs.forEach { array.put(it.toJson()) }
        val editor = preferences.edit().putString(KEY_JOBS, array.toString())
        if (deletedJobIds != null) {
            val deleted = JSONArray()
            deletedJobIds.sorted().forEach(deleted::put)
            editor.putString(KEY_DELETED_JOB_IDS, deleted.toString())
        }
        check(editor.commit()) { "Could not persist Telegram Cloud upload queue." }
    }

    private fun TelegramCloudUploadJob.toJson(): JSONObject = JSONObject().apply {
        put("jobId", jobId)
        put("accountId", accountId)
        put("channelId", channelId)
        put("opaqueFileName", opaqueFileName)
        put("stagingPath", stagingPath)
        put("expectedSizeBytes", expectedSizeBytes)
        put("stagingSha256", stagingSha256 ?: JSONObject.NULL)
        put("messageId", messageId ?: JSONObject.NULL)
        put("uploadedBytes", uploadedBytes)
        put("retryCount", retryCount)
        put("state", state.name)
        put("lastError", lastError ?: JSONObject.NULL)
        put("leaseOwner", leaseOwner ?: JSONObject.NULL)
        put("leaseExpiresAtEpochMillis", leaseExpiresAtEpochMillis ?: JSONObject.NULL)
        put("catalogMetadataPath", catalogMetadataPath ?: JSONObject.NULL)
        put("catalogMetadataSha256", catalogMetadataSha256 ?: JSONObject.NULL)
        put("remoteFileId", remoteFileId ?: JSONObject.NULL)
        put("remoteSizeBytes", remoteSizeBytes ?: JSONObject.NULL)
        put("uploadedAtEpochMillis", uploadedAtEpochMillis ?: JSONObject.NULL)
        put("requiresRekeyBeforeUpload", requiresRekeyBeforeUpload)
        put("createdAtEpochMillis", createdAtEpochMillis)
        put("updatedAtEpochMillis", updatedAtEpochMillis)
    }

    private fun JSONObject.toJob(): TelegramCloudUploadJob = TelegramCloudUploadJob(
        jobId = getString("jobId"),
        accountId = getString("accountId"),
        channelId = getLong("channelId"),
        opaqueFileName = getString("opaqueFileName"),
        stagingPath = getString("stagingPath"),
        expectedSizeBytes = getLong("expectedSizeBytes"),
        stagingSha256 = if (!has("stagingSha256") || isNull("stagingSha256")) null else getString("stagingSha256"),
        messageId = if (isNull("messageId")) null else getLong("messageId"),
        uploadedBytes = getLong("uploadedBytes"),
        retryCount = if (has("retryCount")) getInt("retryCount") else 0,
        state = TelegramCloudUploadJobState.valueOf(getString("state")),
        lastError = if (isNull("lastError")) null else getString("lastError"),
        leaseOwner = if (!has("leaseOwner") || isNull("leaseOwner")) null else getString("leaseOwner"),
        leaseExpiresAtEpochMillis = if (!has("leaseExpiresAtEpochMillis") || isNull("leaseExpiresAtEpochMillis")) null else getLong("leaseExpiresAtEpochMillis"),
        catalogMetadataPath = if (!has("catalogMetadataPath") || isNull("catalogMetadataPath")) null else getString("catalogMetadataPath"),
        catalogMetadataSha256 = if (!has("catalogMetadataSha256") || isNull("catalogMetadataSha256")) null else getString("catalogMetadataSha256"),
        remoteFileId = if (!has("remoteFileId") || isNull("remoteFileId")) null else getString("remoteFileId"),
        remoteSizeBytes = if (!has("remoteSizeBytes") || isNull("remoteSizeBytes")) null else getLong("remoteSizeBytes"),
        uploadedAtEpochMillis = if (!has("uploadedAtEpochMillis") || isNull("uploadedAtEpochMillis")) null else getLong("uploadedAtEpochMillis"),
        requiresRekeyBeforeUpload = if (has("requiresRekeyBeforeUpload")) getBoolean("requiresRekeyBeforeUpload") else
            TelegramCloudUploadJobState.valueOf(getString("state")) in setOf(
                TelegramCloudUploadJobState.QUEUED,
                TelegramCloudUploadJobState.PAUSED,
                TelegramCloudUploadJobState.UPLOADING
            ),
        createdAtEpochMillis = getLong("createdAtEpochMillis"),
        updatedAtEpochMillis = getLong("updatedAtEpochMillis")
    )

    private fun statePriority(state: TelegramCloudUploadJobState): Int = when (state) {
        TelegramCloudUploadJobState.QUEUED -> 0
        TelegramCloudUploadJobState.UPLOADING -> 1
        TelegramCloudUploadJobState.PAUSED -> 2
        TelegramCloudUploadJobState.FAILED -> 3
        TelegramCloudUploadJobState.CATALOG_PENDING -> 4
        TelegramCloudUploadJobState.VERIFIED -> 5
        TelegramCloudUploadJobState.CANCELLED -> 6
    }

    internal companion object {
        const val MAX_RETRIES = 3
        const val KEY_JOBS = "jobs_v1"
        const val KEY_DELETED_JOB_IDS = "deleted_job_ids_v1"
        const val DEFAULT_LEASE_MILLIS = 5 * 60 * 1000L
        val processLock = Any()
    }
}
