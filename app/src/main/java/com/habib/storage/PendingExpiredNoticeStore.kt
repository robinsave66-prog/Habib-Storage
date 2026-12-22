package com.habib.storage

import android.content.Context

/**
 * App-level (non-Vault) expired/orphan notices, keyed by screen/kind.
 *
 * An expired picker or orphaned pending operation may finish while its
 * screen is disposed or the app is locked. The outcome is appended here
 * BEFORE the pending record is cleared, then shown exactly once when the
 * owning screen is next entered (after App unlock) and cleared atomically.
 * Append de-duplicates on the same sentence boundary as the Vault unlock
 * notice store, so a repeated reconciliation never duplicates a report
 * and a distinct report is never swallowed as words inside a sentence.
 */
internal class PendingExpiredNoticeStore(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences(
        "pending_expired_notice_v1", Context.MODE_PRIVATE
    )

    private fun key(screenKey: String): String {
        require(screenKey.isNotBlank())
        return "notice_" + screenKey.lowercase().replace(Regex("[^a-z0-9_-]"), "_")
    }

    /** Append without overwriting; false when it could not be saved. */
    fun appendNotice(screenKey: String, notice: String): Boolean =
        synchronized(LOCK) {
            if (notice.isBlank()) {
                false
            } else {
                val existing = read(screenKey)
                if (existing != null &&
                    VaultPendingUnlockNoticeStore.containsNoticeSegment(existing, notice)
                ) {
                    true
                } else {
                    val combined = listOfNotNull(existing, notice).joinToString(" ")
                    preferences.edit().putString(key(screenKey), combined).commit()
                }
            }
        }

    fun read(screenKey: String): String? =
        preferences.getString(key(screenKey), null)?.takeIf { it.isNotBlank() }

    /**
     * Atomically read and clear inside the process-wide lock, so two
     * entries of the same screen can never both show the notice. The
     * notice is returned even when the clear commit fails (the caller
     * can then warn it may be shown again); it is never silently lost.
     */
    fun consumeNotice(screenKey: String): String? = synchronized(LOCK) {
        val existing = read(screenKey) ?: return@synchronized null
        preferences.edit().remove(key(screenKey)).commit()
        existing
    }

    /** Remove one already-shown segment; false when absent or unsaved. */
    fun removeNotice(screenKey: String, notice: String): Boolean =
        synchronized(LOCK) {
            val existing = read(screenKey) ?: return@synchronized false
            val remaining = when {
                existing == notice -> null
                existing.startsWith("$notice ") -> existing.removePrefix("$notice ")
                existing.endsWith(". $notice") -> existing.removeSuffix(" $notice")
                existing.contains(". $notice ") ->
                    existing.replaceFirst(". $notice ", ". ")
                else -> return@synchronized false
            }
            if (remaining.isNullOrBlank()) {
                preferences.edit().remove(key(screenKey)).commit()
            } else {
                preferences.edit().putString(key(screenKey), remaining).commit()
            }
        }

    fun clear(screenKey: String): Boolean = synchronized(LOCK) {
        preferences.edit().remove(key(screenKey)).commit()
    }

    companion object {
        // Process-wide: instances are created per call site.
        private val LOCK = Any()

        const val KEY_GALLERY = "gallery"
        const val KEY_TELEGRAM_UPLOAD = "telegram-upload"
        const val KEY_DOWNLOAD_LOCATION = "download-location"
        const val KEY_INSTALLED_EXPORT = "installed-export"
        const val KEY_DEVICE_FOLDER = "device-folder"
        const val KEY_PRIVATE_VAULT = "private-vault"
    }
}

/**
 * Persisted launch evidence (screen-off generation + start) for pickers
 * whose screens keep it only in `remember` state. After process death the
 * in-memory generation resets to the current value and a screen-off cause
 * would be misreported as a timeout; the persisted generation survives.
 */
internal class PendingPickerLaunchEvidenceStore(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences(
        "pending_picker_launch_evidence_v1", Context.MODE_PRIVATE
    )

    private fun key(pickerKind: String): String =
        pickerKind.lowercase().replace(Regex("[^a-z0-9_-]"), "_")

    fun save(
        pickerKind: String,
        screenOffGeneration: Int,
        startedAtElapsedRealtime: Long,
        token: String? = null,
        vaultKind: String? = null,
        unlockGeneration: Int? = null
    ) {
        val editor = preferences.edit()
            .putInt("${key(pickerKind)}_screen_off", screenOffGeneration)
            .putLong("${key(pickerKind)}_started_at", startedAtElapsedRealtime)
        if (token != null) editor.putString("${key(pickerKind)}_token", token)
        else editor.remove("${key(pickerKind)}_token")
        if (vaultKind != null) editor.putString("${key(pickerKind)}_vault_kind", vaultKind)
        else editor.remove("${key(pickerKind)}_vault_kind")
        if (unlockGeneration != null) {
            editor.putInt("${key(pickerKind)}_unlock_generation", unlockGeneration)
        } else editor.remove("${key(pickerKind)}_unlock_generation")
        editor.commit()
    }

    fun token(pickerKind: String): String? =
        preferences.getString("${key(pickerKind)}_token", null)?.takeIf { it.isNotBlank() }

    /** Kind captured at launch, only when [expectedToken] owns the evidence. */
    fun vaultKind(pickerKind: String, expectedToken: String?): String? =
        if (expectedToken != null && token(pickerKind) == expectedToken) {
            preferences.getString("${key(pickerKind)}_vault_kind", null)
        } else null

    fun unlockGeneration(pickerKind: String, expectedToken: String?): Int? =
        if (expectedToken != null && token(pickerKind) == expectedToken &&
            preferences.contains("${key(pickerKind)}_unlock_generation")
        ) {
            preferences.getInt("${key(pickerKind)}_unlock_generation", 0)
        } else null

    fun screenOffGeneration(pickerKind: String): Int? =
        if (preferences.contains("${key(pickerKind)}_screen_off")) {
            preferences.getInt("${key(pickerKind)}_screen_off", 0)
        } else {
            null
        }

    fun startedAtElapsedRealtime(pickerKind: String): Long =
        preferences.getLong("${key(pickerKind)}_started_at", 0L)

    fun clear(pickerKind: String) {
        preferences.edit()
            .remove("${key(pickerKind)}_screen_off")
            .remove("${key(pickerKind)}_started_at")
            .remove("${key(pickerKind)}_token")
            .remove("${key(pickerKind)}_vault_kind")
            .remove("${key(pickerKind)}_unlock_generation")
            .commit()
    }
}

/**
 * Process-wide reconcile claims, one per pending store. Two paths (screen
 * entry and a launch guard, or a rotation re-entry) can both see the same
 * orphan; only the claim holder verifies/reports it, the other path is
 * told it is already being verified instead of duplicating the report or
 * falsely blocking on a half-cleared record. Callers re-read the record
 * after claiming and release the claim in a finally block.
 */
internal object PendingReconcileClaims {
    // One claim per STORE (not per token): each store holds a single
    // pending record, so a second token for the same store is a
    // replacement that must wait for the current reporter to finish.
    private val claimed = mutableMapOf<String, String>()

    @Synchronized
    fun tryClaim(storeKey: String, recordToken: String): Boolean {
        if (storeKey in claimed) return false
        claimed[storeKey] = recordToken
        return true
    }

    @Synchronized
    fun release(storeKey: String, recordToken: String) {
        if (claimed[storeKey] == recordToken) claimed.remove(storeKey)
    }

    @Synchronized
    fun isClaimed(storeKey: String, recordToken: String): Boolean =
        claimed[storeKey] == recordToken
}
