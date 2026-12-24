package com.habib.storage

import android.content.Context
import android.net.Uri
import android.os.SystemClock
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
    val newName: String? = null,
    // awaiting_callback -> executing -> copy_done_awaiting_removal (Move only).
    // The record is cleared only after the verified outcome is reported, so
    // process death mid-operation can be reconciled truthfully on return.
    val phase: String = PHASE_AWAITING_CALLBACK,
    val treeUri: String? = null,
    val targetUri: String? = null,
    // When execution actually started (elapsedRealtime); the executing
    // lease is measured from here, not from picker launch. 0 = legacy.
    val executingStartedAtElapsedRealtime: Long = 0L
) {
    companion object {
        const val PHASE_AWAITING_CALLBACK = "awaiting_callback"
        const val PHASE_EXECUTING = "executing"
        const val PHASE_COPY_DONE_AWAITING_REMOVAL = "copy_done_awaiting_removal"
    }
}

/** Tokens executing in THIS process; reconciliation must not touch them. */
internal object GalleryActivePendingTokens {
    private val active = java.util.Collections.synchronizedSet(mutableSetOf<String>())
    fun mark(token: String) { active.add(token) }
    fun unmark(token: String) { active.remove(token) }
    fun isActive(token: String): Boolean = token in active
}

internal class GalleryPendingOperationStore(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences(
        "device_gallery_pending_operation_v1",
        Context.MODE_PRIVATE
    )

    fun save(operation: GalleryPendingOperation): Unit = synchronized(LOCK) {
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
            put("phase", operation.phase)
            put("treeUri", operation.treeUri ?: JSONObject.NULL)
            put("targetUri", operation.targetUri ?: JSONObject.NULL)
            put("executingStartedAt", operation.executingStartedAtElapsedRealtime)
        }
        // Backstop: only an empty slot or the same operation+token (phase
        // updates) may be written; a different or corrupt record is never
        // silently overwritten.
        val existing = readAny()
        check(
            (existing == null && !hasCorruptRecord()) ||
                (existing?.operation == operation.operation &&
                    existing.token == operation.token)
        ) {
            "A previous Gallery operation is still pending and was not overwritten."
        }
        check(preferences.edit().putString(KEY_PENDING, payload.toString()).commit()) {
            "Could not preserve the pending Gallery operation."
        }
    }

    /** Any persisted pending operation, for orphan reconciliation on entry. */
    fun readAny(): GalleryPendingOperation? {
        val encoded = preferences.getString(KEY_PENDING, null) ?: return null
        val payload = runCatching { JSONObject(encoded) }.getOrNull() ?: return null
        val token = payload.optString("token").takeIf { it.isNotBlank() }
            ?: LEGACY_TOKEN
        return read(payload.optString("operation"), token)
    }

    fun read(expectedOperation: String, expectedToken: String?): GalleryPendingOperation? {
        if (expectedOperation !in setOf("rename", "folder") || expectedToken.isNullOrBlank()) return null
        val encoded = preferences.getString(KEY_PENDING, null) ?: return null
        return runCatching {
            val payload = JSONObject(encoded)
            val storedToken = payload.optString("token")
            if (payload.optString("operation") != expectedOperation ||
                (storedToken != expectedToken &&
                    !(storedToken.isBlank() && expectedToken == LEGACY_TOKEN))
            ) return null
            val action = payload.optString("action").takeIf { it.isNotBlank() && it != "null" }
            val newName = payload.optString("newName").takeIf { it.isNotBlank() && it != "null" }
            // Re-validate on read: a corrupt/legacy record must not drive a
            // copy with an unknown action or a rename with no name.
            if (payload.getLong("startedAt") <= 0L ||
                (expectedOperation == "folder" && action !in setOf("Copy", "Move")) ||
                (expectedOperation == "rename" && newName.isNullOrBlank())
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
                action = action,
                newName = newName,
                // Unknown phase is corrupt, not "not started": fail closed
                // so reconciliation reports it instead of misreporting.
                // Legacy records predate phase: they were awaiting
                // their callback, so migrate instead of discarding.
                phase = payload.optString("phase").takeIf {
                    it in setOf(
                        GalleryPendingOperation.PHASE_AWAITING_CALLBACK,
                        GalleryPendingOperation.PHASE_EXECUTING,
                        GalleryPendingOperation.PHASE_COPY_DONE_AWAITING_REMOVAL
                    )
                } ?: if (!payload.has("phase") || payload.isNull("phase")) {
                    GalleryPendingOperation.PHASE_AWAITING_CALLBACK
                } else return null,
                treeUri = payload.optString("treeUri").takeIf { it.isNotBlank() && it != "null" },
                targetUri = payload.optString("targetUri").takeIf { it.isNotBlank() && it != "null" },
                executingStartedAtElapsedRealtime =
                    payload.optLong("executingStartedAt", 0L).coerceAtLeast(0L)
            )
        }.getOrNull()
    }

    fun updatePhase(
        expectedOperation: String,
        expectedToken: String,
        phase: String,
        treeUri: String? = null,
        targetUri: String? = null
    ): Boolean = synchronized(LOCK) {
        val current = read(expectedOperation, expectedToken)
            ?: return@synchronized false
        runCatching {
            save(current.copy(
                phase = phase,
                treeUri = treeUri ?: current.treeUri,
                targetUri = targetUri ?: current.targetUri,
                // Stamp execution start once; later executing updates
                // (e.g. destination persisted) must not extend the lease.
                executingStartedAtElapsedRealtime =
                    if (phase == GalleryPendingOperation.PHASE_EXECUTING &&
                        current.executingStartedAtElapsedRealtime <= 0L
                    ) {
                        SystemClock.elapsedRealtime()
                    } else {
                        current.executingStartedAtElapsedRealtime
                    }
            ))
            true
        }.getOrDefault(false)
    }

    fun clear(expectedOperation: String, expectedToken: String): Boolean =
        synchronized(LOCK) { clearLocked(expectedOperation, expectedToken) }

    private fun clearLocked(expectedOperation: String, expectedToken: String): Boolean {
        // Token-matched clear also removes a corrupt record with that token,
        // so it cannot wedge every later operation.
        val encoded = preferences.getString(KEY_PENDING, null) ?: return false
        val payload = runCatching { JSONObject(encoded) }.getOrNull() ?: return false
        val storedToken = payload.optString("token")
        if (payload.optString("operation") != expectedOperation ||
            (storedToken != expectedToken &&
                !(storedToken.isBlank() && expectedToken == LEGACY_TOKEN))
        ) return false
        return preferences.edit().remove(KEY_PENDING).commit()
    }

    fun tryClaimReconcile(token: String): Boolean =
        PendingReconcileClaims.tryClaim("gallery-operation", token)

    fun releaseReconcileClaim(token: String) =
        PendingReconcileClaims.release("gallery-operation", token)

    /** Raw record present but unreadable/invalid — distinct from absent. */
    fun hasCorruptRecord(): Boolean =
        preferences.getString(KEY_PENDING, null) != null && readAny() == null

    /** Remove a corrupt record so it cannot wedge later operations. */
    fun clearCorruptRecord(): Boolean = synchronized(LOCK) {
        if (!hasCorruptRecord()) false
        else preferences.edit().remove(KEY_PENDING).commit()
    }

    companion object {
        private const val KEY_PENDING = "pending_operation"
        internal const val LEGACY_TOKEN = "legacy-gallery-operation"
        // Process-wide: store instances are created per call site, so an
        // instance lock would not serialize anything.
        private val LOCK = Any()
    }
}
