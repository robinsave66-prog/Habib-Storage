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
            runCatching {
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
            }.getOrDefault(false)
        }

    /** Corrupt-typed preference values must never crash a report path. */
    fun read(screenKey: String): String? = runCatching {
        preferences.getString(key(screenKey), null)?.takeIf { it.isNotBlank() }
    }.getOrNull()

    /**
     * Atomically read and clear inside the process-wide lock, so two
     * entries of the same screen can never both show the notice. The
     * notice is returned even when the clear commit fails (the caller
     * can then warn it may be shown again); it is never silently lost.
     */
    fun consumeNotice(screenKey: String): String? = synchronized(LOCK) {
        runCatching {
            val existing = read(screenKey) ?: return@runCatching null
            preferences.edit().remove(key(screenKey)).commit()
            existing
        }.getOrNull()
    }

    /** Remove one already-shown segment; false when absent or unsaved. */
    fun removeNotice(screenKey: String, notice: String): Boolean =
        synchronized(LOCK) {
            runCatching {
                val existing = read(screenKey) ?: return@runCatching false
                val remaining = removeNoticeSegmentText(existing, notice)
                    ?: return@runCatching false
                if (remaining.isBlank()) {
                    preferences.edit().remove(key(screenKey)).commit()
                } else {
                    preferences.edit().putString(key(screenKey), remaining).commit()
                }
            }.getOrDefault(false)
        }

    /**
     * Atomically replace one saved segment with its final report (or
     * append the final report when the base segment is absent), so a
     * corrupt-record base and its final report can never both survive
     * and duplicate. False when it could not be saved.
     */
    fun replaceNoticeSegment(screenKey: String, oldNotice: String, newNotice: String): Boolean =
        synchronized(LOCK) {
            runCatching {
                if (newNotice.isBlank()) return@runCatching false
                val existing = read(screenKey)
                val combined = replaceNoticeSegmentText(existing, oldNotice, newNotice)
                preferences.edit().putString(key(screenKey), combined).commit()
            }.getOrDefault(false)
        }

    fun clear(screenKey: String): Boolean = synchronized(LOCK) {
        runCatching { preferences.edit().remove(key(screenKey)).commit() }
            .getOrDefault(false)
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


/** Remaining text after removing [notice] as a whole segment; null if absent. */
internal fun removeNoticeSegmentText(existing: String, notice: String): String? = when {
    existing == notice -> ""
    existing.startsWith("$notice ") -> existing.removePrefix("$notice ")
    existing.endsWith(". $notice") -> existing.removeSuffix(" $notice")
    existing.contains(". $notice ") -> existing.replaceFirst(". $notice ", ". ")
    else -> null
}

/**
 * Tails the corrupt-record reporters append to their base sentence to
 * form the final report (PrivateVaultScreen.reportCorruptVaultRecord,
 * DeviceGallery.reportCorruptGalleryRecord). A same-label second
 * corrupt report must replace base+tail as one segment.
 */
private val CORRUPT_FINAL_REPORT_TAILS = listOf(
    "It could not be discarded. Restart the app, then try again.",
    "It was discarded. Gallery was refreshed.",
    "It was discarded."
)

/** [existing] with segment [oldNotice] replaced by [newNotice], de-duplicated. */
internal fun replaceNoticeSegmentText(
    existing: String?,
    oldNotice: String,
    newNotice: String
): String {
    if (existing.isNullOrBlank()) return newNotice
    if (oldNotice == newNotice) return existing
    // Second corrupt record with the same label/outcome: its base was
    // de-duplicated against the previous final report (which extends
    // the base), so that identical final report is already saved as a
    // whole segment. Removing only the base would leave its tail
    // ("It was discarded.") behind and appending the new final report
    // would duplicate those sentences; keep the one saved copy.
    if (newNotice.startsWith("$oldNotice ") &&
        VaultPendingUnlockNoticeStore.containsNoticeSegment(existing, newNotice)
    ) {
        return existing
    }
    // Same label, different outcome: the previous final report is the
    // base plus one of the corrupt-report tails below. Remove that
    // whole previous final, not just the base, so its stale tail
    // ("It was discarded.") cannot survive beside the new outcome.
    if (newNotice.startsWith("$oldNotice ")) {
        for (tail in CORRUPT_FINAL_REPORT_TAILS) {
            val withoutPreviousFinal =
                removeNoticeSegmentText(existing, "$oldNotice $tail")
            if (withoutPreviousFinal != null) {
                return when {
                    withoutPreviousFinal.isBlank() -> newNotice
                    VaultPendingUnlockNoticeStore.containsNoticeSegment(
                        withoutPreviousFinal, newNotice
                    ) -> withoutPreviousFinal
                    else -> "$withoutPreviousFinal $newNotice"
                }
            }
        }
    }
    val withoutOld = removeNoticeSegmentText(existing, oldNotice)
    return when {
        withoutOld == null ->
            if (VaultPendingUnlockNoticeStore.containsNoticeSegment(existing, newNotice)) {
                existing
            } else {
                "$existing $newNotice"
            }
        withoutOld.isBlank() -> newNotice
        VaultPendingUnlockNoticeStore.containsNoticeSegment(withoutOld, newNotice) ->
            withoutOld
        else -> "$withoutOld $newNotice"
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
        runCatching { editor.commit() }
    }

    fun token(pickerKind: String): String? = runCatching {
        preferences.getString("${key(pickerKind)}_token", null)?.takeIf { it.isNotBlank() }
    }.getOrNull()

    /** Kind captured at launch, only when [expectedToken] owns the evidence. */
    fun vaultKind(pickerKind: String, expectedToken: String?): String? = runCatching {
        if (expectedToken != null && token(pickerKind) == expectedToken) {
            preferences.getString("${key(pickerKind)}_vault_kind", null)
        } else null
    }.getOrNull()

    fun unlockGeneration(pickerKind: String, expectedToken: String?): Int? = runCatching {
        if (expectedToken != null && token(pickerKind) == expectedToken &&
            preferences.contains("${key(pickerKind)}_unlock_generation")
        ) {
            preferences.getInt("${key(pickerKind)}_unlock_generation", 0)
        } else null
    }.getOrNull()

    fun screenOffGeneration(pickerKind: String): Int? = runCatching {
        if (preferences.contains("${key(pickerKind)}_screen_off")) {
            preferences.getInt("${key(pickerKind)}_screen_off", 0)
        } else {
            null
        }
    }.getOrNull()

    /** Screen-off generation only when [expectedToken] owns the evidence. */
    fun screenOffGeneration(pickerKind: String, expectedToken: String?): Int? =
        if (expectedToken != null && token(pickerKind) == expectedToken) {
            screenOffGeneration(pickerKind)
        } else null

    fun startedAtElapsedRealtime(pickerKind: String): Long = runCatching {
        preferences.getLong("${key(pickerKind)}_started_at", 0L)
    }.getOrDefault(0L)

    fun clear(pickerKind: String) {
        runCatching {
            preferences.edit()
            .remove("${key(pickerKind)}_screen_off")
            .remove("${key(pickerKind)}_started_at")
            .remove("${key(pickerKind)}_token")
            .remove("${key(pickerKind)}_vault_kind")
                .remove("${key(pickerKind)}_unlock_generation")
                .commit()
        }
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
