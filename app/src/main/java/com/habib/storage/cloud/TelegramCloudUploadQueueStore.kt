package com.habib.storage.cloud

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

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
data class TelegramCloudUploadJob(
    val jobId: String = UUID.randomUUID().toString(),
    val accountId: String,
    val channelId: Long,
    val opaqueFileName: String,
    val stagingPath: String,
    val expectedSizeBytes: Long,
    val messageId: Long? = null,
    val uploadedBytes: Long = 0L,
    val state: TelegramCloudUploadJobState = TelegramCloudUploadJobState.QUEUED,
    val lastError: String? = null,
    val leaseOwner: String? = null,
    val leaseExpiresAtEpochMillis: Long? = null,
    val catalogMetadataPath: String? = null,
    val remoteFileId: String? = null,
    val remoteSizeBytes: Long? = null,
    val uploadedAtEpochMillis: Long? = null,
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
        require((leaseOwner == null) == (leaseExpiresAtEpochMillis == null))
        require(leaseOwner == null || leaseOwner.isNotBlank())
        require(remoteSizeBytes == null || remoteSizeBytes > 0L)
        require(uploadedAtEpochMillis == null || uploadedAtEpochMillis > 0L)
        require(remoteFileId == null || remoteFileId.isNotBlank())
        require(state != TelegramCloudUploadJobState.CATALOG_PENDING ||
            (messageId != null && remoteFileId != null && remoteSizeBytes != null && uploadedAtEpochMillis != null && catalogMetadataPath != null))
    }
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

    fun save(job: TelegramCloudUploadJob) = synchronized(processLock) {
        validateStagingPath(job.stagingPath)
        validateCatalogMetadataPath(job.catalogMetadataPath, job.jobId)
        val jobs = getAll().toMutableList()
        require(jobs.none {
            it.jobId != job.jobId &&
                it.accountId == job.accountId &&
                it.opaqueFileName == job.opaqueFileName
        }) { "This encrypted file is already queued for the selected Telegram account." }

        val index = jobs.indexOfFirst { it.jobId == job.jobId }
        if (index >= 0) {
            val previous = jobs[index]
            require(previous.accountId == job.accountId &&
                previous.opaqueFileName == job.opaqueFileName &&
                previous.stagingPath == job.stagingPath &&
                previous.expectedSizeBytes == job.expectedSizeBytes) {
                "A queued upload's identity and encrypted staging file cannot be replaced."
            }
            jobs[index] = job
        } else {
            jobs += job
        }
        persist(jobs)
    }

    fun removeForAccount(accountId: String): List<TelegramCloudUploadJob> = synchronized(processLock) {
        require(accountId.isNotBlank())
        val jobs = readAll()
        val removed = jobs.filter { it.accountId == accountId }
        if (removed.isNotEmpty()) persist(jobs.filterNot { it.accountId == accountId })
        removed
    }

    fun remove(jobId: String): Boolean = synchronized(processLock) {
        val jobs = readAll().toMutableList()
        val removed = jobs.removeAll { it.jobId == jobId }
        if (removed) persist(jobs)
        removed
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
            if (current.state == TelegramCloudUploadJobState.VERIFIED ||
                current.state == TelegramCloudUploadJobState.CATALOG_PENDING ||
                current.state == TelegramCloudUploadJobState.CANCELLED) return@synchronized null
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
            if (index < 0 || jobs[index].leaseOwner != owner) return@synchronized null
            val renewed = jobs[index].copy(
                leaseExpiresAtEpochMillis = nowEpochMillis + leaseDurationMillis,
                updatedAtEpochMillis = nowEpochMillis)
            jobs[index] = renewed
            persist(jobs)
            renewed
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

    private fun persist(jobs: List<TelegramCloudUploadJob>) {
        val array = JSONArray()
        jobs.forEach { array.put(it.toJson()) }
        check(preferences.edit().putString(KEY_JOBS, array.toString()).commit()) {
            "Could not persist Telegram Cloud upload queue."
        }
    }

    private fun TelegramCloudUploadJob.toJson(): JSONObject = JSONObject().apply {
        put("jobId", jobId)
        put("accountId", accountId)
        put("channelId", channelId)
        put("opaqueFileName", opaqueFileName)
        put("stagingPath", stagingPath)
        put("expectedSizeBytes", expectedSizeBytes)
        put("messageId", messageId ?: JSONObject.NULL)
        put("uploadedBytes", uploadedBytes)
        put("state", state.name)
        put("lastError", lastError ?: JSONObject.NULL)
        put("leaseOwner", leaseOwner ?: JSONObject.NULL)
        put("leaseExpiresAtEpochMillis", leaseExpiresAtEpochMillis ?: JSONObject.NULL)
        put("catalogMetadataPath", catalogMetadataPath ?: JSONObject.NULL)
        put("remoteFileId", remoteFileId ?: JSONObject.NULL)
        put("remoteSizeBytes", remoteSizeBytes ?: JSONObject.NULL)
        put("uploadedAtEpochMillis", uploadedAtEpochMillis ?: JSONObject.NULL)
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
        messageId = if (isNull("messageId")) null else getLong("messageId"),
        uploadedBytes = getLong("uploadedBytes"),
        state = TelegramCloudUploadJobState.valueOf(getString("state")),
        lastError = if (isNull("lastError")) null else getString("lastError"),
        leaseOwner = if (!has("leaseOwner") || isNull("leaseOwner")) null else getString("leaseOwner"),
        leaseExpiresAtEpochMillis = if (!has("leaseExpiresAtEpochMillis") || isNull("leaseExpiresAtEpochMillis")) null else getLong("leaseExpiresAtEpochMillis"),
        catalogMetadataPath = if (!has("catalogMetadataPath") || isNull("catalogMetadataPath")) null else getString("catalogMetadataPath"),
        remoteFileId = if (!has("remoteFileId") || isNull("remoteFileId")) null else getString("remoteFileId"),
        remoteSizeBytes = if (!has("remoteSizeBytes") || isNull("remoteSizeBytes")) null else getLong("remoteSizeBytes"),
        uploadedAtEpochMillis = if (!has("uploadedAtEpochMillis") || isNull("uploadedAtEpochMillis")) null else getLong("uploadedAtEpochMillis"),
        createdAtEpochMillis = getLong("createdAtEpochMillis"),
        updatedAtEpochMillis = getLong("updatedAtEpochMillis")
    )

    private companion object {
        const val KEY_JOBS = "jobs_v1"
        const val DEFAULT_LEASE_MILLIS = 5 * 60 * 1000L
        val processLock = Any()
    }
}
