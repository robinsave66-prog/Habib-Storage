package com.habib.storage

import android.content.Context
import java.security.MessageDigest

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
                    val combined = mergeNoticeText(existing, notice)
                    if (combined == existing) {
                        true
                    } else {
                        preferences.edit().putString(key(screenKey), combined).commit()
                    }
                }
            }.getOrDefault(false)
        }

    /** True when [token]'s outcome was already persisted/shown once. */
    fun hasReportedToken(screenKey: String, token: String?): Boolean =
        !token.isNullOrBlank() && reportedTokenHashes(screenKey).contains(tokenHash(token))

    /**
     * True when this exact report was already persisted/shown once,
     * including token-less reports (content tombstone, see
     * [appendNoticeOnce]): a stale token-less retry never resurrects
     * a consumed report.
     */
    fun hasReportedNotice(screenKey: String, token: String?, notice: String): Boolean =
        hasReportedToken(screenKey, effectiveNoticeToken(token, notice))

    /**
     * Idempotent token-scoped append: the segment and the reported-token
     * tombstone are written in ONE commit, so process death between the
     * notice append and the pending-record clear can never duplicate the
     * report — a later reconcile sees the tombstone and only clears the
     * record, even if its regenerated text would differ or the segment
     * was already consumed/shown. Consume/remove never delete tombstones
     * (bounded to the last [MAX_REPORTED_TOKENS]).
     */
    fun appendNoticeOnce(screenKey: String, token: String?, notice: String): Boolean =
        synchronized(LOCK) {
            runCatching {
                if (notice.isBlank()) {
                    false
                } else if (hasReportedNotice(screenKey, token, notice)) {
                    true
                } else {
                    // Token-less reports get a deterministic content
                    // tombstone in the same commit, so a stale retry
                    // after the segment was consumed cannot resurrect it.
                    val effectiveToken = effectiveNoticeToken(token, notice)
                    val existing = read(screenKey)
                    val combined = mergeNoticeText(existing, notice)
                    preferences.edit()
                        .putString(key(screenKey), combined)
                        .putString(
                            reportedKey(screenKey),
                            (reportedTokenHashes(screenKey) + tokenHash(effectiveToken))
                                .takeLast(MAX_REPORTED_TOKENS).joinToString("\n")
                        )
                        .commit()
                }
            }.getOrDefault(false)
        }

    /**
     * Atomically replace an interim segment with the final report and
     * record the token tombstone in the same commit (long verify paths
     * persist an interim outcome before verifying; death during verify
     * is reconciled, and the final report replaces the interim once).
     */
    fun replaceNoticeSegmentOnce(
        screenKey: String,
        token: String?,
        oldNotice: String,
        newNotice: String
    ): Boolean = synchronized(LOCK) {
        runCatching {
            if (newNotice.isBlank()) return@runCatching false
            if (hasReportedNotice(screenKey, token, newNotice)) {
                // Final already persisted once; drop any interim copy
                // from saved AND shown, but never orphan the final
                // report's tail by removing its interim/base prefix.
                val editor = preferences.edit()
                var changed = false
                read(screenKey)?.let { existing ->
                    val withoutOld =
                        removeInterimSegmentText(existing, oldNotice, newNotice)
                    if (withoutOld != null && withoutOld != existing) {
                        changed = true
                        if (withoutOld.isBlank()) editor.remove(key(screenKey))
                        else editor.putString(key(screenKey), withoutOld)
                    }
                }
                shownUnacknowledged(screenKey)?.let { shown ->
                    val withoutOld =
                        removeInterimSegmentText(shown, oldNotice, newNotice)
                    if (withoutOld != null && withoutOld != shown) {
                        changed = true
                        if (withoutOld.isBlank()) editor.remove(shownKey(screenKey))
                        else editor.putString(shownKey(screenKey), withoutOld)
                    }
                }
                if (changed) editor.commit() else true
            } else {
                val combined = replaceNoticeSegmentText(read(screenKey), oldNotice, newNotice)
                val editor = preferences.edit().putString(key(screenKey), combined)
                editor.putString(
                    reportedKey(screenKey),
                    (reportedTokenHashes(screenKey) +
                        tokenHash(effectiveNoticeToken(token, newNotice)))
                        .takeLast(MAX_REPORTED_TOKENS).joinToString("\n")
                )
                // The interim segment must not survive in the shown slot
                // (and its removal must not orphan a final tail there).
                shownUnacknowledged(screenKey)?.let { shown ->
                    removeInterimSegmentText(shown, oldNotice, newNotice)
                        ?.let { remaining ->
                            if (remaining.isBlank()) editor.remove(shownKey(screenKey))
                            else editor.putString(shownKey(screenKey), remaining)
                        }
                }
                editor.commit()
            }
        }.getOrDefault(false)
    }

    private fun reportedKey(screenKey: String): String = "reported_" + key(screenKey)
    private fun shownKey(screenKey: String): String = "shown_" + key(screenKey)

    private fun reportedTokenHashes(screenKey: String): List<String> = runCatching {
        preferences.getString(reportedKey(screenKey), null)
            ?.split("\n")?.filter { it.isNotBlank() }.orEmpty()
    }.getOrDefault(emptyList())

    /** Notice currently displayed but not yet acknowledged (durable). */
    fun shownUnacknowledged(screenKey: String): String? = runCatching {
        preferences.getString(shownKey(screenKey), null)?.takeIf { it.isNotBlank() }
    }.getOrNull()

    /** Record a segment as displayed-unacknowledged (same commit as caller removal via [removeNoticeForDisplay]). */
    fun markShownUnacknowledged(screenKey: String, notice: String): Boolean =
        synchronized(LOCK) {
            runCatching {
                if (notice.isBlank()) false else {
                    val existing = shownUnacknowledged(screenKey)
                    val combined = mergeNoticeText(existing, notice)
                    if (combined == existing) true else preferences.edit().putString(
                        shownKey(screenKey), combined
                    ).commit()
                }
            }.getOrDefault(false)
        }

    /**
     * Remove a segment because it is being displayed; keep it durable
     * until acknowledged/re-appended. A segment that is NOT in the
     * saved notice is never inserted into the shown slot (that would
     * resurrect an already-consumed report on the next re-append);
     * only the part actually removed from saved moves to shown.
     */
    fun removeNoticeForDisplay(screenKey: String, notice: String): Boolean =
        synchronized(LOCK) {
            runCatching {
                val shown = shownUnacknowledged(screenKey)
                val existing = read(screenKey)
                val removal = existing?.let { removeNoticeForDisplayText(it, notice) }
                if (removal == null) {
                    // Absent from saved: already shown (durable) or
                    // already consumed/acknowledged. Never resurrect.
                    return@runCatching shown != null &&
                        VaultPendingUnlockNoticeStore.containsNoticeSegment(shown, notice)
                }
                val (remaining, removed) = removal
                val editor = preferences.edit().putString(
                    shownKey(screenKey), mergeNoticeText(shown, removed)
                )
                if (remaining.isBlank()) editor.remove(key(screenKey))
                else editor.putString(key(screenKey), remaining)
                editor.commit()
            }.getOrDefault(false)
        }

    /** User left normally after seeing it: the shown notice is acknowledged. */
    fun acknowledgeShown(screenKey: String): Boolean = synchronized(LOCK) {
        runCatching { preferences.edit().remove(shownKey(screenKey)).commit() }
            .getOrDefault(false)
    }

    /**
     * Acknowledge, and if that commit fails persist a warning beside
     * the (still shown-unacknowledged) notice instead of failing
     * silently: it will be shown again, and the warning says why.
     */
    fun acknowledgeShownOrWarn(screenKey: String): Boolean {
        if (acknowledgeShown(screenKey)) return true
        val warning =
            "A previous outcome could not be marked as seen, so it may be shown again."
        // Warning append failure is never silent either: the shown
        // notice itself remains, and the warning joins it in the
        // shown slot so the next display carries both.
        if (!appendNotice(screenKey, warning)) {
            markShownUnacknowledged(screenKey, warning)
        }
        return false
    }

    /** Re-append, warning persistently (not silently) on failure. */
    fun reappendShownOrWarn(screenKey: String): Boolean {
        if (reappendShown(screenKey)) return true
        val warning = "A previous outcome could not be saved again after " +
            "it was shown, so it may be shown again."
        if (!appendNotice(screenKey, warning)) {
            markShownUnacknowledged(screenKey, warning)
        }
        return false
    }

    /**
     * Lock/screen-off/disposal: move the displayed-unacknowledged notice
     * back into the saved notice (one commit) so it shows again after
     * unlock instead of being lost with the in-memory message.
     */
    fun reappendShown(screenKey: String): Boolean = synchronized(LOCK) {
        runCatching {
            val shown = shownUnacknowledged(screenKey) ?: return@runCatching true
            val existing = read(screenKey)
            val combined = mergeNoticeText(existing, shown)
            preferences.edit()
                .putString(key(screenKey), combined)
                .remove(shownKey(screenKey))
                .commit()
        }.getOrDefault(false)
    }

    /** Corrupt-typed preference values must never crash a report path. */
    fun read(screenKey: String): String? = runCatching {
        preferences.getString(key(screenKey), null)?.takeIf { it.isNotBlank() }
    }.getOrNull()

    /**
     * Atomically read and clear inside the process-wide lock, so two
     * entries of the same screen can never both show the notice. When
     * the move commit fails the saved notice is kept and null is
     * returned, so it is shown on the next entry, never lost.
     */
    fun consumeNotice(screenKey: String): String? = synchronized(LOCK) {
        runCatching {
            val existing = read(screenKey) ?: return@runCatching null
            // Move (not delete) into the shown-unacknowledged slot in the
            // same commit: lock/dispose/process death before the user
            // acknowledges it re-appends/re-shows it instead of losing it.
            val shown = shownUnacknowledged(screenKey)
            val combinedShown = mergeNoticeText(shown, existing)
            val committed = preferences.edit()
                .remove(key(screenKey))
                .putString(shownKey(screenKey), combinedShown)
                .commit()
            // Commit failure: the saved notice is kept untouched and
            // NOT treated as consumed/shown now, so it shows on the
            // next entry instead of duplicating or vanishing.
            if (committed) existing else null
        }.getOrNull()
    }

    /** Shown-unacknowledged (after death/lock) plus any newly saved notice, de-duplicated. */
    fun consumeNoticeForDisplay(screenKey: String): String? {
        val shown = shownUnacknowledged(screenKey)
        val fresh = consumeNotice(screenKey)
        return when {
            shown == null -> fresh
            fresh == null -> shown
            else -> mergeNoticeText(shown, fresh)
        }?.takeIf { it.isNotBlank() }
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
                val editor = preferences.edit().putString(key(screenKey), combined)
                // The replaced segment must not survive in shown either.
                shownUnacknowledged(screenKey)?.let { shown ->
                    removeNoticeSegmentText(shown, oldNotice)?.let { remaining ->
                        if (remaining.isBlank()) editor.remove(shownKey(screenKey))
                        else editor.putString(shownKey(screenKey), remaining)
                    }
                }
                editor.commit()
            }.getOrDefault(false)
        }

    /** Label-scoped corrupt replace (see [replaceCorruptSegmentText]). */
    fun replaceCorruptNotice(
        screenKey: String,
        label: String,
        base: String,
        newNotice: String
    ): Boolean = synchronized(LOCK) {
        runCatching {
            if (newNotice.isBlank()) return@runCatching false
            val editor = preferences.edit().putString(
                key(screenKey),
                replaceCorruptSegmentText(read(screenKey), label, base, newNotice)
            )
            // Clear the same-label corrupt segment (and any identical
            // final) from the shown slot in the same commit, so a
            // lock/disposal re-append cannot resurrect the old outcome
            // beside the new saved final report.
            shownUnacknowledged(screenKey)?.let { shown ->
                val withoutCorrupt = removeCorruptSegmentText(shown, label, base)
                val cleaned = withoutCorrupt?.let {
                    removeNoticeSegmentText(it, newNotice) ?: it
                }
                if (cleaned != null && cleaned != shown) {
                    if (cleaned.isBlank()) editor.remove(shownKey(screenKey))
                    else editor.putString(shownKey(screenKey), cleaned)
                }
            }
            editor.commit()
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
        // Generous bound (~16 KB of hashes per key): a record whose clear
        // keeps failing must keep its tombstone across many intervening
        // reports, or reconcile would re-report it as new.
        const val MAX_REPORTED_TOKENS = 256

        /** Tombstones store hashes: tokens may embed URIs/identities. */
        internal fun tokenHash(token: String): String =
            MessageDigest.getInstance("SHA-256")
                .digest(token.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
    }
}



/** Sentences of a notice (reports are joined whole sentences). */
internal fun splitNoticeSentences(text: String): List<String> =
    text.split(Regex("(?<=[.!?])\\s+")).map { it.trim() }.filter { it.isNotEmpty() }

/**
 * [existing] plus only the sentences of [incoming] not already in it.
 * Partial overlap (shown "A. B." vs saved "A.") therefore never
 * duplicates the shared part, and a wholly-contained incoming text
 * returns [existing] unchanged. [existing] itself is kept verbatim.
 */
internal fun mergeNoticeText(existing: String?, incoming: String): String {
    if (existing.isNullOrBlank()) return incoming
    if (VaultPendingUnlockNoticeStore.containsNoticeSegment(existing, incoming)) {
        return existing
    }
    val existingSentences = splitNoticeSentences(existing).toSet()
    val missing = splitNoticeSentences(incoming)
        .filter { it !in existingSentences }
    return if (missing.isEmpty()) existing
    else existing + " " + missing.joinToString(" ")
}

/**
 * (remaining, removed) for display removal: exact segment first, else
 * the sentences of [notice] actually present in [existing]. Null when
 * none of it is present — the caller must not invent a shown copy.
 */
internal fun removeNoticeForDisplayText(
    existing: String,
    notice: String
): Pair<String, String>? {
    removeNoticeSegmentText(existing, notice)?.let { return it to notice }
    val existingSentences = splitNoticeSentences(existing).toMutableList()
    val removed = mutableListOf<String>()
    for (sentence in splitNoticeSentences(notice)) {
        if (existingSentences.remove(sentence)) removed += sentence
    }
    if (removed.isEmpty()) return null
    // Partial overlap: the caller displayed the WHOLE notice, so the
    // whole notice (including the part that was not in saved) moves
    // to the shown slot — the remainder stays durable for lock/
    // disposal re-append instead of being lost with the message.
    return existingSentences.joinToString(" ") to notice
}

/**
 * Deterministic tombstone token for a token-less outcome episode:
 * the same episode (same [parts]) de-duplicates, a later episode
 * with different evidence reports again.
 */
internal fun deterministicNoticeToken(prefix: String, vararg parts: String): String =
    prefix + ":" + PendingExpiredNoticeStore.tokenHash(parts.joinToString("|"))

/**
 * Tombstone token actually recorded for a report: the caller's token,
 * or a deterministic content token when the caller has none, so a
 * token-less stale retry de-duplicates exactly like a tokened one.
 */
internal fun effectiveNoticeToken(token: String?, notice: String): String =
    token?.takeIf { it.isNotBlank() }
        ?: deterministicNoticeToken("content", notice)

/**
 * Episode-stable token for an evidence-lost Vault import: selection
 * identity only — never the current time or screen-off generation,
 * which would mint a fresh token (and a duplicate report) on retry.
 */
internal fun evidenceLostImportToken(
    operationToken: String?,
    targetFolder: String,
    selectionUris: List<String>
): String = deterministicNoticeToken(
    "vault-import-evidence-lost",
    operationToken.orEmpty(), targetFolder,
    selectionUris.joinToString(",")
)

/** Warning persisted beside a corrupt base when its final form cannot save. */
internal const val CORRUPT_FINAL_UNSAVED_WARNING =
    "The final outcome could not be saved in final form, so this notice was kept and may be shown again."

/**
 * [existing] with the interim segment removed, or null when absent.
 * When the final report (which extends the interim/base text) is the
 * segment present, it is kept whole — removing only its prefix would
 * leave the final tail alone as a false standalone outcome.
 */
internal fun removeInterimSegmentText(
    existing: String,
    oldNotice: String,
    newNotice: String
): String? {
    if (oldNotice == newNotice) return null
    val withoutOld = removeNoticeSegmentText(existing, oldNotice) ?: return null
    if (VaultPendingUnlockNoticeStore.containsNoticeSegment(existing, newNotice) &&
        !VaultPendingUnlockNoticeStore.containsNoticeSegment(withoutOld, newNotice)
    ) {
        return null
    }
    return withoutOld
}

/** Per-segment tombstone token, stable regardless of segment order. */
internal fun noticeSegmentToken(token: String, segment: String): String =
    token + ":seg:" + PendingExpiredNoticeStore.tokenHash(segment)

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
    "It was discarded. Export again when ready.",
    "It could not be discarded. Restart the app, then export again.",
    "It was discarded."
)

