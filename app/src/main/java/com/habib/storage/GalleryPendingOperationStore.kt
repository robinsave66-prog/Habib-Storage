package com.habib.storage

import android.content.Context
import android.net.Uri
import org.json.JSONObject

internal data class GalleryPendingOperation(
    val operation: String,
    val token: String,
    val startedAtElapsedRealtime: Long,
    val screenOffGeneration: Int,
    val mediaUri: Uri,
    val mediaId: Long,
    val mediaName: String,
    val album: String,
    val sizeBytes: Long,
    val dateAdded: Long,
    val isVideo: Boolean,
    val isAudio: Boolean,
    val isTrashed: Boolean,
    val durationMs: Long?,
    val action: String? = null,
    val newName: String? = null
)

internal class GalleryPendingOperationStore(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences(
        "device_gallery_pending_operation_v1",
        Context.MODE_PRIVATE
    )

    fun save(operation: GalleryPendingOperation) {
        require(operation.operation in setOf("rename", "folder"))
        require(operation.token.isNotBlank())
        require(operation.startedAtElapsedRealtime > 0L)
        require(
            (operation.operation == "rename" && !operation.newName.isNullOrBlank()) ||
                (operation.operation == "folder" && operation.action in setOf("Copy", "Move"))
        )
        val payload = JSONObject().apply {
            put("operation", operation.operation)
            put("token", operation.token)
            put("startedAt", operation.startedAtElapsedRealtime)
            put("screenOffGeneration", operation.screenOffGeneration)
            put("mediaUri", operation.mediaUri.toString())
            put("mediaId", operation.mediaId)
            put("mediaName", operation.mediaName)
            put("album", operation.album)
            put("sizeBytes", operation.sizeBytes)
            put("dateAdded", operation.dateAdded)
            put("isVideo", operation.isVideo)
            put("isAudio", operation.isAudio)
            put("isTrashed", operation.isTrashed)
            put("durationMs", operation.durationMs ?: JSONObject.NULL)
            put("action", operation.action ?: JSONObject.NULL)
            put("newName", operation.newName ?: JSONObject.NULL)
        }
        check(preferences.edit().putString(KEY_PENDING, payload.toString()).commit()) {
            "Could not preserve the pending Gallery operation."
        }
    }

    fun read(expectedOperation: String, expectedToken: String?): GalleryPendingOperation? {
        if (expectedOperation !in setOf("rename", "folder") || expectedToken.isNullOrBlank()) return null
        val encoded = preferences.getString(KEY_PENDING, null) ?: return null
        return runCatching {
            val payload = JSONObject(encoded)
            if (payload.optString("operation") != expectedOperation ||
                payload.optString("token") != expectedToken
            ) return null
            GalleryPendingOperation(
                operation = expectedOperation,
                token = expectedToken,
                startedAtElapsedRealtime = payload.getLong("startedAt"),
                screenOffGeneration = payload.getInt("screenOffGeneration"),
                mediaUri = Uri.parse(payload.getString("mediaUri")),
                mediaId = payload.getLong("mediaId"),
                mediaName = payload.getString("mediaName"),
                album = payload.optString("album"),
                sizeBytes = payload.optLong("sizeBytes"),
                dateAdded = payload.optLong("dateAdded"),
                isVideo = payload.optBoolean("isVideo"),
                isAudio = payload.optBoolean("isAudio"),
                isTrashed = payload.optBoolean("isTrashed"),
                durationMs = if (payload.isNull("durationMs")) null else payload.optLong("durationMs"),
                action = payload.optString("action").takeIf { it.isNotBlank() && it != "null" },
                newName = payload.optString("newName").takeIf { it.isNotBlank() && it != "null" }
            )
        }.getOrNull()
    }

    fun clear(expectedOperation: String, expectedToken: String): Boolean {
        val current = read(expectedOperation, expectedToken) ?: return false
        check(current.token == expectedToken)
        return preferences.edit().remove(KEY_PENDING).commit()
    }

    companion object {
        private const val KEY_PENDING = "pending_operation"
    }
}
