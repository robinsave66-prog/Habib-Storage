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

    @Synchronized
    fun getAll(): List<TelegramCloudUploadJob> {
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

    @Synchronized
    fun get(jobId: String): TelegramCloudUploadJob? =
        getAll().firstOrNull { it.jobId == jobId }

    @Synchronized
    fun save(job: TelegramCloudUploadJob) {
        validateStagingPath(job.stagingPath)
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

    @Synchronized
    fun remove(jobId: String): Boolean {
        val jobs = getAll().toMutableList()
        val removed = jobs.removeAll { it.jobId == jobId }
        if (removed) persist(jobs)
        return removed
    }

    private fun validateStagingPath(path: String) {
        val candidate = File(path).canonicalFile
        val prefix = stagingDirectory.path + File.separator
        require(candidate.path.startsWith(prefix) &&
            candidate.name.matches(Regex("^[a-f0-9-]{16,80}\\.hsv$"))) {
            "Upload queue accepts only opaque encrypted files inside private Cloud staging."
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
        createdAtEpochMillis = getLong("createdAtEpochMillis"),
        updatedAtEpochMillis = getLong("updatedAtEpochMillis")
    )

    private companion object {
        const val KEY_JOBS = "jobs_v1"
    }
}