/** One corrupt-record report shape for every screen: base + outcome tail. */
internal fun corruptRecordReport(
    base: String,
    cleared: Boolean,
    clearedTail: String = "It was discarded.",
    unclearedTail: String = "It could not be discarded. Restart the app, then try again."
): String = "$base ${if (cleared) clearedTail else unclearedTail}"

/**
 * Base sentences a corrupt report for [label] can start with. The
 * label — not a caller-supplied base that might be shared or wrong —
 * scopes removal, so another label's segment is never deleted. A
 * [base] that itself names the label is also a candidate (Installed
 * export wording).
 */
private fun corruptBaseCandidates(label: String, base: String): List<String> =
    listOfNotNull(
        "A previous $label could not be verified; check the file(s) before retrying.",
        "A previous $label could not be verified. Check Vault before retrying.",
        base.takeIf { it.contains(label, ignoreCase = true) }
    ).distinct()

/**
 * [existing] with the same-label corrupt segment (base plus any known
 * tail) removed whole; null when no such segment is present. Other
 * labels' segments are untouched.
 */
/** Sentence shapes a corrupt final-report tail can take, known or older wording. */
private fun isCorruptTailSentence(sentence: String): Boolean =
    CORRUPT_FINAL_REPORT_TAILS.any { tail ->
        sentence in splitNoticeSentences(tail)
    } || sentence.startsWith("It was ") || sentence.startsWith("It could ") ||
        sentence.startsWith("It has ") || sentence.startsWith("Restart ") ||
        sentence.startsWith("Check ") || sentence.startsWith("Try again") ||
        sentence.startsWith("Please ") || sentence.startsWith("Export again") ||
        sentence.startsWith("Gallery was refreshed")

internal fun removeCorruptSegmentText(
    existing: String,
    label: String,
    base: String
): String? {
    for (candidate in corruptBaseCandidates(label, base)) {
        for (tail in CORRUPT_FINAL_REPORT_TAILS.sortedByDescending { it.length }) {
            removeNoticeSegmentText(existing, "$candidate $tail")
                ?.let { return it }
        }
        // Unknown/older tail wording: label-scoped sentence removal —
        // the base sentences for THIS label plus the tail sentences
        // that follow them go together, so a shown corrupt segment
        // can never resurrect its tail beside the new final report.
        // Other labels' segments (and any non-tail sentence) survive.
        val sentences = splitNoticeSentences(existing)
        val candidateSentences = splitNoticeSentences(candidate)
        val start = (0..sentences.size - candidateSentences.size).firstOrNull { index ->
            sentences.subList(index, index + candidateSentences.size) ==
                candidateSentences
        } ?: continue
        var end = start + candidateSentences.size
        while (end < sentences.size && isCorruptTailSentence(sentences[end])) {
            end++
        }
        return (sentences.take(start) + sentences.drop(end))
            .joinToString(" ")
    }
    return null
}

/**
 * Label-scoped corrupt replace: remove the previous corrupt segment
 * for [label] whole (its base sentence plus any following corrupt
 * tail sentences), then append [newNotice]. A same-label second
 * corrupt report can therefore never leave a stale tail beside the
 * new outcome, whatever tail wording the previous report used from
 * the known set, and another label's segment survives untouched.
 */
internal fun replaceCorruptSegmentText(
    existing: String?,
    label: String,
    base: String,
    newNotice: String
): String {
    if (existing.isNullOrBlank()) return newNotice
    if (VaultPendingUnlockNoticeStore.containsNoticeSegment(existing, newNotice) &&
        newNotice.startsWith(base)
    ) {
        // Identical final already saved; still drop a bare duplicate
        // base, but only when the final itself survives the removal
        // (removing the base prefix of the final would orphan its tail).
        val withoutBase = removeNoticeSegmentText(existing, base)
            ?.takeIf {
                VaultPendingUnlockNoticeStore.containsNoticeSegment(it, newNotice)
            }
        return withoutBase ?: existing
    }
    val cleaned = removeCorruptSegmentText(existing, label, base) ?: existing
    return when {
        cleaned.isBlank() -> newNotice
        VaultPendingUnlockNoticeStore.containsNoticeSegment(cleaned, newNotice) ->
            cleaned
        else -> mergeNoticeText(cleaned, newNotice)
    }
}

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
                    else -> mergeNoticeText(withoutPreviousFinal, newNotice)
                }
            }
        }
    }
    val withoutOld = removeNoticeSegmentText(existing, oldNotice)
    return when {
        withoutOld == null ->
            mergeNoticeText(existing, newNotice)
        withoutOld.isBlank() -> newNotice
        else -> mergeNoticeText(withoutOld, newNotice)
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

    /** Clear evidence only when [expectedToken] still owns it. */
    fun clearIfToken(pickerKind: String, expectedToken: String?): Boolean {
        if (expectedToken.isNullOrBlank() || token(pickerKind) != expectedToken) {
            return false
        }
        clear(pickerKind)
        return token(pickerKind) == null
    }

    /** Started-at only when [expectedToken] owns the evidence; 0 = unknown. */
    fun startedAtElapsedRealtime(pickerKind: String, expectedToken: String?): Long =
        if (expectedToken != null && token(pickerKind) == expectedToken) {
            startedAtElapsedRealtime(pickerKind)
        } else 0L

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
