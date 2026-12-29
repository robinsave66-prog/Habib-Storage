package com.habib.storage
import android.Manifest
import android.net.Uri
import android.content.Intent
import android.content.pm.PackageManager
import android.app.Activity
import android.content.ContentUris
import android.os.Build
import android.provider.DocumentsContract
import android.provider.MediaStore
import androidx.activity.result.IntentSenderRequest
import androidx.activity.compose.BackHandler
import android.widget.MediaController
import android.widget.VideoView
import android.graphics.Bitmap
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.view.ViewGroup
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Backup
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Photo
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.core.content.ContextCompat
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.draw.clip
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.viewinterop.AndroidView
import androidx.documentfile.provider.DocumentFile
import coil.compose.AsyncImage
import coil.imageLoader
import coil.memory.MemoryCache
import coil.request.ImageRequest
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Observer
import androidx.lifecycle.lifecycleScope
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.habib.storage.cloud.AndroidVaultImportServiceFactory
import com.habib.storage.cloud.TelegramCloudGallerySessionHolder
import com.habib.storage.cloud.CloudDownloadLocationRepository
import com.habib.storage.cloud.BackupSettingsRepository
import com.habib.storage.cloud.VaultCloudBackupCredentialStore
import com.habib.storage.cloud.VaultCloudBackupScheduler
import com.habib.storage.cloud.CloudAccount
import com.habib.storage.cloud.SharedPreferencesCloudAccountRepository
import com.habib.storage.cloud.VaultDestinationSection
import com.habib.storage.cloud.buildVaultDestinationSections
import com.habib.storage.telegram.TelegramVaultChannelCandidate
import com.habib.storage.telegram.TelegramVaultRecoveryState
import com.habib.storage.telegram.TelegramVaultRecoveryStateStore
import com.habib.storage.vault.VaultCatalog
import com.habib.storage.vault.VaultCatalogFile
import com.habib.storage.vault.VaultCatalogMutations
import com.habib.storage.vault.VaultKind
import com.habib.storage.vault.LocalVaultBackupConfiguration
import com.habib.storage.vault.LocalVaultBackupLocationPolicy
import com.habib.storage.vault.LocalVaultBackupScheduler
import com.habib.storage.vault.LocalVaultBackupStatus
import com.habib.storage.vault.LocalVaultIncrementalBackupStore
import com.habib.storage.vault.VaultImportPendingStore
import com.habib.storage.vault.VaultImportPendingOperation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// Avoid several large encrypted images being decrypted at once while the user scrolls.
private val vaultThumbnailSemaphore = Semaphore(permits = 2)

/** Small in-memory bitmap caches; decrypted source files remain in the bounded app-private disk cache. */
private class VaultPreviewBitmapMemoryCache(maxBytes: Int) :
    android.util.LruCache<String, Bitmap>(maxBytes) {
    override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount.coerceAtLeast(1)

    fun clearKind(kind: VaultKind) {
        val prefix = "vault-preview-${kind.name.lowercase()}-"
        snapshot().keys.filter { it.startsWith(prefix) }.forEach { key -> remove(key) }
    }

    fun clearOtherKind(keep: VaultKind) {
        val other = if (keep == VaultKind.ORIGINAL) VaultKind.FAKE else VaultKind.ORIGINAL
        clearKind(other)
    }

    fun remove(kind: VaultKind, fileId: String) {
        remove("vault-preview-${kind.name.lowercase()}-$fileId")
    }

    fun key(kind: VaultKind, fileId: String): String =
        "vault-preview-${kind.name.lowercase()}-$fileId"
}

private class VaultImportDeadlineExceededException : IllegalStateException(
    "The Vault import expired or was interrupted, including time spent in Gallery."
)


internal enum class VaultPickerExpiryCause { SCREEN_OFF, TIMEOUT, PROCESS_DEATH, UNKNOWN }

internal fun PickerExpiryCause.toVaultPickerExpiryCause(): VaultPickerExpiryCause = when (this) {
    PickerExpiryCause.SCREEN_OFF -> VaultPickerExpiryCause.SCREEN_OFF
    PickerExpiryCause.TIMEOUT -> VaultPickerExpiryCause.TIMEOUT
    PickerExpiryCause.PROCESS_DEATH -> VaultPickerExpiryCause.PROCESS_DEATH
    PickerExpiryCause.UNKNOWN -> VaultPickerExpiryCause.UNKNOWN
}

internal fun shouldLockVaultForExpiredPermissionCallback(
    unlockGenerationAtStart: Int,
    currentUnlockGeneration: Int
): Boolean = currentUnlockGeneration <= unlockGenerationAtStart

/** Gallery-import tokens launched by THIS process; absence after a
 * restore means the previous process died with the picker open. */
internal object VaultGalleryImportProcessKnowledge {
    @Volatile var knownOperationToken: String? = null
}

/** Delete-confirmation token stamped by THIS process (rotation keeps
 * it, process death loses it) so rotation is never misreported. */
internal object VaultDeleteConfirmationProcessKnowledge {
    @Volatile var knownToken: String? = null
}

internal class VaultUnlockGenerationStore(context: android.content.Context) {
    private val preferences = context.applicationContext.getSharedPreferences(
        "vault_unlock_generation_v1", android.content.Context.MODE_PRIVATE
    )

    fun current(): Int = preferences.getInt("generation", 0)

    @Synchronized
    fun advance(): Int {
        val next = if (current() == Int.MAX_VALUE) 1 else current() + 1
        check(preferences.edit().putInt("generation", next).commit()) {
            "Could not persist the Vault unlock generation."
        }
        return next
    }
}


internal data class VaultPendingPermissionResult(
    val operation: String,
    val token: String,
    val startedAtElapsedRealtime: Long,
    val screenOffGeneration: Int,
    val fileId: String? = null,
    val sourceUris: List<Uri> = emptyList(),
    val importedCount: Int = 0,
    val unsupportedCount: Int = 0,
    val unlockGenerationAtStart: Int = 0,
    val vaultKind: VaultKind = VaultKind.ORIGINAL,
    val vaultKindKnown: Boolean = true,
    // Outcome already reported to the user but the record could not be
    // cleared; orphan reconciliation must not report it a second time.
    val reported: Boolean = false,
    // permission -> executing -> copy_done. Legacy records without a
    // phase were permission dialogs and migrate to "permission"; an
    // unknown phase is corrupt. copy_done carries the exported Uri so
    // an orphan can be reported truthfully without auto-delete/retry.
    val phase: String = PHASE_PERMISSION,
    val exportedUri: String? = null
) {
    companion object {
        const val PHASE_PERMISSION = "permission"
        const val PHASE_EXECUTING = "executing"
        const val PHASE_COPY_DONE = "copy_done"
    }
}

/** Copy/move executions running in THIS process; orphans exclude them. */
internal object VaultExecutionProcessKnowledge {
    private val active = java.util.Collections.synchronizedSet(mutableSetOf<String>())
    fun mark(token: String) { active.add(token) }
    fun unmark(token: String) { active.remove(token) }
    fun isActive(token: String): Boolean = token in active
}

/** Full orphan report plus exact notice segments persisted for it. */
internal data class VaultOrphanReport(
    val cleared: Boolean,
    val full: String,
    val segments: List<String>
)

internal class VaultPendingUnlockNoticeStore(context: android.content.Context) {
    private val preferences = context.applicationContext.getSharedPreferences(
        "vault_pending_unlock_notice_v1", android.content.Context.MODE_PRIVATE
    )

    private fun key(vaultKind: VaultKind): String = "notice_${vaultKind.name.lowercase()}"

    fun save(notice: String, vaultKind: VaultKind): Unit = synchronized(LOCK) {
        require(notice.isNotBlank())
        check(preferences.edit().putString(key(vaultKind), notice).commit()) {
            "Could not preserve the expired Vault permission message."
        }
    }

    fun read(vaultKind: VaultKind): String? = runCatching {
        val scoped = preferences.getString(key(vaultKind), null)?.takeIf { it.isNotBlank() }
        if (scoped != null || vaultKind != VaultKind.ORIGINAL) {
            scoped
        } else {
            // Migrate notices saved by earlier app versions to the Original Vault only.
            preferences.getString("notice", null)?.takeIf { it.isNotBlank() }
        }
    }.getOrNull()

    fun clear(vaultKind: VaultKind): Boolean = synchronized(LOCK) {
        runCatching {
            val editor = preferences.edit().remove(key(vaultKind))
            if (vaultKind == VaultKind.ORIGINAL) editor.remove("notice")
            editor.commit()
        }.getOrDefault(false)
    }

    /**
     * Append a notice without overwriting an earlier one; duplicates are
     * dropped only on a sentence-boundary match (the whole string, the
     * first segment, or a segment after ". "), never because the notice
     * happens to be words inside a longer sentence. Returns false when
     * it could not be saved, so callers keep the pending record instead
     * of losing the outcome.
     */
    fun appendNotice(notice: String, vaultKind: VaultKind): Boolean =
        synchronized(LOCK) {
            runCatching {
                if (notice.isBlank()) {
                    false
                } else {
                    val existing = read(vaultKind)
                    val combined = mergeNoticeText(existing, notice)
                    if (combined == existing) {
                        true
                    } else {
                        runCatching { save(combined, vaultKind) }.isSuccess
                    }
                }
            }.getOrDefault(false)
        }

    /** Atomically replace one saved segment with its final report. */
    fun replaceNoticeSegment(
        oldNotice: String,
        newNotice: String,
        vaultKind: VaultKind
    ): Boolean = synchronized(LOCK) {
        runCatching {
            if (newNotice.isBlank()) return@runCatching false
            val combined = replaceNoticeSegmentText(read(vaultKind), oldNotice, newNotice)
            val editor = preferences.edit().putString(key(vaultKind), combined)
            if (vaultKind == VaultKind.ORIGINAL) editor.remove("notice")
            // The replaced segment must not survive in shown either.
            shownUnacknowledged(vaultKind)?.let { shown ->
                removeInterimSegmentText(shown, oldNotice, newNotice)
                    ?.let { remaining ->
                        if (remaining.isBlank()) editor.remove(shownKey(vaultKind))
                        else editor.putString(shownKey(vaultKind), remaining)
                    }
            }
            editor.commit()
        }.getOrDefault(false)
    }

    /**
     * Remove one already-shown notice segment (same sentence-boundary
     * match as [containsNoticeSegment]) so it is not shown again at the
     * next unlock. False when it was absent or could not be rewritten.
     */
    fun removeNotice(notice: String, vaultKind: VaultKind): Boolean =
        synchronized(LOCK) {
            runCatching {
                val existing = read(vaultKind) ?: return@runCatching false
                val remaining = removeNoticeSegmentText(existing, notice)
                    ?: return@runCatching false
                if (remaining.isBlank()) {
                    clear(vaultKind)
                } else {
                    runCatching { save(remaining, vaultKind) }.isSuccess
                }
            }.getOrDefault(false)
        }

    /**
     * Atomically read and clear this kind's notice inside the lock, so
     * two unlock paths can never both show (or one show and the other
     * clear unseen) the same notice. A failed move commit keeps the
     * saved notice and returns null, so it shows at the next unlock.
     */
    fun consumeNotice(vaultKind: VaultKind): String? = synchronized(LOCK) {
        runCatching {
            val existing = read(vaultKind) ?: return@runCatching null
            // Move into shown-unacknowledged in the same commit so lock,
            // disposal or process death before acknowledgement cannot
            // lose it with the in-memory message.
            val shown = shownUnacknowledged(vaultKind)
            val combinedShown = mergeNoticeText(shown, existing)
            val editor = preferences.edit()
                .remove(key(vaultKind))
                .putString(shownKey(vaultKind), combinedShown)
            if (vaultKind == VaultKind.ORIGINAL) editor.remove("notice")
            // Commit failure: saved notice kept, not consumed now; it
            // shows at the next unlock instead of duplicating/vanishing.
            if (editor.commit()) existing else null
        }.getOrNull()
    }

    /** Shown-unacknowledged plus any newly saved notice, de-duplicated. */
    fun consumeNoticeForDisplay(vaultKind: VaultKind): String? {
        val shown = shownUnacknowledged(vaultKind)
        val fresh = consumeNotice(vaultKind)
        return when {
            shown == null -> fresh
            fresh == null -> shown
            else -> mergeNoticeText(shown, fresh)
        }?.takeIf { it.isNotBlank() }
    }

    private fun reportedKey(vaultKind: VaultKind): String =
        "reported_${vaultKind.name.lowercase()}"
    private fun shownKey(vaultKind: VaultKind): String =
        "shown_${vaultKind.name.lowercase()}"

    private fun reportedTokenHashes(vaultKind: VaultKind): List<String> = runCatching {
        preferences.getString(reportedKey(vaultKind), null)
            ?.split("\n")?.filter { it.isNotBlank() }.orEmpty()
    }.getOrDefault(emptyList())

    fun hasReportedToken(token: String?, vaultKind: VaultKind): Boolean =
        !token.isNullOrBlank() &&
            reportedTokenHashes(vaultKind).contains(
                PendingExpiredNoticeStore.tokenHash(token)
            )

    /** Already persisted/shown, including token-less content tombstones. */
    fun hasReportedNotice(
        notice: String,
        vaultKind: VaultKind,
        token: String?
    ): Boolean = hasReportedToken(effectiveNoticeToken(token, notice), vaultKind)

    /**
     * Idempotent token-scoped append: segment + reported-token tombstone
     * in ONE commit; consume/remove never delete the tombstone (bounded
     * to the last [PendingExpiredNoticeStore.MAX_REPORTED_TOKENS]),
     * so death between append and record clear, a
     * consumed/shown segment, or regenerated different text can never
     * duplicate the report.
     */
    fun appendNoticeOnce(notice: String, vaultKind: VaultKind, token: String?): Boolean =
        synchronized(LOCK) {
            runCatching {
                if (notice.isBlank()) false
                else if (hasReportedNotice(notice, vaultKind, token)) true
                else {
                    // Token-less: deterministic content tombstone in
                    // the same commit (stale retry cannot resurrect).
                    val existing = read(vaultKind)
                    val combined = mergeNoticeText(existing, notice)
                    val editor = preferences.edit().putString(key(vaultKind), combined)
                    if (vaultKind == VaultKind.ORIGINAL) editor.remove("notice")
                    editor.putString(
                        reportedKey(vaultKind),
                        (reportedTokenHashes(vaultKind) +
                            PendingExpiredNoticeStore.tokenHash(
                                effectiveNoticeToken(token, notice)
                            ))
                            .takeLast(PendingExpiredNoticeStore.MAX_REPORTED_TOKENS)
                            .joinToString("\n")
                    ).commit()
                }
            }.getOrDefault(false)
        }

    /** Replace an interim segment with the final report + tombstone, one commit. */
    fun replaceNoticeSegmentOnce(
        oldNotice: String,
        newNotice: String,
        vaultKind: VaultKind,
        token: String?
    ): Boolean = synchronized(LOCK) {
        runCatching {
            if (newNotice.isBlank()) return@runCatching false
            if (hasReportedNotice(newNotice, vaultKind, token)) {
                // Final already persisted once; drop any interim copy
                // from saved AND shown without orphaning the final tail.
                val editor = preferences.edit()
                var changed = false
                read(vaultKind)?.let { existing ->
                    val withoutOld =
                        removeInterimSegmentText(existing, oldNotice, newNotice)
                    if (withoutOld != null && withoutOld != existing) {
                        changed = true
                        if (withoutOld.isBlank()) {
                            editor.remove(key(vaultKind))
                            if (vaultKind == VaultKind.ORIGINAL) {
                                editor.remove("notice")
                            }
                        } else editor.putString(key(vaultKind), withoutOld)
                    }
                }
                shownUnacknowledged(vaultKind)?.let { shown ->
                    val withoutOld =
                        removeInterimSegmentText(shown, oldNotice, newNotice)
                    if (withoutOld != null && withoutOld != shown) {
                        changed = true
                        if (withoutOld.isBlank()) editor.remove(shownKey(vaultKind))
                        else editor.putString(shownKey(vaultKind), withoutOld)
                    }
                }
                if (changed) editor.commit() else true
            } else {
                val combined = replaceNoticeSegmentText(read(vaultKind), oldNotice, newNotice)
                val editor = preferences.edit().putString(key(vaultKind), combined)
                if (vaultKind == VaultKind.ORIGINAL) editor.remove("notice")
                editor.putString(
                    reportedKey(vaultKind),
                    (reportedTokenHashes(vaultKind) +
                        PendingExpiredNoticeStore.tokenHash(
                            effectiveNoticeToken(token, newNotice)
                        ))
                        .takeLast(PendingExpiredNoticeStore.MAX_REPORTED_TOKENS)
                        .joinToString("\n")
                )
                shownUnacknowledged(vaultKind)?.let { shown ->
                    removeInterimSegmentText(shown, oldNotice, newNotice)
                        ?.let { remaining ->
                            if (remaining.isBlank()) {
                                editor.remove(shownKey(vaultKind))
                            } else editor.putString(shownKey(vaultKind), remaining)
                        }
                }
                editor.commit()
            }
        }.getOrDefault(false)
    }

    fun shownUnacknowledged(vaultKind: VaultKind): String? = runCatching {
        preferences.getString(shownKey(vaultKind), null)?.takeIf { it.isNotBlank() }
    }.getOrNull()

    fun markShownUnacknowledged(notice: String, vaultKind: VaultKind): Boolean =
        synchronized(LOCK) {
            runCatching {
                if (notice.isBlank()) false else {
                    val existing = shownUnacknowledged(vaultKind)
                    val combined = mergeNoticeText(existing, notice)
                    if (combined == existing) true
                    else preferences.edit().putString(
                        shownKey(vaultKind), combined
                    ).commit()
                }
            }.getOrDefault(false)
        }

    /**
     * Remove because displayed; keep durable in the shown slot, one
     * commit. A segment absent from saved is never inserted into
     * shown (no resurrection of an already-consumed report); only
     * the part actually removed from saved moves to shown.
     */
    fun removeNoticeForDisplay(notice: String, vaultKind: VaultKind): Boolean =
        synchronized(LOCK) {
            runCatching {
                val shown = shownUnacknowledged(vaultKind)
                val existing = read(vaultKind)
                val removal = existing?.let {
                    removeNoticeForDisplayText(it, notice)
                }
                if (removal == null) {
                    return@runCatching shown != null &&
                        containsNoticeSegment(shown, notice)
                }
                val (remaining, removed) = removal
                val editor = preferences.edit()
                    .putString(shownKey(vaultKind), mergeNoticeText(shown, removed))
                if (remaining.isBlank()) {
                    editor.remove(key(vaultKind))
                    if (vaultKind == VaultKind.ORIGINAL) editor.remove("notice")
                } else editor.putString(key(vaultKind), remaining)
                editor.commit()
            }.getOrDefault(false)
        }

    fun acknowledgeShown(vaultKind: VaultKind): Boolean = synchronized(LOCK) {
        runCatching { preferences.edit().remove(shownKey(vaultKind)).commit() }
            .getOrDefault(false)
    }

    /** Acknowledge; on commit failure persist a warning, never silent. */
    fun acknowledgeShownOrWarn(vaultKind: VaultKind): Boolean {
        if (acknowledgeShown(vaultKind)) return true
        val warning = "A previous Vault outcome could not be marked as " +
            "seen, so it may be shown again at the next unlock."
        if (!appendNotice(warning, vaultKind)) {
            markShownUnacknowledged(warning, vaultKind)
        }
        return false
    }

    /** Re-append; on commit failure persist a warning, never silent. */
    fun reappendShownOrWarn(vaultKind: VaultKind): Boolean {
        if (reappendShown(vaultKind)) return true
        val warning = "A previous Vault outcome could not be saved again " +
            "after it was shown, so it may be shown again at the next unlock."
        if (!appendNotice(warning, vaultKind)) {
            markShownUnacknowledged(warning, vaultKind)
        }
        return false
    }

    /** Lock/screen-off/disposal: displayed notice goes back to saved. */
    fun reappendShown(vaultKind: VaultKind): Boolean = synchronized(LOCK) {
        runCatching {
            val shown = shownUnacknowledged(vaultKind) ?: return@runCatching true
            val existing = read(vaultKind)
            val combined = mergeNoticeText(existing, shown)
            val editor = preferences.edit()
                .putString(key(vaultKind), combined)
                .remove(shownKey(vaultKind))
            if (vaultKind == VaultKind.ORIGINAL) editor.remove("notice")
            editor.commit()
        }.getOrDefault(false)
    }

    companion object {
        // Process-wide: instances are created per call site.
        private val LOCK = Any()

        /**
         * Sentence-boundary match only: the notice is the whole string,
         * the first segment, or a segment following ". " (at the end or
         * before a further segment). Words inside a longer sentence do
         * not count, so a distinct notice is never swallowed. Notices
         * stay joined in one string exactly as before.
         */
        internal fun containsNoticeSegment(existing: String, notice: String): Boolean =
            existing == notice ||
                existing.startsWith("$notice ") ||
                existing.endsWith(". $notice") ||
                existing.contains(". $notice ")
    }
}

internal enum class VaultPermissionLaunchDecision {
    PROCEED, BLOCK_CORRUPT, BLOCK_PENDING, RECONCILE_ORPHAN_THEN_PROCEED
}

/** Corrupt/live records block; an orphan is reconciled, then launch may proceed. */
internal fun vaultPermissionLaunchDecision(
    hasCorruptRecord: Boolean,
    hasValidRecord: Boolean,
    slotAlive: Boolean
): VaultPermissionLaunchDecision = when {
    hasCorruptRecord -> VaultPermissionLaunchDecision.BLOCK_CORRUPT
    hasValidRecord && slotAlive -> VaultPermissionLaunchDecision.BLOCK_PENDING
    hasValidRecord -> VaultPermissionLaunchDecision.RECONCILE_ORPHAN_THEN_PROCEED
    else -> VaultPermissionLaunchDecision.PROCEED
}

/** How a generic (kind-unknown) corrupt-record report may surface now. */
internal enum class CorruptVaultGenericDisplay {
    /** Original session, App-unlocked: show it (neutral prefix), consume segment. */
    SHOW_GENERIC,

    /** Fake/no session, App-unlocked: neutral saved note only, segment untouched. */
    NEUTRAL_SAVED,

    /** App-locked: segment stays saved, nothing is shown or removed. */
    KEEP_SAVED
}

/**
 * A generic corrupt report belongs to no known Vault kind, so only an
 * Original session may see or consume it. A Fake session must neither
 * read it nor eat its segment; it gets a neutral saved note instead.
 */
internal fun corruptVaultGenericDisplay(
    sessionKind: VaultKind?,
    catalogOpen: Boolean,
    appLocked: Boolean
): CorruptVaultGenericDisplay = when {
    appLocked -> CorruptVaultGenericDisplay.KEEP_SAVED
    catalogOpen && sessionKind == VaultKind.ORIGINAL ->
        CorruptVaultGenericDisplay.SHOW_GENERIC
    else -> CorruptVaultGenericDisplay.NEUTRAL_SAVED
}

/**
 * Truthful source-delete counts split by provider state. Only MISSING
 * originals are confirmed removed (and only those clear Gallery proof);
 * TRASHED originals are in Recycle Bin, UNKNOWN could not be checked.
 */
internal fun vaultSourceDeleteOutcomeMessage(
    importedCount: Int,
    states: Collection<GalleryConsentFileState>,
    unsupportedCount: Int = 0,
    proofClearFailed: Int = 0
): String {
    val active = states.count { it == GalleryConsentFileState.ACTIVE }
    val trashed = states.count { it == GalleryConsentFileState.TRASHED }
    val missing = states.count { it == GalleryConsentFileState.MISSING }
    val unknown = states.count { it == GalleryConsentFileState.UNKNOWN }
    return buildString {
        append("$importedCount file(s) were encrypted in Vault. ")
        append("$missing original media file(s) confirmed removed by Android; ")
        append("$active remain in Gallery, $trashed are in Recycle Bin, ")
        append("and $unknown could not be checked. ")
        if (unsupportedCount > 0) {
            append("$unsupportedCount source file(s) could not be safely matched for removal; their originals were not changed by this request. ")
        }
        if (proofClearFailed > 0) {
            append("Gallery proof for $proofClearFailed removed file(s) could not be cleared; re-import before deleting anything at those locations. ")
        }
        append("Encrypted Vault copies are retained.")
    }
}

/**
 * An unlock notice never swallows the restore/unlock message, or vice
 * versa — and a warning already inside the consumed notice (it was
 * saved before consume) is never duplicated beside it.
 */
internal fun joinVaultUnlockMessage(notice: String?, baseMessage: String): String =
    when {
        notice.isNullOrBlank() -> baseMessage
        baseMessage.isBlank() -> notice
        else -> mergeNoticeText(notice, baseMessage)
    }

/**
 * Truthful Telegram restore failure wording: once the manifest was
 * restored, a later failure must never claim existing Vault data was
 * not overwritten or that recovery simply failed.
 */
internal fun telegramRestoreFailureMessage(
    manifestRestored: Boolean,
    failureMessage: String?
): String = if (manifestRestored) {
    "Telegram Vault recovery restored the encrypted catalogue, but the " +
        "restored Vault could not be opened: " +
        (failureMessage ?: "Unknown error") +
        ". Unlock Private Vault with the recovery password to view it; " +
        "do not run the recovery again unless unlocking fails."
} else {
    failureMessage
        ?: "Telegram Vault recovery failed. Existing local Vault data was not overwritten."
}

internal class VaultPendingPermissionStore(context: android.content.Context) {
    private val preferences = context.applicationContext.getSharedPreferences(
        "vault_pending_android_permission_v1", android.content.Context.MODE_PRIVATE
    )

    fun save(result: VaultPendingPermissionResult): Unit = synchronized(LOCK) {
        require(result.operation in OPERATIONS)
        require(result.phase in PHASES)
        require(result.token.isNotBlank())
        require(result.startedAtElapsedRealtime > 0L)
        val payload = org.json.JSONObject().apply {
            put("operation", result.operation)
            put("token", result.token)
            put("startedAt", result.startedAtElapsedRealtime)
            put("screenOffGeneration", result.screenOffGeneration)
            put("fileId", result.fileId ?: org.json.JSONObject.NULL)
            put("sourceUris", org.json.JSONArray().apply {
                result.sourceUris.map(Uri::toString).distinct().forEach { put(it) }
            })
            put("importedCount", result.importedCount)
            put("unsupportedCount", result.unsupportedCount)
            put("unlockGenerationAtStart", result.unlockGenerationAtStart)
            put("vaultKind", result.vaultKind.name)
            put("vaultKindKnown", result.vaultKindKnown)
            put("reported", result.reported)
            put("phase", result.phase)
            put("exportedUri", result.exportedUri ?: org.json.JSONObject.NULL)
        }
        // Backstop: only an empty slot or the same operation+token (e.g.
        // marking reported) may be written; a different or corrupt record
        // is never silently overwritten.
        val existing = readAny()
        check(
            (existing == null && !hasCorruptRecord()) ||
                (existing?.operation == result.operation &&
                    existing.token == result.token)
        ) {
            "A previous Vault permission request is still pending and was not overwritten."
        }
        check(preferences.edit().putString("pending", payload.toString()).commit()) {
            "Could not preserve the pending Vault permission result."
        }
    }

    fun read(expectedOperation: String, expectedToken: String?): VaultPendingPermissionResult? {
        if (expectedOperation !in OPERATIONS || expectedToken.isNullOrBlank()) return null
        val encoded = preferences.getString("pending", null) ?: return null
        return runCatching {
            val payload = org.json.JSONObject(encoded)
            val storedToken = payload.optString("token")
            if (payload.optString("operation") != expectedOperation ||
                (storedToken != expectedToken &&
                    !(storedToken.isBlank() && expectedToken == LEGACY_TOKEN))
            ) return null
            val uris = payload.optJSONArray("sourceUris") ?: org.json.JSONArray()
            VaultPendingPermissionResult(
                operation = expectedOperation,
                token = expectedToken,
                startedAtElapsedRealtime = payload.optLong("startedAt", 0L),
                screenOffGeneration = payload.optInt("screenOffGeneration", 0),
                fileId = payload.optString("fileId").takeIf { it.isNotBlank() && it != "null" },
                sourceUris = buildList {
                    for (index in 0 until uris.length()) add(Uri.parse(uris.getString(index)))
                },
                importedCount = payload.optInt("importedCount", 0),
                unsupportedCount = payload.optInt("unsupportedCount", 0),
                unlockGenerationAtStart = payload.optInt("unlockGenerationAtStart", 0),
                // Corrupt/missing kind fails closed: the whole record is
                // rejected instead of attributing a Fake notice to Original.
                vaultKind = if (payload.has("vaultKind") && !payload.isNull("vaultKind")) {
                    VaultKind.valueOf(payload.getString("vaultKind"))
                } else VaultKind.ORIGINAL,
                vaultKindKnown = payload.has("vaultKind") &&
                    !payload.isNull("vaultKind") &&
                    payload.optBoolean("vaultKindKnown", true),
                reported = payload.optBoolean("reported", false),
                phase = payload.optString("phase").takeIf { it in PHASES }
                    ?: if (!payload.has("phase") || payload.isNull("phase")) {
                        VaultPendingPermissionResult.PHASE_PERMISSION
                    } else return null,
                exportedUri = payload.optString("exportedUri")
                    .takeIf { it.isNotBlank() && it != "null" }
            ).takeIf { it.startedAtElapsedRealtime > 0L }
        }.getOrNull()
    }

    /** Any persisted pending permission, for orphan reconciliation. */
    fun readAny(): VaultPendingPermissionResult? {
        val encoded = preferences.getString("pending", null) ?: return null
        val payload = runCatching { org.json.JSONObject(encoded) }.getOrNull() ?: return null
        val token = payload.optString("token").takeIf { it.isNotBlank() }
            ?: LEGACY_TOKEN
        return read(payload.optString("operation"), token)
    }

    fun clear(expectedOperation: String, expectedToken: String): Boolean =
        synchronized(LOCK) {
            // Token-matched clear also removes a corrupt record with that token.
            val encoded = preferences.getString("pending", null)
                ?: return@synchronized false
            val payload = runCatching { org.json.JSONObject(encoded) }.getOrNull()
                ?: return@synchronized false
            val storedToken = payload.optString("token")
            if (payload.optString("operation") != expectedOperation ||
                (storedToken != expectedToken &&
                    !(storedToken.isBlank() && expectedToken == LEGACY_TOKEN))
            ) {
                false
            } else {
                preferences.edit().remove("pending").commit()
            }
        }

    /**
     * Mark the outcome as already reported after a failed clear, so the
     * orphan path retries only the discard instead of re-reporting (or
     * mis-reporting) the operation.
     */
    fun markReported(expectedOperation: String, expectedToken: String): Boolean =
        synchronized(LOCK) {
            val current = read(expectedOperation, expectedToken)
                ?: return@synchronized false
            if (current.reported) {
                true
            } else {
                runCatching {
                    save(current.copy(reported = true))
                    true
                }.getOrDefault(false)
            }
        }

    fun tryClaimReconcile(token: String): Boolean =
        PendingReconcileClaims.tryClaim("vault-permission", token)

    fun releaseReconcileClaim(token: String) =
        PendingReconcileClaims.release("vault-permission", token)

    fun hasCorruptRecord(): Boolean =
        preferences.getString("pending", null) != null && readAny() == null

    fun clearCorruptRecord(): Boolean = synchronized(LOCK) {
        if (!hasCorruptRecord()) false
        else preferences.edit().remove("pending").commit()
    }

    companion object {
        private val OPERATIONS = setOf("copy", "move", "source_delete")
        private val PHASES = setOf(
            VaultPendingPermissionResult.PHASE_PERMISSION,
            VaultPendingPermissionResult.PHASE_EXECUTING,
            VaultPendingPermissionResult.PHASE_COPY_DONE
        )
        internal const val LEGACY_TOKEN = "legacy-vault-permission"
        // Process-wide: instances are created per call site.
        private val LOCK = Any()
    }
}
internal fun vaultPickerExpiryMessage(
    cause: VaultPickerExpiryCause,
    selectedItemCount: Int,
    selectedItemLabel: String = "file"
): String {
    val label = selectedItemLabel.trim().ifBlank { "item" }
    val pluralLabel = when (label) {
        "file" -> "files"
        "folder" -> "folders"
        "backup file" -> "backup files"
        else -> "${label}s"
    }
    val selection = when {
        selectedItemCount <= 0 -> "No $pluralLabel were selected."
        selectedItemCount == 1 -> "The selected $label was rejected."
        else -> "The $selectedItemCount selected $pluralLabel were rejected."
    }
    return when (cause) {
        VaultPickerExpiryCause.SCREEN_OFF -> "The phone screen was turned off while the picker was open. $selection Unlock Private Vault and choose again."
        VaultPickerExpiryCause.TIMEOUT -> "The ten-minute picker limit expired. $selection Unlock Private Vault and choose again."
        VaultPickerExpiryCause.PROCESS_DEATH -> "The app was restarted while the picker was open. $selection Unlock Private Vault and choose again."
        VaultPickerExpiryCause.UNKNOWN -> "The picker expired or was interrupted before its result could be accepted. $selection Unlock Private Vault and choose again."
    }
}

internal fun vaultStoragePermissionResultMessage(
    operation: String,
    permissionGranted: Boolean,
    expired: Boolean,
    screenOff: Boolean,
    processDeath: Boolean = false
): String? = when {
    expired && permissionGranted ->
        "Android granted Gallery write permission after the request expired${if (processDeath) " because the app was restarted" else if (screenOff) " after the phone screen was turned off" else ""}. The $operation was not started; unlock Private Vault and choose $operation again. You can manage this permission in Android Settings."
    expired ->
        "The Gallery write-permission request expired${if (processDeath) " because the app was restarted" else if (screenOff) " after the phone screen was turned off" else ""}, and Android did not grant it. The Vault original remains unchanged."
    !permissionGranted ->
        "Android did not grant Gallery write permission. The Vault original remains unchanged."
    else -> null
}

internal fun vaultGalleryCancelMessage(cause: VaultPickerExpiryCause?): String = when (cause) {
    VaultPickerExpiryCause.SCREEN_OFF -> "The Gallery selection was cancelled because the phone screen was turned off. Unlock Private Vault before choosing files again."
    VaultPickerExpiryCause.TIMEOUT -> "The Gallery selection timed out after ten minutes. Unlock Private Vault before choosing files again."
    VaultPickerExpiryCause.PROCESS_DEATH -> "The Gallery selection was cancelled because the app was restarted. Unlock Private Vault before choosing files again."
    VaultPickerExpiryCause.UNKNOWN -> "The Gallery selection expired or was interrupted. Unlock Private Vault before choosing files again."
    null -> "The Gallery selection was cancelled. No files were imported."
}

@Composable
fun VaultScreen(onAddMedia: (String, String) -> Unit) {
    val context = LocalContext.current
    val factory = remember(context) { AndroidVaultImportServiceFactory(context) }
    val scope = rememberCoroutineScope()
    // Long-running Vault operations outlive screen disposal when App Lock is engaged.
    val activityTaskScope = (context as? MainActivity)?.lifecycleScope ?: scope
    // Read the Activity-owned generation at the point of use. A remembered Compose
    // snapshot can be stale while a long-running operation is suspended.
    fun currentVaultScreenOffSignal(): Int = (context as? MainActivity)?.vaultScreenOffSignal ?: 0
    var catalog by remember { mutableStateOf<VaultCatalog?>(null) }
    // Declared before the corrupt-report helpers below: they must check
    // the live session kind before showing/removing a generic segment.
    var sessionVaultKind by remember { mutableStateOf<VaultKind?>(null) }
    // Kind of the session that was showing notices before a manual
    // lock cleared sessionVaultKind: disposal after manual lock must
    // re-append (never acknowledge/eat) that kind's shown notice.
    var noticeSessionKindBeforeLock by remember {
        mutableStateOf<VaultKind?>(null)
    }
    var connectedCloudAccounts by remember { mutableStateOf<List<CloudAccount>>(emptyList()) }
    var pendingTelegramRecoveries by remember { mutableStateOf<List<Pair<String, TelegramVaultChannelCandidate>>>(emptyList()) }
    LaunchedEffect(context) {
        // A process restart clears the in-memory ownership set. Remove only
        // abandoned Vault app-export ZIPs; unrelated cache files are untouched.
        VaultInstalledAppArchiveFiles.cleanupOrphans(context.cacheDir)
        connectedCloudAccounts = runCatching { SharedPreferencesCloudAccountRepository(context).getAccounts() }.getOrDefault(emptyList())
    }
    LaunchedEffect(connectedCloudAccounts) {
        val store = TelegramVaultRecoveryStateStore(context)
        pendingTelegramRecoveries = connectedCloudAccounts
            .filter { it.provider == com.habib.storage.cloud.CloudProvider.TELEGRAM }
            .flatMap { account ->
                runCatching { store.load(account.id).candidates.map { account.id to it } }.getOrDefault(emptyList())
            }
    }
    val connectedTelegramAccounts = connectedCloudAccounts.filter {
        it.provider == com.habib.storage.cloud.CloudProvider.TELEGRAM &&
            it.enabled &&
            it.connectionState == com.habib.storage.cloud.CloudConnectionState.CONNECTED
    }
    val destinationSections = remember(catalog, connectedCloudAccounts) {
        catalog?.let { buildVaultDestinationSections(connectedCloudAccounts, it) }.orEmpty()
    }
    var currentFolder by remember { mutableStateOf<String?>(null) }
    var selectedCloudGalleryAccountId by remember { mutableStateOf<String?>(null) }
    var showRecycleBin by remember { mutableStateOf(false) }
    // Declare busy before BackHandlers so their lambdas can reference it.
    var busy by remember { mutableStateOf(false) }
    var importTargetFolder by rememberSaveable { mutableStateOf("Files") }
    val vaultImportPendingStore = remember(context) { VaultImportPendingStore(context) }
    var vaultImportOperationToken by rememberSaveable { mutableStateOf<String?>(null) }
    var showCreateFolderDialog by remember { mutableStateOf(false) }
    var newFolderName by remember { mutableStateOf("") }
    var createFolderDialogError by remember { mutableStateOf<String?>(null) }
    var selectedFileForAction by remember { mutableStateOf<VaultCatalogFile?>(null) }
    var fileToBackup by remember { mutableStateOf<VaultCatalogFile?>(null) }
    var fileToDownload by remember { mutableStateOf<VaultCatalogFile?>(null) }
    val downloadLocationRepository = remember(context) { CloudDownloadLocationRepository(context) }
    var savedDownloadLocation by remember(context) { mutableStateOf(downloadLocationRepository.getLocation()) }
    var selectedTelegramBackupAccountIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    var folderAction by remember { mutableStateOf("Move") }
    var showDestinationDialog by remember { mutableStateOf(false) }
    var fileToDelete by remember { mutableStateOf<VaultCatalogFile?>(null) }
    var fileToPurge by remember { mutableStateOf<VaultCatalogFile?>(null) }
    var showEmptyRecycleBinConfirmation by remember { mutableStateOf(false) }
    var fileToRename by remember { mutableStateOf<VaultCatalogFile?>(null) }
    var renamedFileName by remember { mutableStateOf("") }
    var fileRenameDialogError by remember { mutableStateOf<String?>(null) }
    var folderToDelete by remember { mutableStateOf<String?>(null) }
    var folderToRename by remember { mutableStateOf<String?>(null) }
    var renamedFolderName by remember { mutableStateOf("") }
    var folderRenameDialogError by remember { mutableStateOf<String?>(null) }
    var password by remember { mutableStateOf("") }
    var passwordConfirmation by remember { mutableStateOf("") }
    var showPassword by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    val pendingUnlockNoticeStore = remember(context) { VaultPendingUnlockNoticeStore(context) }
    // Legacy/unknown-kind outcomes go to the generic key and are only
    // shown after an unlock; never attributed to a guessed Vault.
    /** Live App Lock state at completion time, never a captured flag. */
    fun isLiveAppLocked(): Boolean =
        (context as? MainActivity)?.isAppUnlockedLive != true

    /**
     * Corrupt Vault record: generic report saved before clear. The
     * generic segment is shown (neutral wording) and removed only in
     * an Original session; a Fake session leaves it untouched and gets
     * only a neutral saved note, and while App-locked it stays saved.
     */
    fun reportCorruptVaultRecord(label: String, clear: () -> Boolean) {
        val base = "A previous $label could not be verified. Check Vault before retrying."
        val store = PendingExpiredNoticeStore(context)
        fun displayNow() = corruptVaultGenericDisplay(
            sessionVaultKind, catalog != null, isLiveAppLocked()
        )
        if (!store.appendNotice(PendingExpiredNoticeStore.KEY_PRIVATE_VAULT, base)) {
            message = joinGalleryMessages(
                message,
                if (displayNow() == CorruptVaultGenericDisplay.SHOW_GENERIC) {
                    joinGalleryMessages(
                        base,
                        "This outcome could not be saved, so the saved record was kept and will be reported again."
                    )
                } else {
                    "A previous Vault operation outcome could not be saved, so the saved record was kept and will be reported again."
                }
            )
            return
        }
        val cleared = clear()
        val report = corruptRecordReport(base, cleared)
        val finalSaved = store.replaceCorruptNotice(
            PendingExpiredNoticeStore.KEY_PRIVATE_VAULT, label, base, report
        )
        if (!finalSaved) {
            // Warning persisted beside the base: App-locked/Fake, both
            // stay saved and show together at the Original unlock.
            store.appendNotice(
                PendingExpiredNoticeStore.KEY_PRIVATE_VAULT,
                CORRUPT_FINAL_UNSAVED_WARNING
            )
        }
        when (displayNow()) {
            CorruptVaultGenericDisplay.SHOW_GENERIC -> {
                if (finalSaved) {
                    message = joinGalleryMessages(
                        message, "A previous Vault operation outcome: $report"
                    )
                    store.removeNoticeForDisplay(
                        PendingExpiredNoticeStore.KEY_PRIVATE_VAULT, report
                    )
                } else {
                    // Base is saved, final form is not: show the base
                    // with a truthful warning (not the unsaved final
                    // report) and display-remove the base, so the
                    // saved base does not duplicate this display at
                    // the next unlock; lock/disposal re-append can
                    // still bring it back.
                    message = joinGalleryMessages(
                        message,
                        "A previous Vault operation outcome: $base",
                        CORRUPT_FINAL_UNSAVED_WARNING
                    )
                    store.removeNoticeForDisplay(
                        PendingExpiredNoticeStore.KEY_PRIVATE_VAULT, base
                    )
                    store.removeNoticeForDisplay(
                        PendingExpiredNoticeStore.KEY_PRIVATE_VAULT,
                        CORRUPT_FINAL_UNSAVED_WARNING
                    )
                }
            }
            CorruptVaultGenericDisplay.NEUTRAL_SAVED ->
                message = joinGalleryMessages(
                    message,
                    "A previous Vault operation outcome was saved and will be shown when that Vault is unlocked."
                )
            CorruptVaultGenericDisplay.KEEP_SAVED -> Unit
        }
        // Locked/Fake: final generic notice stays for Original unlock.
    }

    /**
     * Callback corrupt note: generic report saved before clear. Only
     * an Original session receives (and consumes) the generic note; a
     * Fake/no session receives a neutral saved note and the segment
     * stays untouched for the Original unlock.
     */
    fun corruptVaultNote(label: String, hasCorrupt: Boolean, clear: () -> Boolean): String? {
        if (!hasCorrupt) return null
        val base = "A previous $label could not be verified. Check Vault before retrying."
        val store = PendingExpiredNoticeStore(context)
        fun displayNow() = corruptVaultGenericDisplay(
            sessionVaultKind, catalog != null, isLiveAppLocked()
        )
        if (!store.appendNotice(PendingExpiredNoticeStore.KEY_PRIVATE_VAULT, base)) {
            return if (displayNow() == CorruptVaultGenericDisplay.SHOW_GENERIC) {
                joinGalleryMessages(
                    base,
                    "This outcome could not be saved, so the saved record was kept and will be reported again."
                )
            } else {
                "A previous Vault operation outcome could not be saved, so the saved record was kept and will be reported again."
            }
        }
        val note = corruptRecordReport(base, clear())
        val replaced = store.replaceCorruptNotice(
            PendingExpiredNoticeStore.KEY_PRIVATE_VAULT, label, base, note
        )
        if (!replaced) {
            // Replace failed: warning persisted beside the saved base;
            // report neutrally and keep both segments for unlock.
            store.appendNotice(
                PendingExpiredNoticeStore.KEY_PRIVATE_VAULT,
                CORRUPT_FINAL_UNSAVED_WARNING
            )
            return if (displayNow() == CorruptVaultGenericDisplay.SHOW_GENERIC) {
                joinGalleryMessages(base, CORRUPT_FINAL_UNSAVED_WARNING)
            } else {
                "A previous Vault operation outcome was saved and will be shown when that Vault is unlocked."
            }
        }
        // Caller shows the note as a SEPARATE segment (never embedded in
        // another persisted report); only an Original session may
        // consume it here, Fake/App-locked keep it saved untouched.
        if (displayNow() == CorruptVaultGenericDisplay.SHOW_GENERIC) {
            store.removeNoticeForDisplay(
                PendingExpiredNoticeStore.KEY_PRIVATE_VAULT, note
            )
        }
        return if (displayNow() == CorruptVaultGenericDisplay.SHOW_GENERIC) {
            "A previous Vault operation outcome: $note"
        } else {
            "A previous Vault operation outcome was saved and will be shown when that Vault is unlocked."
        }
    }

    fun appendVaultNotice(text: String, kind: VaultKind, kindKnown: Boolean): Boolean =
        if (kindKnown) {
            pendingUnlockNoticeStore.appendNotice(text, kind)
        } else {
            PendingExpiredNoticeStore(context).appendNotice(
                PendingExpiredNoticeStore.KEY_PRIVATE_VAULT, text
            )
        }

    /** Remove from the SAME store [appendVaultNotice] wrote to. */
    fun removeVaultNotice(text: String, kind: VaultKind, kindKnown: Boolean): Boolean =
        if (kindKnown) {
            pendingUnlockNoticeStore.removeNotice(text, kind)
        } else {
            PendingExpiredNoticeStore(context).removeNotice(
                PendingExpiredNoticeStore.KEY_PRIVATE_VAULT, text
            )
        }

    fun replaceVaultNoticeSegment(
        oldText: String,
        newText: String,
        kind: VaultKind,
        kindKnown: Boolean
    ): Boolean = if (kindKnown) {
        pendingUnlockNoticeStore.replaceNoticeSegment(oldText, newText, kind)
    } else {
        PendingExpiredNoticeStore(context).replaceNoticeSegment(
            PendingExpiredNoticeStore.KEY_PRIVATE_VAULT, oldText, newText
        )
    }

    /** Idempotent token-scoped append (tombstone in the same commit). */
    fun appendVaultNoticeOnce(
        text: String,
        kind: VaultKind,
        kindKnown: Boolean,
        token: String?
    ): Boolean = if (kindKnown) {
        pendingUnlockNoticeStore.appendNoticeOnce(text, kind, token)
    } else {
        PendingExpiredNoticeStore(context).appendNoticeOnce(
            PendingExpiredNoticeStore.KEY_PRIVATE_VAULT, token, text
        )
    }

    fun vaultNoticeAlreadyReported(
        kind: VaultKind,
        kindKnown: Boolean,
        token: String?,
        text: String? = null
    ): Boolean = if (text != null) {
        if (kindKnown) {
            pendingUnlockNoticeStore.hasReportedNotice(text, kind, token)
        } else {
            PendingExpiredNoticeStore(context).hasReportedNotice(
                PendingExpiredNoticeStore.KEY_PRIVATE_VAULT, token, text
            )
        }
    } else if (kindKnown) {
        pendingUnlockNoticeStore.hasReportedToken(token, kind)
    } else {
        PendingExpiredNoticeStore(context).hasReportedToken(
            PendingExpiredNoticeStore.KEY_PRIVATE_VAULT, token
        )
    }

    /** Remove because displayed; durable shown slot until ack/lock. */
    fun removeVaultNoticeForDisplay(
        text: String,
        kind: VaultKind,
        kindKnown: Boolean
    ): Boolean = if (kindKnown) {
        pendingUnlockNoticeStore.removeNoticeForDisplay(text, kind)
    } else {
        PendingExpiredNoticeStore(context).removeNoticeForDisplay(
            PendingExpiredNoticeStore.KEY_PRIVATE_VAULT, text
        )
    }

    fun replaceVaultNoticeSegmentOnce(
        oldText: String,
        newText: String,
        kind: VaultKind,
        kindKnown: Boolean,
        token: String?
    ): Boolean = if (kindKnown) {
        pendingUnlockNoticeStore.replaceNoticeSegmentOnce(oldText, newText, kind, token)
    } else {
        PendingExpiredNoticeStore(context).replaceNoticeSegmentOnce(
            PendingExpiredNoticeStore.KEY_PRIVATE_VAULT, token, oldText, newText
        )
    }

    var error by remember { mutableStateOf<String?>(null) }
    var pendingUris by remember { mutableStateOf<List<Uri>>(emptyList()) }
    var showVaultGalleryPicker by rememberSaveable { mutableStateOf(false) }
    var vaultPickerStartedAt by remember { mutableStateOf(0L) }
    var vaultFilesPickerToken by rememberSaveable { mutableStateOf<String?>(null) }
    var phoneExportFolderPickerToken by rememberSaveable { mutableStateOf<String?>(null) }
    var recoveryBackupPickerToken by rememberSaveable { mutableStateOf<String?>(null) }
    var recoveryRestorePickerToken by rememberSaveable { mutableStateOf<String?>(null) }
    var localRecoveryFolderPickerToken by rememberSaveable { mutableStateOf<String?>(null) }
    var vaultImportStartedAt by remember { mutableStateOf(0L) }
    var vaultPickerScreenOffAtStart by remember { mutableIntStateOf(currentVaultScreenOffSignal()) }
    var vaultPickerVaultKindAtStart by rememberSaveable { mutableStateOf(VaultKind.ORIGINAL.name) }
    var lastVaultPickerScreenOffMessageGeneration by remember { mutableIntStateOf(-1) }
    var pendingSourceDeleteUris by remember { mutableStateOf<List<Uri>>(emptyList()) }
    var pendingSourceDeleteImportedCount by remember { mutableIntStateOf(0) }
    var pendingSourceDeleteUnsupportedCount by remember { mutableIntStateOf(0) }
    var showPasswordDialog by remember { mutableStateOf(false) }
    var showLocalBackupSetupPrompt by remember { mutableStateOf(false) }
    var pendingLocalBackupTreeUri by remember { mutableStateOf<Uri?>(null) }
    var showExistingLocalBackupWarning by remember { mutableStateOf(false) }
    var previewFile by remember { mutableStateOf<VaultCatalogFile?>(null) }
    var previewPassword by remember { mutableStateOf("") }
    var showPreviewPassword by remember { mutableStateOf(false) }
    var previewing by remember { mutableStateOf(false) }
    var previewError by remember { mutableStateOf<String?>(null) }
    var previewContentFile by remember { mutableStateOf<java.io.File?>(null) }
    var pendingGalleryCopyFile by remember { mutableStateOf<VaultCatalogFile?>(null) }
    var pendingGalleryMoveFile by remember { mutableStateOf<VaultCatalogFile?>(null) }
    var fileToMoveToGallery by remember { mutableStateOf<VaultCatalogFile?>(null) }
    // The Vault credential exists only in memory for the current unlocked session.
    var sessionPassphrase by remember { mutableStateOf<CharArray?>(null) }
    val vaultUnlockGenerationStore = remember(context) { VaultUnlockGenerationStore(context) }
    var vaultUnlockGeneration by remember(context) { mutableIntStateOf(vaultUnlockGenerationStore.current()) }
    /**
     * Show a persisted Vault outcome only in its own live session
     * (matching kind, or generic in Original) while App-unlocked;
     * otherwise its segments stay saved for that unlock.
     */
    fun showVaultOutcomeSegments(
        display: String,
        segments: List<String>,
        kind: VaultKind,
        kindKnown: Boolean,
        neutralSavedMessage: String,
        useError: Boolean = false
    ) {
        val mayShow = !isLiveAppLocked() && catalog != null &&
            if (kindKnown) sessionVaultKind == kind
            else sessionVaultKind == VaultKind.ORIGINAL
        if (mayShow) {
            if (useError) {
                error = joinGalleryMessages(error, display)
            } else {
                message = joinGalleryMessages(message, display)
            }
            segments.forEach { removeVaultNoticeForDisplay(it, kind, kindKnown) }
        } else if (!isLiveAppLocked()) {
            message = joinGalleryMessages(message, neutralSavedMessage)
        }
    }
    fun dismissVisibleVaultNotices() {
        val kind = sessionVaultKind ?: return
        pendingUnlockNoticeStore.acknowledgeShownOrWarn(kind)
        if (kind == VaultKind.ORIGINAL) {
            PendingExpiredNoticeStore(context).acknowledgeShownOrWarn(
                PendingExpiredNoticeStore.KEY_PRIVATE_VAULT
            )
        }
        message = null
        error = null
    }
    var showLockConfirmation by remember { mutableStateOf(false) }
    var showFolderBarMenu by remember { mutableStateOf(false) }
    var showBackupDetailsDialog by remember { mutableStateOf(false) }
    var permissionDialogStartedAt by remember { mutableStateOf(0L) }
    var galleryCopyPermissionToken by rememberSaveable { mutableStateOf<String?>(null) }
    var galleryMovePermissionToken by rememberSaveable { mutableStateOf<String?>(null) }
    var sourceDeletePermissionToken by rememberSaveable { mutableStateOf<String?>(null) }
    var permissionDialogScreenOffAtStart by remember { mutableIntStateOf(0) }
    var permissionDialogUnlockGenerationAtStart by remember { mutableIntStateOf(0) }
    var deleteConfirmationStartedAt by remember { mutableStateOf(0L) }
    var deleteConfirmationScreenOffAtStart by remember { mutableIntStateOf(0) }
    var deleteConfirmationVaultKindAtStart by rememberSaveable {
        mutableStateOf(VaultKind.ORIGINAL.name)
    }
    var deleteConfirmationUnlockGenerationAtStart by rememberSaveable { mutableIntStateOf(0) }
    var deleteConfirmationToken by rememberSaveable { mutableStateOf<String?>(null) }
    var vaultPickerUnlockGenerationAtStart by rememberSaveable { mutableIntStateOf(0) }

    // One Back reducer keeps every nested Vault destination from escaping
    // while a protected operation is running.
    BackHandler(enabled = shouldInterceptVaultBack(isBusy = busy, isUnlocked = catalog != null)) {
        when (resolveVaultBackAction(
            isBusy = busy,
            isUnlocked = catalog != null,
            currentFolder = currentFolder,
            cloudGalleryOpen = selectedCloudGalleryAccountId != null,
            recycleBinOpen = showRecycleBin
        )) {
            VaultBackAction.CLOUD_GALLERY -> selectedCloudGalleryAccountId = null
            VaultBackAction.RECYCLE_BIN -> showRecycleBin = false
            VaultBackAction.PARENT_FOLDER -> {
                currentFolder = currentFolder?.substringBeforeLast('/', "")?.takeIf { it.isNotBlank() }
            }
            VaultBackAction.LOCK_CONFIRMATION -> showLockConfirmation = true
            VaultBackAction.NONE -> Unit
        }
    }
    // The account-level Telegram gallery belongs only to the Original Vault.
    // Clear any stale selection whenever the Fake Vault (or locked state) is active.
    LaunchedEffect(sessionVaultKind) {
        if (sessionVaultKind != VaultKind.ORIGINAL) {
            selectedCloudGalleryAccountId = null
        }
    }
    LaunchedEffect(vaultImportOperationToken) {
        val operationToken = vaultImportOperationToken ?: return@LaunchedEffect
        val saved = vaultImportPendingStore.read(operationToken)
        if (saved == null) {
            // Distinguish corrupt (clear+report), corrupt-but-unclearable,
            // and a different valid record (mismatch: never clear it).
            val hasCorrupt = vaultImportPendingStore.hasCorruptRecord()
            val corruptNote = corruptVaultNote("Vault import", hasCorrupt) {
                vaultImportPendingStore.clearCorruptRecord()
            }
            message = when {
                corruptNote != null -> corruptNote
                vaultImportPendingStore.readAny() != null ->
                    "A different previous Vault import is still saved and was not overwritten; reopen Private Vault so it can be verified and reported."
                else ->
                    "The saved Vault import was already discarded. No files were imported by it; choose files again."
            }
            vaultImportOperationToken = null
            return@LaunchedEffect
        }
        importTargetFolder = saved.targetFolder
        vaultPickerStartedAt = saved.startedAtElapsedRealtime
        vaultImportStartedAt = saved.startedAtElapsedRealtime
        vaultPickerScreenOffAtStart = saved.screenOffGeneration
        val activity = context as? MainActivity
        val stillOwned = when (saved.source) {
            "gallery" -> showVaultGalleryPicker &&
                !VaultSessionSecurityPolicy.shouldRejectPickerResult(
                    saved.startedAtElapsedRealtime,
                    android.os.SystemClock.elapsedRealtime(),
                    saved.screenOffGeneration,
                    currentVaultScreenOffSignal()
                )
            "documents" -> activity != null && activity.isExternalPickerTokenCurrent(
                "private-vault-files",
                saved.pickerToken
            ) && !activity.externalPickerRestoredAfterProcessDeath(
                "private-vault-files", saved.pickerToken
            )
            else -> false
        }
        if (!stillOwned) {
            val alreadyReported = vaultNoticeAlreadyReported(
                saved.vaultKind, saved.vaultKindKnown, operationToken
            )
            val noticeSaved = appendVaultNoticeOnce(
                "A pending Vault import was interrupted. Its previous selection was discarded; no files were imported. Choose the destination and files again.",
                saved.vaultKind, saved.vaultKindKnown, operationToken
            )
            val cleared = noticeSaved && vaultImportPendingStore.clear(operationToken)
            vaultImportOperationToken = null
            vaultFilesPickerToken = null
            vaultPickerStartedAt = 0L
            vaultImportStartedAt = 0L
            showVaultGalleryPicker = false
            pendingUris = emptyList()
            val importReport =
                "A pending Vault import was interrupted. Its previous selection was discarded; no files were imported. Choose the destination and files again."
            val importClearNote = when {
                !noticeSaved ->
                    "This outcome could not be saved for the next unlock, so the saved import record was kept and will be reported again."
                !cleared ->
                    "The saved import record could not be discarded; it will be reported again without duplicating its notice."
                else -> null
            }
            if (importClearNote != null && !alreadyReported) {
                appendVaultNoticeOnce(
                    importClearNote, saved.vaultKind, saved.vaultKindKnown,
                    operationToken + ":clear"
                )
            }
            showVaultOutcomeSegments(
                joinGalleryMessages(
                    if (alreadyReported) null else importReport, importClearNote
                ),
                listOfNotNull(
                    importReport.takeIf { noticeSaved && !alreadyReported },
                    importClearNote.takeIf { !alreadyReported }
                ),
                saved.vaultKind, saved.vaultKindKnown,
                "A previous Vault import outcome was saved and will be shown when that Vault is unlocked."
            )
        }
    }

    fun vaultPermissionSlotAlive(orphan: VaultPendingPermissionResult): Boolean {
        // Executing/copy-done in this process is alive work, not an orphan.
        if (orphan.phase != VaultPendingPermissionResult.PHASE_PERMISSION &&
            VaultExecutionProcessKnowledge.isActive(orphan.token)
        ) return true
        val activity = context as? MainActivity ?: return false
        val kind = when (orphan.operation) {
            "copy" -> "private-vault-copy-permission"
            "move" -> "private-vault-move-permission"
            else -> "private-vault-source-delete"
        }
        return activity.isExternalPickerTokenCurrent(kind, orphan.token) &&
            !activity.externalPickerRestoredAfterProcessDeath(kind, orphan.token) &&
            !VaultSessionSecurityPolicy.shouldRejectPickerResult(
                orphan.startedAtElapsedRealtime,
                android.os.SystemClock.elapsedRealtime(),
                orphan.screenOffGeneration,
                currentVaultScreenOffSignal()
            )
    }

    /**
     * Verify an orphaned Vault permission request. Source-delete splits
     * ACTIVE/TRASHED/MISSING/UNKNOWN and clears Gallery proof only for
     * confirmed-removed MISSING originals.
     */
    fun verifyVaultPermissionOrphan(orphan: VaultPendingPermissionResult): String =
        if (orphan.operation == "source_delete") {
            val states = queryGalleryConsentStates(context, orphan.sourceUris)
            val proofClearFailed = states.filterValues {
                it == GalleryConsentFileState.MISSING
            }.keys.count { uri ->
                runCatching { factory.markGallerySourceRemoved(uri) }.isFailure
            }
            vaultSourceDeleteOutcomeMessage(
                importedCount = orphan.importedCount,
                states = states.values,
                unsupportedCount = orphan.unsupportedCount,
                proofClearFailed = proofClearFailed
            )
        } else when (orphan.phase) {
            VaultPendingPermissionResult.PHASE_COPY_DONE ->
                // Copy verified before interruption; no auto-delete or
                // auto-retry of the Vault entry removal.
                if (orphan.operation == "move") {
                    "A previous Gallery move copy was completed and retained" +
                        (orphan.exportedUri?.let { " at $it" } ?: "") +
                        ", but whether the Vault entry was removed could not be verified. Check Gallery and Vault before trying again; nothing was deleted or retried automatically."
                } else {
                    "A previous Gallery copy was completed and retained" +
                        (orphan.exportedUri?.let { " at $it" } ?: "") +
                        ". The encrypted Vault original is unchanged; check Gallery before copying again to avoid a duplicate."
                }
            VaultPendingPermissionResult.PHASE_EXECUTING ->
                "A previous Gallery ${orphan.operation} was interrupted while it was running. Whether the Gallery copy was completed" +
                    if (orphan.operation == "move") {
                        " and whether the Vault entry was removed"
                    } else {
                        ""
                    } +
                    " could not be verified; check Gallery and Vault before trying again, as retrying may create a duplicate. Nothing was deleted or retried automatically."
            else ->
                // Uncertain, not "not applied": Android may have granted the
                // permission and the copy/move may have run before the
                // interruption, so the user must check both sides first.
                "A previous Gallery ${orphan.operation} permission request was interrupted. Whether Android granted the permission and whether the ${orphan.operation} was applied could not be verified; check Gallery and Vault before trying again, as retrying may create a duplicate."
        }

    fun reconcileVaultPermissionOrphanClaimed(
        orphan: VaultPendingPermissionResult
    ): VaultOrphanReport {
        // Re-read inside the claim: a record replaced/cleared by the
        // other path must not be reported from the stale snapshot.
        val currentAtStart = VaultPendingPermissionStore(context).readAny()
        if (currentAtStart == null || currentAtStart.operation != orphan.operation ||
            currentAtStart.token != orphan.token
        ) {
            return VaultOrphanReport(
                false,
                "A previous Vault permission record changed before it could be reported, so it was not cleared or reported twice. Reopen Private Vault so the current record can be verified.",
                emptyList()
            )
        }
        if (orphan.reported || currentAtStart.reported ||
            vaultNoticeAlreadyReported(
                orphan.vaultKind, orphan.vaultKindKnown, orphan.token
            )
        ) {
            // Outcome was already reported; a failed clear left this
            // record behind. Retry only the discard, never re-report.
            val cleared = VaultPendingPermissionStore(context)
                .clear(orphan.operation, orphan.token)
            return VaultOrphanReport(
                cleared,
                if (cleared) {
                    ""
                } else {
                    "A previous Vault permission record whose outcome was already reported could not be discarded; restart the app, then try again."
                },
                emptyList()
            )
        }
        // Long source-delete verification: persist an interim outcome
        // (token tombstone on the final replace) before verifying, so
        // death during verify cannot lose or duplicate the report.
        val interimNotice = if (orphan.operation == "source_delete") {
            "A previous Vault source-delete outcome is being verified. Check Gallery and Vault before trying again."
        } else null
        if (interimNotice != null) {
            appendVaultNotice(
                interimNotice, orphan.vaultKind, orphan.vaultKindKnown
            )
        }
        val notice = verifyVaultPermissionOrphan(orphan)
        val current = VaultPendingPermissionStore(context).readAny()
        if (current == null || current.operation != orphan.operation ||
            current.token != orphan.token
        ) {
            return VaultOrphanReport(
                false,
                "A previous Vault permission record changed before it could be reported, so it was not cleared or reported twice. Reopen Private Vault so the current record can be verified.",
                emptyList()
            )
        }
        val noticeSaved = if (interimNotice != null) {
            replaceVaultNoticeSegmentOnce(
                interimNotice, notice, orphan.vaultKind,
                orphan.vaultKindKnown, orphan.token
            )
        } else {
            appendVaultNoticeOnce(
                notice, orphan.vaultKind, orphan.vaultKindKnown, orphan.token
            )
        }
        if (!noticeSaved) {
            return VaultOrphanReport(
                false,
                joinGalleryMessages(
                    notice,
                    "This outcome could not be saved for the next unlock, so the saved permission record was kept and will be verified again."
                ),
                emptyList()
            )
        }
        // Append succeeded: mark reported BEFORE clear as well, so any
        // death window retries only the discard.
        VaultPendingPermissionStore(context)
            .markReported(orphan.operation, orphan.token)
        val cleared = VaultPendingPermissionStore(context)
            .clear(orphan.operation, orphan.token)
        val clearNote = if (cleared) null else {
            "The saved permission record could not be discarded; its outcome has been reported and will not be reported again."
        }
        if (clearNote != null) {
            appendVaultNoticeOnce(
                clearNote, orphan.vaultKind, orphan.vaultKindKnown,
                orphan.token + ":clear"
            )
        }
        return VaultOrphanReport(
            cleared,
            joinGalleryMessages(notice, clearNote),
            listOfNotNull(notice, clearNote)
        )
    }

    /**
     * Reconcile an orphan: verify, re-read to confirm the same record is
     * still saved (no duplicate notice for a replacement), append the
     * unlock notice, and only then clear. Returns success to the notice
     * text; on failure the record is kept for the next reconciliation.
     */
    fun reconcileVaultPermissionOrphan(
        orphan: VaultPendingPermissionResult
    ): VaultOrphanReport {
        // Process-wide claim: entry and a launch guard can both see the
        // same orphan; only one verifies/reports it, the other is told
        // truthfully instead of duplicating or falsely blocking.
        val claimStore = VaultPendingPermissionStore(context)
        if (!claimStore.tryClaimReconcile(orphan.token)) {
            return VaultOrphanReport(
                false,
                "A previous Vault permission request is already being verified; its outcome will be reported once. Try again in a moment.",
                emptyList()
            )
        }
        try {
            return reconcileVaultPermissionOrphanClaimed(orphan)
        } finally {
            claimStore.releaseReconcileClaim(orphan.token)
        }
    }

    /**
     * Clear a permission record only after its outcome has been verified
     * and is being reported. On clear failure the record is marked
     * reported so orphan reconciliation retries only the discard.
     * Returns the note to join into the report, or null when cleared.
     */
    fun clearVaultPermissionRecordAfterReport(
        pendingResult: VaultPendingPermissionResult,
        label: String
    ): String? {
        if (VaultPendingPermissionStore(context)
                .clear(pendingResult.operation, pendingResult.token)
        ) {
            return null
        }
        val marked = VaultPendingPermissionStore(context)
            .markReported(pendingResult.operation, pendingResult.token)
        return if (marked) {
            "The saved $label record could not be discarded; its outcome has been reported and will not be reported again."
        } else {
            "The saved $label record could not be discarded or marked as reported; it will be verified again when Private Vault is reopened."
        }
    }

    /**
     * Persist an expired copy/move permission outcome in its own
     * Vault's unlock notice BEFORE it is shown/consumed. Locked or
     * different-kind sessions keep the notice for that Vault's unlock;
     * a matching unlocked session shows it now and consumes it.
     */
    fun reportExpiredVaultPermission(
        report: String?,
        vaultKind: VaultKind,
        vaultKindKnown: Boolean = true,
        token: String? = null,
        operation: String? = null,
        clear: () -> String?
    ) {
        val text = report?.takeIf { it.isNotBlank() } ?: run {
            // No outcome text: still clear only after a neutral
            // notice is saved, so nothing vanishes silently.
            val neutral =
                "A previous Vault permission request ended without a verified outcome. Check Vault and Gallery before trying again."
            val saved = appendVaultNoticeOnce(neutral, vaultKind, vaultKindKnown, token)
            if (saved && token != null && operation != null) {
                VaultPendingPermissionStore(context).markReported(operation, token)
            }
            val clearNote = if (saved) clear() else {
                "This outcome could not be saved, so the saved record was kept and will be reported again."
            }
            if (clearNote != null) {
                appendVaultNoticeOnce(
                    clearNote, vaultKind, vaultKindKnown,
                    token?.plus(":clear")
                )
            }
            showVaultOutcomeSegments(
                joinGalleryMessages(neutral, clearNote),
                listOfNotNull(neutral.takeIf { saved }, clearNote),
                vaultKind, vaultKindKnown,
                "A previous Vault permission outcome was saved and will be shown when that Vault is unlocked."
            )
            return
        }
        // Notice save BEFORE record clear; append failure keeps the
        // record/evidence and shows a neutral warning.
        val alreadyReported = vaultNoticeAlreadyReported(vaultKind, vaultKindKnown, token)
        val noticeSaved = appendVaultNoticeOnce(text, vaultKind, vaultKindKnown, token)
        if (noticeSaved && token != null && operation != null) {
            VaultPendingPermissionStore(context).markReported(operation, token)
        }
        val clearNote = if (noticeSaved) {
            clear()
        } else {
            "This outcome could not be saved, so the saved record was kept and will be reported again."
        }
        if (clearNote != null && !alreadyReported) {
            appendVaultNoticeOnce(
                clearNote, vaultKind, vaultKindKnown, token?.plus(":clear")
            )
        }
        showVaultOutcomeSegments(
            joinGalleryMessages(if (alreadyReported) null else text, clearNote),
            listOfNotNull(
                text.takeIf { noticeSaved && !alreadyReported },
                clearNote.takeIf { !alreadyReported }
            ),
            vaultKind, vaultKindKnown,
            "A previous Vault permission outcome was saved and will be shown when that Vault is unlocked."
        )
    }

    /**
     * Mismatch-callback orphan: provider verification runs on IO, not the
     * main thread; the report is joined into the current error when ready
     * and its unlock notice consumed because it is shown now.
     */
    fun reportVaultPermissionMismatch(mismatch: VaultPendingPermissionResult?) {
        if (mismatch == null) return
        if (vaultPermissionSlotAlive(mismatch)) {
            error = joinGalleryMessages(
                error,
                "A different previous Vault permission request is still pending and was not overwritten."
            )
            return
        }
        activityTaskScope.launch {
            val orphanReport = withContext(Dispatchers.IO) {
                reconcileVaultPermissionOrphan(mismatch)
            }
            if (orphanReport.full.isNotBlank()) {
                // Consume/show only in the matching live Vault session;
                // a Fake outcome must never leak into (or be consumed
                // by) an Original session, or vice versa.
                val mayShow = !isLiveAppLocked() && catalog != null &&
                    mismatch.vaultKindKnown &&
                    sessionVaultKind == mismatch.vaultKind
                if (mayShow) {
                    error = joinGalleryMessages(error, orphanReport.full)
                    orphanReport.segments.forEach { segment ->
                        removeVaultNoticeForDisplay(
                            segment, mismatch.vaultKind, mismatch.vaultKindKnown
                        )
                    }
                } else if (!orphanReport.cleared && !isLiveAppLocked()) {
                    error = joinGalleryMessages(
                        error,
                        "A previous Vault permission outcome could not be saved for its Vault's next unlock; its saved record was kept."
                    )
                } else if (!isLiveAppLocked()) {
                    error = joinGalleryMessages(
                        error,
                        "A previous Vault permission outcome was saved and will be shown when that Vault is unlocked."
                    )
                }
            }
        }
    }

    /**
     * Shared launch guard for copy/move/source-delete permission dialogs.
     * The single pending slot is never silently overwritten: corrupt
     * records are cleared and reported, a live request stays pending, and
     * an orphan is verified with its notice saved before clearing; only
     * then may the new dialog begin. Failure cancels the launch.
     */
    suspend fun guardVaultPermissionLaunch(newOperation: String): Boolean {
        val store = VaultPendingPermissionStore(context)
        val existing = store.readAny()
        return when (
            vaultPermissionLaunchDecision(
                hasCorruptRecord = store.hasCorruptRecord(),
                hasValidRecord = existing != null,
                slotAlive = existing?.let { vaultPermissionSlotAlive(it) } ?: false
            )
        ) {
            VaultPermissionLaunchDecision.PROCEED -> true
            VaultPermissionLaunchDecision.BLOCK_CORRUPT -> {
                reportCorruptVaultRecord("Vault permission operation") {
                    store.clearCorruptRecord()
                }
                false
            }
            VaultPermissionLaunchDecision.BLOCK_PENDING -> {
                error =
                    "A previous Vault ${existing!!.operation.replace('_', ' ')} permission request is still pending. Finish it before starting another; nothing was overwritten."
                false
            }
            VaultPermissionLaunchDecision.RECONCILE_ORPHAN_THEN_PROCEED -> {
                val orphan = existing!!
                // Provider verification on IO, never the main thread.
                val orphanReport = withContext(Dispatchers.IO) {
                    reconcileVaultPermissionOrphan(orphan)
                }
                if (!orphanReport.cleared) {
                    // Kind/session gate: a Fake/locked session never sees
                    // (or consumes) another kind's full report.
                    val mayShowFull = !isLiveAppLocked() && catalog != null &&
                        if (orphan.vaultKindKnown) {
                            sessionVaultKind == orphan.vaultKind
                        } else sessionVaultKind == VaultKind.ORIGINAL
                    error = joinGalleryMessages(
                        if (mayShowFull) orphanReport.full else
                            "A previous Vault permission outcome was saved and will be shown when that Vault is unlocked.",
                        "The new $newOperation permission request was not started."
                    )
                } else if (orphanReport.full.isNotBlank()) {
                    showVaultOutcomeSegments(
                        orphanReport.full,
                        orphanReport.segments,
                        orphan.vaultKind, orphan.vaultKindKnown,
                        "A previous Vault permission outcome was saved and will be shown when that Vault is unlocked."
                    )
                }
                orphanReport.cleared
            }
        }
    }

    // Orphan reconciliation: a persisted pending import/permission whose
    // slot is gone (callback lost with the old process) is reported truthfully
    // via the unlock notice instead of silently vanishing or being overwritten.
    LaunchedEffect(Unit) {
        val activity = context as? MainActivity
        val entryMessages = mutableListOf<String>()
        fun addEntryMessage(text: String?) {
            if (!text.isNullOrBlank()) entryMessages.add(text)
            if (entryMessages.isNotEmpty()) {
                message = entryMessages.distinct().joinToString(" ")
            }
        }
        // Generic notices are NOT consumed here: entry is normally
        // locked, and an unattributed outcome must wait for an unlock
        // (see the catalog effect below).
        if (vaultImportPendingStore.hasCorruptRecord()) {
            reportCorruptVaultRecord("Vault import") {
                vaultImportPendingStore.clearCorruptRecord()
            }
        }
        if (VaultPendingPermissionStore(context).hasCorruptRecord()) {
            reportCorruptVaultRecord("Vault permission operation") {
                VaultPendingPermissionStore(context).clearCorruptRecord()
            }
        }
        val orphanImport = vaultImportPendingStore.readAny()
        val importExpired = orphanImport != null &&
            VaultSessionSecurityPolicy.shouldRejectPickerResult(
                orphanImport.startedAtElapsedRealtime,
                android.os.SystemClock.elapsedRealtime(),
                orphanImport.screenOffGeneration,
                currentVaultScreenOffSignal()
            )
        val importOrphaned = orphanImport != null && vaultImportOperationToken == null &&
            (importExpired ||
                !(activity != null && orphanImport.source == "documents" &&
                    activity.isExternalPickerTokenCurrent(
                        "private-vault-files", orphanImport.pickerToken
                    ) && !activity.externalPickerRestoredAfterProcessDeath(
                        "private-vault-files", orphanImport.pickerToken
                    )))
        if (importOrphaned && orphanImport != null &&
            vaultImportPendingStore.tryClaimReconcile(orphanImport.operationToken)
        ) {
            try {
                // Re-read inside the claim; only one path reports it.
                val current = vaultImportPendingStore.read(orphanImport.operationToken)
                if (current != null) {
                    val processDeath = (current.source == "gallery" &&
                        VaultGalleryImportProcessKnowledge.knownOperationToken !=
                        current.operationToken) ||
                        (activity?.externalPickerRestoredAfterProcessDeath(
                            "private-vault-files", current.pickerToken
                        ) == true)
                    val screenOff = current.screenOffGeneration !=
                        currentVaultScreenOffSignal()
                    // Append the notice first; only then clear, so a
                    // failed notice save cannot silently lose it.
                    val noticeSaved = appendVaultNoticeOnce(
                        "A previous Vault import was interrupted before files were chosen" +
                            when {
                                processDeath -> " because the app was restarted"
                                screenOff -> " after the phone screen was turned off"
                                VaultSessionSecurityPolicy.hasPickerTimedOut(
                                    current.startedAtElapsedRealtime,
                                    android.os.SystemClock.elapsedRealtime()
                                ) -> " after the ten-minute limit expired"
                                else -> ""
                            } +
                            ". No files were imported. Unlock Private Vault and choose files again.",
                        current.vaultKind, current.vaultKindKnown,
                        current.operationToken
                    )
                    if (noticeSaved) {
                        if (!vaultImportPendingStore.clear(current.operationToken)) {
                            addEntryMessage(
                                "A previous Vault import record could not be discarded; it will be reported again without duplicating its notice."
                            )
                        }
                        showVaultGalleryPicker = false
                    } else {
                        addEntryMessage(
                            "A previous Vault import was interrupted, but its outcome could not be saved for the next unlock. The saved record was kept and will be verified again."
                        )
                    }
                }
            } finally {
                vaultImportPendingStore.releaseReconcileClaim(orphanImport.operationToken)
            }
        }
        val orphanPermission = VaultPendingPermissionStore(context).readAny()
        if (orphanPermission != null && !vaultPermissionSlotAlive(orphanPermission)) {
            val orphanReport = withContext(Dispatchers.IO) {
                reconcileVaultPermissionOrphan(orphanPermission)
            }
            if (!orphanReport.cleared) {
                val mayShowFull = !isLiveAppLocked() && catalog != null &&
                    if (orphanPermission.vaultKindKnown) {
                        sessionVaultKind == orphanPermission.vaultKind
                    } else sessionVaultKind == VaultKind.ORIGINAL
                addEntryMessage(
                    if (mayShowFull) orphanReport.full else
                        "A previous Vault permission outcome was saved and will be shown when that Vault is unlocked."
                )
            }
        }
    }

    // Generic (kind-unknown) notices: consume ONLY in an Original
    // session (Fake must never eat or see them), with neutral wording,
    // and warn if the clear failed so it may be shown again.
    LaunchedEffect(catalog, sessionVaultKind) {
        if (catalog != null && sessionVaultKind == VaultKind.ORIGINAL &&
            !isLiveAppLocked()
        ) {
            val store = PendingExpiredNoticeStore(context)
            store.consumeNoticeForDisplay(PendingExpiredNoticeStore.KEY_PRIVATE_VAULT)
                ?.let { saved ->
                    message = joinGalleryMessages(
                        message,
                        "A previous Vault operation outcome: $saved",
                        if (store.read(PendingExpiredNoticeStore.KEY_PRIVATE_VAULT) != null) {
                            "This outcome could not be removed from the saved notices and may be shown again."
                        } else null
                    )
                }
        }
    }

    var showFakeVaultSetup by remember { mutableStateOf(false) }
    var fakePassword by remember { mutableStateOf("") }
    var fakePasswordConfirmation by remember { mutableStateOf("") }
    var showFakePassword by remember { mutableStateOf(false) }
    var pendingRecoveryUri by remember { mutableStateOf<Uri?>(null) }
    var pendingRecoveryIsLocalFolder by remember { mutableStateOf(false) }
    var telegramRecoveryCandidates by remember { mutableStateOf<List<Pair<String, TelegramVaultChannelCandidate>>>(emptyList()) }
    var selectedTelegramRecoveryCandidate by remember { mutableStateOf<Pair<String, TelegramVaultChannelCandidate>?>(null) }
    var showTelegramRecoveryCandidates by remember { mutableStateOf(false) }
    var showTelegramRecoveryPassword by remember { mutableStateOf(false) }
    var telegramRecoveryPassword by remember { mutableStateOf("") }
    var localBackupState by remember { mutableStateOf(LocalVaultBackupStatus(context).state()) }
    var localBackupError by remember { mutableStateOf(LocalVaultBackupStatus(context).error()) }
    var localBackupReconnectUri by remember { mutableStateOf<Uri?>(null) }
    val localBackupWork = remember(context) {
        WorkManager.getInstance(context).getWorkInfosForUniqueWorkLiveData(
            "habib_storage_original_vault_local_incremental_backup"
        )
    }
    DisposableEffect(localBackupWork) {
        val observer = Observer<List<WorkInfo>> { workInfos ->
            val latest = workInfos.lastOrNull()
            val durableStatus = LocalVaultBackupStatus(context)
            localBackupState = when (latest?.state) {
                WorkInfo.State.ENQUEUED, WorkInfo.State.BLOCKED -> LocalVaultBackupStatus.STATE_PENDING
                WorkInfo.State.RUNNING -> LocalVaultBackupStatus.STATE_RUNNING
                // WorkManager keeps historical SUCCEEDED records. Only the durable
                // backup status written after manifest verification may claim freshness.
                WorkInfo.State.SUCCEEDED -> durableStatus.state()
                WorkInfo.State.FAILED -> LocalVaultBackupStatus.STATE_ERROR
                else -> durableStatus.state()
            }
            localBackupError = durableStatus.error()
        }
        localBackupWork.observeForever(observer)
        onDispose { localBackupWork.removeObserver(observer) }
    }
    var showRecoveryPasswordDialog by remember { mutableStateOf(false) }
    var recoveryPassword by remember { mutableStateOf("") }
    var backupRecoveryCode by remember { mutableStateOf<String?>(null) }
    var recoveredVaultPassword by remember { mutableStateOf<String?>(null) }
    // Keep decrypted thumbnail files for the whole unlocked Vault screen session.
    // LazyColumn may dispose off-screen rows; this cache prevents decrypting them again on return.
    val thumbnailCache = remember { mutableStateMapOf<String, java.io.File>() }
    val previewBitmapCache = remember { VaultPreviewBitmapMemoryCache(16 * 1024 * 1024) }
    val videoPosterCache = remember { VaultPreviewBitmapMemoryCache(4 * 1024 * 1024) }
    var previewPrefetchJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }

    fun clearVaultThumbnails() {
        thumbnailCache.values.toList().forEach(factory::releasePreviewFile)
        thumbnailCache.clear()
    }

    val lockVault: () -> Unit = {
        // Clear only clipboard values that this Vault UI placed there; preserve unrelated user content.
        runCatching {
            val clipboard = context.getSystemService(android.content.ClipboardManager::class.java)
            val label = clipboard?.primaryClipDescription?.label?.toString()
            if (label == "Vault recovery code" || label == "Recovered Vault password") {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) clipboard?.clearPrimaryClip()
                else clipboard?.setPrimaryClip(android.content.ClipData.newPlainText("", ""))
            }
        }
        previewPrefetchJob?.cancel()
        previewPrefetchJob = null
        clearVaultThumbnails()
        previewContentFile?.let(factory::releasePreviewFile)
        previewContentFile = null
        previewFile = null
        previewPassword = ""
        password = ""
        passwordConfirmation = ""
        recoveryPassword = ""
        backupRecoveryCode = null
        recoveredVaultPassword = null
        telegramRecoveryPassword = ""
        fakePassword = ""
        fakePasswordConfirmation = ""
        showPassword = false
        showFakePassword = false
        showRecoveryPasswordDialog = false
        showTelegramRecoveryPassword = false
        showTelegramRecoveryCandidates = false
        showFakeVaultSetup = false
        pendingRecoveryUri = null
        pendingRecoveryIsLocalFolder = false
        TelegramCloudGallerySessionHolder.clear(context)
        sessionPassphrase = clearVaultSessionPassphrase(sessionPassphrase)
        // Remember the pre-lock session kind for disposal: after a
        // manual lock the shown notice was re-appended for the next
        // unlock, so disposal must re-append again (a no-op when it
        // already succeeded, a retry when it failed) and must never
        // acknowledge/eat it or duplicate it.
        if (sessionVaultKind != null) {
            noticeSessionKindBeforeLock = sessionVaultKind
        }
        sessionVaultKind = null
        catalog = null
        connectedCloudAccounts = emptyList()
        currentFolder = null
        showRecycleBin = false
        fileToPurge = null
        showEmptyRecycleBinConfirmation = false
        // Displayed-but-unacknowledged notices survive the lock; a
        // failed re-append persists a warning and is never silent.
        val reappended = listOf(
            pendingUnlockNoticeStore.reappendShownOrWarn(VaultKind.ORIGINAL),
            pendingUnlockNoticeStore.reappendShownOrWarn(VaultKind.FAKE),
            PendingExpiredNoticeStore(context)
                .reappendShownOrWarn(PendingExpiredNoticeStore.KEY_PRIVATE_VAULT)
        ).all { it }
        message = if (reappended) null else
            "A previous Vault outcome could not be saved again after it was shown, so it may be shown again at the next unlock."
        error = null
        showLockConfirmation = false
        fileToDelete = null
        folderToDelete = null
        pendingSourceDeleteUris = emptyList()
        pendingSourceDeleteImportedCount = 0
        pendingSourceDeleteUnsupportedCount = 0
        pendingUris.forEach { VaultInstalledAppArchiveFiles.deleteFromUri(context.cacheDir, it) }
        pendingUris = emptyList()
        // Keep an external picker token until Android returns its callback. Otherwise
        // screen-off would clear the deadline and a late selection could look fresh.
        val awaitingExternalPickerResult =
            (context as? MainActivity)?.isExternalPickerInProgress == true
        if (!awaitingExternalPickerResult) {
            // A later correct-password unlock is a new session. Never carry the previous
            // screen-off generation or an expired picker/import deadline into it.
            vaultPickerStartedAt = 0L
            vaultImportStartedAt = 0L
            vaultPickerScreenOffAtStart = currentVaultScreenOffSignal()
        }
        permissionDialogStartedAt = 0L
        permissionDialogScreenOffAtStart = currentVaultScreenOffSignal()
        deleteConfirmationStartedAt = 0L
        deleteConfirmationScreenOffAtStart = currentVaultScreenOffSignal()
        showVaultGalleryPicker = false
        pendingGalleryCopyFile = null
        pendingGalleryMoveFile = null
        fileToMoveToGallery = null
        fileToBackup = null
        fileToDownload = null
        selectedCloudGalleryAccountId = null
        showDestinationDialog = false
        showCreateFolderDialog = false
        showFolderBarMenu = false
        showBackupDetailsDialog = false
        showExistingLocalBackupWarning = false
        showLocalBackupSetupPrompt = false
        showPasswordDialog = false
        showLockConfirmation = false
        showVaultGalleryPicker = false
        showRecoveryPasswordDialog = false
        showTelegramRecoveryCandidates = false
        showTelegramRecoveryPassword = false
        showFakeVaultSetup = false
        showPreviewPassword = false
        previewing = false
        previewError = null
        fileToRename = null
        renamedFileName = ""
        fileRenameDialogError = null
        folderToRename = null
        renamedFolderName = ""
        folderRenameDialogError = null
        createFolderDialogError = null
        pendingLocalBackupTreeUri = null
        localBackupReconnectUri = null
    }

    fun lockVaultIfScreenOffDuringOperation(screenOffAtStart: Int): Boolean {
        if (!VaultSessionSecurityPolicy.shouldLockAfterOperation(screenOffAtStart, currentVaultScreenOffSignal())) {
            return false
        }
        // Preserve any already-reported outcome/restore warning across
        // the lock instead of overwriting it with the generic message.
        val previousMessage = message
        val previousError = error
        lockVault()
        showPasswordDialog = true
        message = joinGalleryMessages(
            previousMessage, previousError,
            "The phone screen was turned off during this operation. Unlock Private Vault again before viewing its contents."
        )
        return true
    }

    /**
     * Begin one named Vault permission dialog in the shared external-picker
     * slot. Returns its launch token, or null when the dialog must not open
     * (no MainActivity, or a previous picker/consent still owns the slot).
     * A failed begin overwrites no pending state or deadline evidence.
     */
    fun beginVaultPermissionDialog(
        pickerKind: String,
        startedAtElapsedRealtime: Long? = null,
        screenOffGenerationAtStart: Int? = null
    ): String? {
        val activity = context as? MainActivity ?: return null
        val token = runCatching { activity.beginExternalPicker(pickerKind) }.getOrNull()
            ?: return null
        permissionDialogStartedAt = startedAtElapsedRealtime
            ?: android.os.SystemClock.elapsedRealtime()
        permissionDialogScreenOffAtStart = screenOffGenerationAtStart
            ?: activity.vaultScreenOffSignal
        permissionDialogUnlockGenerationAtStart = vaultUnlockGeneration
        return token
    }

    fun vaultPermissionPickerKind(operation: String): String = when (operation) {
        "copy" -> "private-vault-copy-permission"
        "move" -> "private-vault-move-permission"
        else -> "private-vault-source-delete"
    }

    /**
     * Peek expiry WITHOUT clearing the picker session or locking, so the
     * caller persists its outcome notice (token tombstone) first.
     */
    fun peekVaultPermissionDialog(pendingResult: VaultPendingPermissionResult): Boolean {
        val pickerKind = vaultPermissionPickerKind(pendingResult.operation)
        val activity = context as? MainActivity
        val slotExpired = activity == null ||
            activity.peekExternalPickerExpiry(pickerKind, pendingResult.token).expired
        return slotExpired || VaultSessionSecurityPolicy.shouldRejectPickerResult(
            pendingResult.startedAtElapsedRealtime,
            android.os.SystemClock.elapsedRealtime(),
            pendingResult.screenOffGeneration,
            currentVaultScreenOffSignal()
        )
    }

    /**
     * Commit after the notice is persisted: clear the exact session and
     * lock only when this callback's own unlock generation is still
     * current (a fresh unlock is never locked by a stale callback;
     * unknown generation 0 never locks either).
     */
    fun commitVaultPermissionDialog(
        pendingResult: VaultPendingPermissionResult,
        expired: Boolean
    ) {
        val pickerKind = vaultPermissionPickerKind(pendingResult.operation)
        (context as? MainActivity)?.commitFinishExternalPicker(
            pickerKind, pendingResult.token
        )
        if (permissionDialogStartedAt == pendingResult.startedAtElapsedRealtime) {
            permissionDialogStartedAt = 0L
        }
        if (expired && pendingResult.unlockGenerationAtStart > 0 &&
            shouldLockVaultForExpiredPermissionCallback(
                pendingResult.unlockGenerationAtStart, vaultUnlockGeneration
            )
        ) {
            lockVault()
            showPasswordDialog = true
        }
    }

    fun deleteConfirmationExpired(): Boolean {
        // Persisted evidence survives process death, when the in-memory
        // started-at resets and would otherwise lose the cause.
        val evidence = PendingPickerLaunchEvidenceStore(context)
        val evidenceBound = deleteConfirmationToken != null &&
            evidence.token("vault-delete-confirmation") == deleteConfirmationToken &&
            evidence.vaultKind(
                "vault-delete-confirmation", deleteConfirmationToken
            ) == deleteConfirmationVaultKindAtStart &&
            evidence.unlockGeneration(
                "vault-delete-confirmation", deleteConfirmationToken
            ) == deleteConfirmationUnlockGenerationAtStart
        val startedAt = deleteConfirmationStartedAt.takeIf { it > 0L }
            ?: evidence.startedAtElapsedRealtime("vault-delete-confirmation")
        val screenOffAtStart = if (deleteConfirmationStartedAt > 0L) {
            deleteConfirmationScreenOffAtStart
        } else {
            evidence.screenOffGeneration("vault-delete-confirmation")
                ?: deleteConfirmationScreenOffAtStart
        }
        // No/mismatched evidence fails closed: never delete on a
        // confirmation whose token/kind/generation cannot be verified.
        val timedOut = !evidenceBound ||
            VaultSessionSecurityPolicy.shouldRejectPickerResult(
            startedAt,
            android.os.SystemClock.elapsedRealtime(),
            screenOffAtStart,
            currentVaultScreenOffSignal()
        )
        if (timedOut) {
            val screenOff = screenOffAtStart != currentVaultScreenOffSignal()
            val processDeath = evidenceBound &&
                VaultDeleteConfirmationProcessKnowledge.knownToken !=
                    deleteConfirmationToken
            // Cause only from bound evidence; unknown evidence gets
            // neutral wording, never a guessed cause.
            val expiryMessage = "The delete confirmation expired" +
                when {
                    !evidenceBound -> " or was interrupted"
                    processDeath -> " because the app was restarted"
                    screenOff -> " after the phone screen was turned off"
                    VaultSessionSecurityPolicy.hasPickerTimedOut(
                        startedAt, android.os.SystemClock.elapsedRealtime()
                    ) -> " after ten minutes"
                    else -> " or was interrupted"
                } +
                ". Nothing was deleted. Unlock Private Vault again before deleting anything."
            val noticeKind = if (evidenceBound) {
                runCatching {
                    VaultKind.valueOf(deleteConfirmationVaultKindAtStart)
                }.getOrNull()
            } else null
            val noticeSaved = appendVaultNoticeOnce(
                expiryMessage, noticeKind ?: VaultKind.ORIGINAL,
                noticeKind != null, deleteConfirmationToken
            )
            // Append BEFORE evidence/state clear; a failed append
            // keeps the evidence so the outcome is reported again.
            if (!noticeSaved) {
                message = joinGalleryMessages(
                    message, expiryMessage,
                    "This outcome could not be saved, so the saved confirmation evidence was kept and will be reported again."
                )
                return true
            }
            evidence.clearIfToken(
                "vault-delete-confirmation", deleteConfirmationToken
            )
            deleteConfirmationStartedAt = 0L
            if (evidenceBound && deleteConfirmationUnlockGenerationAtStart > 0 &&
                shouldLockVaultForExpiredPermissionCallback(
                    deleteConfirmationUnlockGenerationAtStart, vaultUnlockGeneration
                )
            ) {
                lockVault()
                showPasswordDialog = true
                // Saved notice shows after unlock.
            } else {
                showVaultOutcomeSegments(
                    expiryMessage, listOf(expiryMessage),
                    noticeKind ?: VaultKind.ORIGINAL, noticeKind != null,
                    "A previous Vault delete-confirmation outcome was saved and will be shown when that Vault is unlocked."
                )
            }
        }
        return timedOut
    }

    /** Cancel persists its message BEFORE evidence/state clear. */
    fun cancelVaultDeleteConfirmation(clearState: () -> Unit) {
        if (deleteConfirmationExpired()) return
        val token = deleteConfirmationToken
        val kind = deleteConfirmationVaultKindAtStart.takeIf { it.isNotBlank() }
            ?.let { runCatching { VaultKind.valueOf(it) }.getOrNull() }
        val report = "Delete confirmation was cancelled. Nothing was deleted."
        // Token-less cancel still de-duplicates per confirmation
        // episode (deterministic marker), never a plain re-append.
        val episodeToken = token?.let { it + ":cancel" }
            ?: deterministicNoticeToken(
                "vault-delete-cancel",
                deleteConfirmationStartedAt.toString(),
                deleteConfirmationScreenOffAtStart.toString(),
                deleteConfirmationVaultKindAtStart,
                report
            )
        val saved = appendVaultNoticeOnce(
            report, kind ?: VaultKind.ORIGINAL, kind != null, episodeToken
        )
        if (!saved) {
            error = joinGalleryMessages(
                report,
                "This outcome could not be saved, so the confirmation was kept open; try cancelling again."
            )
            return
        }
        if (token != null) {
            PendingPickerLaunchEvidenceStore(context)
                .clearIfToken("vault-delete-confirmation", token)
        }
        clearState()
        showVaultOutcomeSegments(
            report, listOf(report), kind ?: VaultKind.ORIGINAL, kind != null,
            "A previous Vault outcome was saved and will be shown when that Vault is unlocked."
        )
    }

    LaunchedEffect(fileToDelete, fileToPurge, folderToDelete, showEmptyRecycleBinConfirmation) {
        val identity = listOfNotNull(
            fileToDelete?.let { "delete:${it.fileId}" },
            fileToPurge?.let { "purge:${it.fileId}" },
            folderToDelete?.let { "folder:$it" },
            if (showEmptyRecycleBinConfirmation) "empty-recycle-bin" else null
        ).joinToString("|").takeIf { it.isNotBlank() }
        if (identity != null) {
            val evidence = PendingPickerLaunchEvidenceStore(context)
            if (deleteConfirmationToken == identity &&
                evidence.token("vault-delete-confirmation") == identity
            ) {
                // Rotation/re-entry of the SAME confirmation: restore
                // the original deadline instead of extending it or
                // misreporting process death.
                deleteConfirmationStartedAt =
                    evidence.startedAtElapsedRealtime("vault-delete-confirmation")
                deleteConfirmationScreenOffAtStart =
                    evidence.screenOffGeneration("vault-delete-confirmation")
                        ?: deleteConfirmationScreenOffAtStart
            } else {
                deleteConfirmationToken = identity
                VaultDeleteConfirmationProcessKnowledge.knownToken = identity
                deleteConfirmationStartedAt = android.os.SystemClock.elapsedRealtime()
                deleteConfirmationScreenOffAtStart = currentVaultScreenOffSignal()
                // Session-bound: never guess Original when kind unknown.
                deleteConfirmationVaultKindAtStart =
                    sessionVaultKind?.name ?: ""
                deleteConfirmationUnlockGenerationAtStart = vaultUnlockGeneration
                evidence.save(
                    "vault-delete-confirmation",
                    deleteConfirmationScreenOffAtStart,
                    deleteConfirmationStartedAt,
                    token = identity,
                    vaultKind = deleteConfirmationVaultKindAtStart.takeIf { it.isNotBlank() },
                    unlockGeneration = deleteConfirmationUnlockGenerationAtStart
                )
            }
        } else {
            deleteConfirmationStartedAt = 0L
            deleteConfirmationToken = null
            PendingPickerLaunchEvidenceStore(context)
                .clear("vault-delete-confirmation")
        }
    }

    fun launchVaultExternalPicker(
        pickerKind: String,
        failureMessage: String,
        saveToken: (String?) -> Unit,
        launch: () -> Unit
    ) {
        val activity = context as? MainActivity
        var launchedToken: String? = null
        val failure = if (activity != null) {
            activity.launchExternalPickerSafelyWithToken(pickerKind) { token ->
                launchedToken = token
                // Session-bound picker: unknown kind stays unknown.
                vaultPickerVaultKindAtStart = sessionVaultKind?.name ?: ""
                vaultPickerUnlockGenerationAtStart = vaultUnlockGeneration
                vaultPickerStartedAt = android.os.SystemClock.elapsedRealtime()
                vaultPickerScreenOffAtStart = currentVaultScreenOffSignal()
                // Launch-captured evidence bound to this token: a stale
                // callback must never infer its kind from whatever the
                // current variables hold by then.
                PendingPickerLaunchEvidenceStore(context).save(
                    pickerKind,
                    vaultPickerScreenOffAtStart,
                    vaultPickerStartedAt,
                    token = token,
                    vaultKind = vaultPickerVaultKindAtStart.takeIf { it.isNotBlank() },
                    unlockGeneration = vaultUnlockGeneration
                )
                lastVaultPickerScreenOffMessageGeneration = -1
                saveToken(token)
                launch()
            }
        } else {
            IllegalStateException("The picker needs the main app screen. Nothing was opened.")
        }
        if (failure != null) {
            // Persist the launch-failure outcome BEFORE clearing the
            // session/evidence; a failed append keeps the evidence.
            val report = "$failureMessage: ${failure.message ?: "Unknown error"}"
            val kind = vaultPickerVaultKindAtStart.takeIf { it.isNotBlank() }
                ?.let { runCatching { VaultKind.valueOf(it) }.getOrNull() }
            val noticeSaved = if (launchedToken != null) {
                appendVaultNoticeOnce(
                    report, kind ?: VaultKind.ORIGINAL, kind != null, launchedToken
                )
            } else false
            if (launchedToken != null && noticeSaved) {
                activity?.commitFinishExternalPicker(pickerKind, launchedToken)
                PendingPickerLaunchEvidenceStore(context)
                    .clearIfToken(pickerKind, launchedToken)
                saveToken(null)
                vaultPickerStartedAt = 0L
                vaultImportStartedAt = 0L
                pendingUris = emptyList()
            }
            error = joinGalleryMessages(
                report,
                if (launchedToken != null && !noticeSaved) {
                    "This outcome could not be saved, so the saved picker evidence was kept and will be reported again."
                } else null
            )
            if (noticeSaved && kind != null && catalog != null &&
                sessionVaultKind == kind && !isLiveAppLocked()
            ) {
                removeVaultNoticeForDisplay(report, kind, true)
            } else if (noticeSaved && kind == null && catalog != null &&
                sessionVaultKind == VaultKind.ORIGINAL && !isLiveAppLocked()
            ) {
                removeVaultNoticeForDisplay(report, VaultKind.ORIGINAL, false)
            }
        }
    }

    fun finishVaultExternalPicker(
        selectedItemCount: Int,
        selectedItemLabel: String,
        pickerKind: String,
        pickerToken: String?
    ): Boolean {
        val pickerActivity = context as? MainActivity ?: return true
        val savedImport = if (pickerKind == "private-vault-files") {
            vaultImportPendingStore.read(vaultImportOperationToken)
        } else null
        if (pickerKind == "private-vault-files" && savedImport == null) {
            // Persist a generic outcome before committing the session;
            // the documents callback adds corrupt/mismatch detail.
            if (pickerActivity.isExternalPickerTokenCurrent(pickerKind, pickerToken)) {
                val generic = "An expired Vault file-picker result was discarded because no matching saved import was found. No files were imported by this callback."
                val kind = PendingPickerLaunchEvidenceStore(context)
                    .vaultKind(pickerKind, pickerToken)
                    ?.let { runCatching { VaultKind.valueOf(it) }.getOrNull() }
                val savedNotice = appendVaultNoticeOnce(
                    generic, kind ?: VaultKind.ORIGINAL, kind != null, pickerToken
                )
                if (savedNotice) {
                    pickerActivity.commitFinishExternalPicker(pickerKind, pickerToken)
                    PendingPickerLaunchEvidenceStore(context)
                        .clearIfToken(pickerKind, pickerToken)
                    showVaultOutcomeSegments(
                        generic, listOf(generic),
                        kind ?: VaultKind.ORIGINAL, kind != null,
                        "A previous Vault picker outcome was saved and will be shown when that Vault is unlocked."
                    )
                }
            }
            return true
        }
        if (!pickerActivity.isExternalPickerTokenCurrent(pickerKind, pickerToken) ||
            (pickerKind == "private-vault-files" &&
                savedImport?.pickerToken != pickerToken)
        ) {
            // Stale/tokenless callback: never silent, never consume a
            // newer token. Save a generic expired notice (kind-bound
            // when the launch kind is known) and show it if this
            // session may see it.
            val generic = "An expired Vault picker result was discarded because it no longer matched the current request. Nothing was changed; unlock Private Vault and choose again."
            val kind = PendingPickerLaunchEvidenceStore(context)
                .vaultKind(pickerKind, pickerToken)
                ?.let { runCatching { VaultKind.valueOf(it) }.getOrNull() }
            val savedNotice = appendVaultNoticeOnce(
                generic, kind ?: VaultKind.ORIGINAL, kind != null, pickerToken
            )
            if (savedNotice) {
                showVaultOutcomeSegments(
                    generic, listOf(generic),
                    kind ?: VaultKind.ORIGINAL, kind != null,
                    "A previous Vault picker outcome was saved and will be shown when that Vault is unlocked."
                )
            } else if (!isLiveAppLocked()) {
                message = joinGalleryMessages(
                    message, generic,
                    "This outcome could not be saved for the next unlock."
                )
            }
            return true
        }
        val screenOffGenerationAtStart = savedImport?.screenOffGeneration ?: vaultPickerScreenOffAtStart
        // Corrupt kind evidence fails closed: no notice is attributed to
        // either Vault instead of defaulting a Fake notice to Original.
        val noticeVaultKind = savedImport?.takeIf { it.vaultKindKnown }?.vaultKind
            ?: PendingPickerLaunchEvidenceStore(context)
                .vaultKind(pickerKind, pickerToken)
                ?.let { runCatching { VaultKind.valueOf(it) }.getOrNull() }
        val startedAt = savedImport?.startedAtElapsedRealtime ?: vaultPickerStartedAt
        val unlockGenerationAtStart = savedImport?.unlockGenerationAtStart
            ?.takeIf { it > 0 }
            ?: PendingPickerLaunchEvidenceStore(context)
                .unlockGeneration(pickerKind, pickerToken)?.takeIf { it > 0 }
            // Unknown generation: never lock a fresh session on a guess.
            ?: VaultSessionSecurityPolicy.UNKNOWN_UNLOCK_GENERATION
        val screenWasTurnedOff = VaultSessionSecurityPolicy.shouldLockAfterOperation(
            screenOffGenerationAtStart,
            currentVaultScreenOffSignal()
        )
        val processDeath = pickerActivity.externalPickerRestoredAfterProcessDeath(
            pickerKind, pickerToken
        )
        // Peek only: session/evidence clear after the outcome persists.
        val peek = pickerActivity.peekExternalPickerExpiry(pickerKind, pickerToken)
        val appExpired = peek.expired
        val vaultExpired = VaultSessionSecurityPolicy.shouldRejectPickerResult(
            startedAt,
            android.os.SystemClock.elapsedRealtime(),
            screenOffGenerationAtStart,
            currentVaultScreenOffSignal()
        )
        val expired = appExpired || vaultExpired
        if (!expired) {
            pickerActivity.commitFinishExternalPicker(pickerKind, pickerToken)
            PendingPickerLaunchEvidenceStore(context)
                .clearIfToken(pickerKind, pickerToken)
            when (pickerKind) {
                "private-vault-files" -> vaultFilesPickerToken = null
                "private-vault-phone-folder" -> phoneExportFolderPickerToken = null
                "private-vault-recovery-backup" -> recoveryBackupPickerToken = null
                "private-vault-recovery-restore" -> recoveryRestorePickerToken = null
                "private-vault-local-recovery-folder" -> localRecoveryFolderPickerToken = null
            }
            vaultPickerStartedAt = 0L
            if (pickerKind == "private-vault-files") {
                savedImport?.let { vaultImportPendingStore.clear(it.operationToken) }
                vaultImportOperationToken = null
                vaultImportStartedAt = 0L
            }
            return false
        }
        if (screenWasTurnedOff) {
            lastVaultPickerScreenOffMessageGeneration = currentVaultScreenOffSignal()
        }
        val expiryMessage = vaultPickerExpiryMessage(
            VaultSessionSecurityPolicy.pickerExpiryCause(
                processDeath = processDeath,
                screenOff = screenWasTurnedOff,
                startedAtElapsedRealtime = startedAt,
                nowElapsedRealtime = android.os.SystemClock.elapsedRealtime(),
                evidenceKnown = startedAt > 0L || processDeath || screenWasTurnedOff
            ).toVaultPickerExpiryCause(),
            selectedItemCount,
            selectedItemLabel
        )
        // Notice saved BEFORE the pending record is cleared; a failed
        // save keeps the record for orphan reconciliation.
        val reportToken = savedImport?.operationToken ?: pickerToken
        val alreadyReported = vaultNoticeAlreadyReported(
            noticeVaultKind ?: VaultKind.ORIGINAL,
            noticeVaultKind != null, reportToken, expiryMessage
        )
        val noticeSaved = appendVaultNoticeOnce(
            expiryMessage, noticeVaultKind ?: VaultKind.ORIGINAL,
            noticeVaultKind != null, reportToken
        )
        var clearNote: String? = null
        if (pickerKind == "private-vault-files" && savedImport != null) {
            if (noticeSaved) {
                if (!vaultImportPendingStore.clear(savedImport.operationToken)) {
                    clearNote = "The saved Vault import record could not be discarded; it will be reported again without duplicating its notice."
                }
            } else {
                clearNote = "This outcome could not be saved for the next unlock, so the saved import record was kept and will be reported again."
            }
        }
        // Clear-note segment persists before ANY session/evidence/UI
        // token state clears; its append failure keeps all of them
        // (and the record, when its clear failed) for reconciliation.
        var clearNoteSaved = clearNote == null
        if (clearNote != null) {
            clearNoteSaved = appendVaultNoticeOnce(
                clearNote, noticeVaultKind ?: VaultKind.ORIGINAL,
                noticeVaultKind != null, reportToken?.plus(":clear")
            )
        }
        if (noticeSaved && clearNoteSaved) {
            pickerActivity.commitFinishExternalPicker(pickerKind, pickerToken)
            PendingPickerLaunchEvidenceStore(context)
                .clearIfToken(pickerKind, pickerToken)
            when (pickerKind) {
                "private-vault-files" -> vaultFilesPickerToken = null
                "private-vault-phone-folder" -> phoneExportFolderPickerToken = null
                "private-vault-recovery-backup" -> recoveryBackupPickerToken = null
                "private-vault-recovery-restore" -> recoveryRestorePickerToken = null
                "private-vault-local-recovery-folder" -> localRecoveryFolderPickerToken = null
            }
            vaultPickerStartedAt = 0L
            if (pickerKind == "private-vault-files" && savedImport != null) {
                vaultImportOperationToken = null
                vaultImportStartedAt = 0L
            }
        }
        val fullMessage = joinGalleryMessages(
            if (alreadyReported) null else expiryMessage, clearNote
        )
        if (unlockGenerationAtStart > 0 &&
            shouldLockVaultForExpiredPermissionCallback(
                unlockGenerationAtStart, vaultUnlockGeneration
            )
        ) {
            lockVault()
            showPasswordDialog = true
            // Saved segments show after unlock; show now only the
            // part that could not be saved (never kind text on the
            // locked screen when it was saved).
            if (!noticeSaved || !clearNoteSaved) message = fullMessage
        } else {
            showVaultOutcomeSegments(
                fullMessage,
                listOfNotNull(
                    expiryMessage.takeIf { noticeSaved && !alreadyReported },
                    clearNote.takeIf { !alreadyReported }
                ),
                noticeVaultKind ?: VaultKind.ORIGINAL, noticeVaultKind != null,
                "A previous Vault picker outcome was saved and will be shown when that Vault is unlocked."
            )
        }
        return true
    }

    val phoneExportFolderPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        val pickerExpired = finishVaultExternalPicker(if (uri != null) 1 else 0, "folder", "private-vault-phone-folder", phoneExportFolderPickerToken ?: (context as? MainActivity)?.currentExternalPickerToken("private-vault-phone-folder"))
        if (!pickerExpired && uri != null) {
            val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            val permission = runCatching { context.contentResolver.takePersistableUriPermission(uri, flags) }
            if (permission.isFailure) {
                error = permission.exceptionOrNull()?.message
                    ?: "Android could not keep permission for the selected phone folder."
            } else {
                val displayName = DocumentFile.fromTreeUri(context, uri)?.name ?: "Selected folder"
                runCatching {
                    downloadLocationRepository.saveLocation(uri, displayName)
                    savedDownloadLocation = downloadLocationRepository.getLocation()
                    message = "Phone save location set to $displayName."
                }.onFailure { failure ->
                    error = failure.message ?: "Could not save the selected phone folder."
                }
            }
        }
    }

    LaunchedEffect(currentVaultScreenOffSignal()) {
        val currentGeneration = currentVaultScreenOffSignal()
        if (VaultSessionSecurityPolicy.shouldPromptForPasswordAfterScreenOff(
                hasVault = factory.hasVault(),
                screenOffGeneration = currentGeneration
            )) {
            val externalPickerOpen =
                (context as? MainActivity)?.isExternalPickerInProgress == true
            val galleryPickerOpen = showVaultGalleryPicker
            val callbackAlreadyReported =
                lastVaultPickerScreenOffMessageGeneration == currentGeneration
            val hadPendingImport = VaultSessionSecurityPolicy.shouldInvalidatePendingImportAfterScreenOff(
                hasPendingImports = pendingUris.isNotEmpty() ||
                    vaultImportStartedAt > 0L || vaultPickerStartedAt > 0L,
                pendingScreenOffGeneration = vaultPickerScreenOffAtStart,
                currentScreenOffGeneration = currentGeneration
            )
            if (catalog != null && VaultSessionSecurityPolicy.shouldLockOnScreenOff(isVaultUnlocked = true)) {
                lockVault()
            } else if (!externalPickerOpen) {
                pendingUris = emptyList()
                vaultImportStartedAt = 0L
                vaultPickerStartedAt = 0L
                vaultPickerScreenOffAtStart = currentGeneration
            }
            var galleryNoticeSaved = false
            if (galleryPickerOpen) {
                showVaultGalleryPicker = false
                // Persist the outcome kind-bound BEFORE clearing, then
                // free the pending import so the next Gallery import is
                // not wedged behind its own guard after unlock.
                val galleryRecord = vaultImportPendingStore
                    .read(vaultImportOperationToken)
                    ?.takeIf { it.source == "gallery" }
                if (galleryRecord != null) {
                    galleryNoticeSaved = appendVaultNoticeOnce(
                        vaultGalleryCancelMessage(VaultPickerExpiryCause.SCREEN_OFF),
                        galleryRecord.vaultKind, galleryRecord.vaultKindKnown,
                        galleryRecord.operationToken
                    )
                    if (galleryNoticeSaved &&
                        !vaultImportPendingStore.clear(galleryRecord.operationToken)
                    ) {
                        // Clear failed: tombstone prevents a duplicate
                        // report; keep the token so reconcile retries.
                        galleryNoticeSaved = false
                    }
                }
                // Append failure keeps the record (and its token) for
                // orphan reconciliation instead of losing the outcome.
                if (galleryRecord == null || galleryNoticeSaved) {
                    vaultImportOperationToken = null
                }
                pendingUris = emptyList()
                vaultImportStartedAt = 0L
                vaultPickerStartedAt = 0L
            }
            showPasswordDialog = true
            // A picker callback that already reported this generation owns its exact message.
            if (!externalPickerOpen && !callbackAlreadyReported) {
                message = if ((galleryPickerOpen || hadPendingImport) && !galleryNoticeSaved) {
                    "The phone screen was turned off while Gallery was open. Any selected items were not imported. Unlock Private Vault and choose files again."
                } else if (galleryPickerOpen || hadPendingImport) {
                    // Saved notice shows after unlock; do not duplicate.
                    null
                } else {
                    "The phone screen was turned off. Unlock Private Vault to continue."
                }
            }
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            clearVaultThumbnails()
            val activity = context as? MainActivity
            when {
                activity?.isChangingConfigurations == true -> Unit
                activity?.isAppUnlockedLive != true -> {
                    // App Lock disposal: shown notices go back to saved
                    // (per-slot, no cross-kind consumption).
                    pendingUnlockNoticeStore.reappendShownOrWarn(VaultKind.ORIGINAL)
                    pendingUnlockNoticeStore.reappendShownOrWarn(VaultKind.FAKE)
                    PendingExpiredNoticeStore(context).reappendShownOrWarn(
                        PendingExpiredNoticeStore.KEY_PRIVATE_VAULT
                    )
                }
                sessionVaultKind != null -> {
                    // A notice is acknowledged only by its explicit
                    // Dismiss action. Leaving/disposal without dismiss
                    // must return this session's notices to pending.
                    val kind = sessionVaultKind!!
                    pendingUnlockNoticeStore.reappendShownOrWarn(kind)
                    if (kind == VaultKind.ORIGINAL) {
                        PendingExpiredNoticeStore(context).reappendShownOrWarn(
                            PendingExpiredNoticeStore.KEY_PRIVATE_VAULT
                        )
                    }
                }
                else -> {
                    // Manual lock already cleared the session: the
                    // pre-lock kind's shown notice belongs to the next
                    // unlock. Re-append it (no-op if the lock already
                    // did, retry if that failed) — never acknowledge
                    // it here and never duplicate it.
                    noticeSessionKindBeforeLock?.let { kind ->
                        pendingUnlockNoticeStore.reappendShownOrWarn(kind)
                        if (kind == VaultKind.ORIGINAL) {
                            PendingExpiredNoticeStore(context)
                                .reappendShownOrWarn(
                                    PendingExpiredNoticeStore.KEY_PRIVATE_VAULT
                                )
                        }
                    }
                }
            }
        }
    }

    /**
     * Stale callback: persisted generic notice, shown/consumed ONLY in
     * an Original session (showVaultOutcomeSegments gate); a Fake or
     * locked session gets a neutral saved note and never eats it.
     * [extraSegment] is a separate already-persisted segment (e.g. a
     * corrupt note), never embedded into this report's segment.
     */
    fun reportStaleVaultCallback(
        text: String,
        token: String? = null,
        extraSegment: String? = null
    ): Boolean {
        val store = PendingExpiredNoticeStore(context)
        val alreadyReported = store.hasReportedNotice(
            PendingExpiredNoticeStore.KEY_PRIVATE_VAULT, token, text
        )
        val saved = store.appendNoticeOnce(
            PendingExpiredNoticeStore.KEY_PRIVATE_VAULT, token, text
        )
        if (!saved) {
            if (!isLiveAppLocked()) {
                val mayShow = catalog != null &&
                    sessionVaultKind == VaultKind.ORIGINAL
                error = joinGalleryMessages(
                    error,
                    if (mayShow) text else
                        "A previous Vault operation outcome could not be saved for the next unlock.",
                    if (mayShow) extraSegment else null,
                    "This outcome could not be saved for the next unlock."
                )
            }
            return false
        }
        showVaultOutcomeSegments(
            joinGalleryMessages(
                if (alreadyReported) null else text, extraSegment
            ),
            listOfNotNull(text.takeIf { !alreadyReported }),
            VaultKind.ORIGINAL, false,
            "A previous Vault operation outcome was saved and will be shown when that Vault is unlocked.",
            useError = true
        )
        return true
    }

    /**
     * Begin/transition the durable execution record. A permission
     * record transitions in place (same token); a direct run creates
     * one. Null (with error set) when another record/corrupt blocks.
     */
    fun beginVaultExecution(
        operation: String,
        file: VaultCatalogFile,
        kind: VaultKind,
        existing: VaultPendingPermissionResult?
    ): VaultPendingPermissionResult? {
        val store = VaultPendingPermissionStore(context)
        if (existing == null) {
            if (store.hasCorruptRecord()) {
                reportCorruptVaultRecord("Vault permission operation") {
                    store.clearCorruptRecord()
                }
                return null
            }
            if (store.readAny() != null) {
                error = "A previous Vault operation is still pending. Finish it before starting another; nothing was overwritten."
                return null
            }
        }
        val record = (existing ?: VaultPendingPermissionResult(
            operation = operation,
            token = java.util.UUID.randomUUID().toString(),
            startedAtElapsedRealtime = android.os.SystemClock.elapsedRealtime(),
            screenOffGeneration = currentVaultScreenOffSignal(),
            fileId = file.fileId,
            unlockGenerationAtStart = vaultUnlockGeneration,
            vaultKind = kind
        )).copy(
            phase = VaultPendingPermissionResult.PHASE_EXECUTING,
            exportedUri = null,
            reported = false
        )
        val saved = runCatching { store.save(record) }.isSuccess
        if (!saved) {
            error = "The Vault $operation could not be preserved safely, so it was not started. The Vault original is unchanged."
            return null
        }
        VaultExecutionProcessKnowledge.mark(record.token)
        return record
    }

    fun updateVaultExecutionPhase(
        record: VaultPendingPermissionResult,
        phase: String,
        exportedUri: String?
    ): Boolean = runCatching {
        VaultPendingPermissionStore(context).save(
            record.copy(phase = phase, exportedUri = exportedUri)
        )
        true
    }.getOrDefault(false)

    /**
     * Execution outcome: notice append BEFORE record clear; append
     * failure keeps the record; show+remove only in the matching live
     * session, otherwise the segment stays for that Vault's unlock.
     */
    fun finishVaultExecution(
        record: VaultPendingPermissionResult,
        report: String,
        isError: Boolean
    ) {
        val alreadyReported = vaultNoticeAlreadyReported(
            record.vaultKind, record.vaultKindKnown, record.token
        )
        val noticeSaved = appendVaultNoticeOnce(
            report, record.vaultKind, record.vaultKindKnown, record.token
        )
        if (noticeSaved) {
            VaultPendingPermissionStore(context)
                .markReported(record.operation, record.token)
        }
        val clearNote = if (!noticeSaved) {
            "This outcome could not be saved, so the saved Vault operation record was kept and will be reported again."
        } else if (!VaultPendingPermissionStore(context)
                .clear(record.operation, record.token)
        ) {
            "The saved Vault operation record could not be discarded; its outcome has been reported and will not be reported again."
        } else null
        if (clearNote != null && !alreadyReported) {
            appendVaultNoticeOnce(
                clearNote, record.vaultKind, record.vaultKindKnown,
                record.token + ":clear"
            )
        }
        showVaultOutcomeSegments(
            joinGalleryMessages(if (alreadyReported) null else report, clearNote),
            listOfNotNull(
                report.takeIf { noticeSaved && !alreadyReported },
                clearNote.takeIf { !alreadyReported }
            ),
            record.vaultKind, record.vaultKindKnown,
            "A previous Vault operation outcome was saved and will be shown when that Vault is unlocked.",
            useError = isError
        )
        VaultExecutionProcessKnowledge.unmark(record.token)
    }

    fun runGalleryCopy(
        file: VaultCatalogFile,
        existingRecord: VaultPendingPermissionResult? = null
    ) {
        // Session-bound: unknown kind is never guessed as Original;
        // the null-credential/session check below rejects it.
        val activeKind = existingRecord?.vaultKind ?: sessionVaultKind
            ?: VaultKind.FAKE
        val credential = sessionPassphrase?.copyOf()
        if (credential == null || sessionVaultKind != activeKind) {
            credential?.fill('\u0000')
            if (existingRecord != null) {
                reportExpiredVaultPermission(
                    "Android granted Gallery write permission, but the Vault session ended before the copy started. The Vault original is unchanged; unlock Private Vault and copy again.",
                    existingRecord.vaultKind, existingRecord.vaultKindKnown,
                    token = existingRecord.token, operation = existingRecord.operation
                ) {
                    clearVaultPermissionRecordAfterReport(
                        existingRecord, "Vault copy permission"
                    )
                }
            } else {
                error = "Unlock the Vault before copying media to Gallery."
            }
            pendingGalleryCopyFile = null
            return
        }
        val record = beginVaultExecution("copy", file, activeKind, existingRecord)
            ?: run {
                credential.fill('\u0000')
                pendingGalleryCopyFile = null
                return
            }
        busy = true
        error = null
        val screenOffAtStart = currentVaultScreenOffSignal()
        activityTaskScope.launch {
            val activeTask = AppLockActiveTaskTracker.begin()
            try {
                val exportedUri = withContext(Dispatchers.IO) {
                    factory.copyToGallery(file, credential, activeKind)
                }
                val phaseSaved = updateVaultExecutionPhase(
                    record, VaultPendingPermissionResult.PHASE_COPY_DONE,
                    exportedUri.toString()
                )
                finishVaultExecution(
                    record,
                    joinGalleryMessages(
                        "Copied ${file.encryptedName} to your phone's ${if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) "Gallery" else "media folder"}. The encrypted Vault original is unchanged.",
                        if (!phaseSaved) {
                            "The completed copy could not be marked in the saved record; check Gallery before copying again to avoid a duplicate."
                        } else null
                    ),
                    isError = false
                )
                pendingGalleryCopyFile = null
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                // Keep the executing record for orphan reconciliation.
                VaultExecutionProcessKnowledge.unmark(record.token)
                throw cancelled
            } catch (failure: Exception) {
                finishVaultExecution(
                    record,
                    failure.message ?: "Could not copy this Vault file to Gallery.",
                    isError = true
                )
                pendingGalleryCopyFile = null
            } finally {
                activeTask.close()
                credential.fill('\u0000')
                lockVaultIfScreenOffDuringOperation(screenOffAtStart)
                busy = false
            }
        }
    }

    val galleryWritePermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        val callbackToken = galleryCopyPermissionToken
            ?: (context as? MainActivity)?.currentExternalPickerToken("private-vault-copy-permission")
        val pendingResult = VaultPendingPermissionStore(context).read("copy", callbackToken)
        if (pendingResult == null) {
            val activity = context as? MainActivity
            if (activity == null ||
                !activity.isExternalPickerTokenCurrent("private-vault-copy-permission", callbackToken)
            ) {
                reportStaleVaultCallback(
                    "An expired Gallery copy permission result was discarded because it no longer matched the current request. The Vault original was not changed.",
                    token = callbackToken
                )
                return@rememberLauncherForActivityResult
            }
            val hasCorrupt = VaultPendingPermissionStore(context).hasCorruptRecord()
            val corruptNote = corruptVaultNote("Vault permission operation", hasCorrupt) { VaultPendingPermissionStore(context).clearCorruptRecord() }
            val mismatch = if (!hasCorrupt) {
                VaultPendingPermissionStore(context).readAny()
            } else null
            val noticeSavedMismatch = reportStaleVaultCallback(
                    "The Gallery copy permission result had no matching saved operation. The Vault original was not changed.",
                    token = callbackToken,
                    extraSegment = corruptNote
                )
            if (noticeSavedMismatch) {
                activity.commitFinishExternalPicker("private-vault-copy-permission", callbackToken)
                if (galleryCopyPermissionToken == callbackToken) galleryCopyPermissionToken = null
            }
            reportVaultPermissionMismatch(mismatch)
            return@rememberLauncherForActivityResult
        }
        val slotOwner = (context as? MainActivity)?.currentExternalPickerToken("private-vault-copy-permission")
        if (slotOwner != null && slotOwner != pendingResult.token) {
            reportStaleVaultCallback(
                "An expired Gallery copy permission result was discarded because a newer request owns the current dialog. The Vault original was not changed by this callback.",
                    token = pendingResult.token
            )
            return@rememberLauncherForActivityResult
        }
        val screenOff = pendingResult.screenOffGeneration != currentVaultScreenOffSignal()
        val processDeath = (context as? MainActivity)
            ?.externalPickerRestoredAfterProcessDeath(
                "private-vault-copy-permission", pendingResult.token
            ) == true
        val permissionExpired = peekVaultPermissionDialog(pendingResult)
        val selected = pendingGalleryCopyFile ?: pendingResult.fileId?.let { fileId ->
            catalog?.files?.firstOrNull { it.fileId == fileId }
        }
        val actuallyGranted = ContextCompat.checkSelfPermission(
            context, Manifest.permission.WRITE_EXTERNAL_STORAGE
        ) == PackageManager.PERMISSION_GRANTED
        val permissionMessage = vaultStoragePermissionResultMessage(
            "copy", actuallyGranted, permissionExpired, screenOff, processDeath
        )
        // Record is cleared only after the outcome is determined and
        // being reported; a failed clear marks it reported so the orphan
        // path cannot duplicate or mis-report this operation.
        if (permissionExpired) {
            pendingGalleryCopyFile = null
            reportExpiredVaultPermission(
                permissionMessage, pendingResult.vaultKind,
                pendingResult.vaultKindKnown,
                token = pendingResult.token, operation = pendingResult.operation
            ) {
                commitVaultPermissionDialog(pendingResult, permissionExpired)
                if (galleryCopyPermissionToken == pendingResult.token) {
                    galleryCopyPermissionToken = null
                }
                clearVaultPermissionRecordAfterReport(
                    pendingResult, "Vault copy permission"
                )
            }
        } else if (actuallyGranted && selected != null) {
            // Record transitions to executing; it is NOT cleared
            // before the outcome notice is saved.
            commitVaultPermissionDialog(pendingResult, permissionExpired)
            if (galleryCopyPermissionToken == pendingResult.token) {
                galleryCopyPermissionToken = null
            }
            runGalleryCopy(selected, pendingResult)
        } else {
            pendingGalleryCopyFile = null
            reportExpiredVaultPermission(
                permissionMessage ?: if (actuallyGranted || granted) {
                    "Android granted Gallery write permission, but no pending copy operation remained. The Vault original is unchanged."
                } else {
                    "Android did not grant Gallery write permission. The Vault original remains unchanged."
                },
                pendingResult.vaultKind, pendingResult.vaultKindKnown,
                token = pendingResult.token, operation = pendingResult.operation
            ) {
                commitVaultPermissionDialog(pendingResult, permissionExpired)
                if (galleryCopyPermissionToken == pendingResult.token) {
                    galleryCopyPermissionToken = null
                }
                clearVaultPermissionRecordAfterReport(
                    pendingResult, "Vault copy permission"
                )
            }
        }
    }

    fun requestGalleryCopy(file: VaultCatalogFile) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_EXTERNAL_STORAGE) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            // Guard verification runs on IO; launch only after it passes.
            val kindAtRequest = sessionVaultKind
            scope.launch {
            if (!guardVaultPermissionLaunch("copy")) return@launch
            if (kindAtRequest == null || sessionVaultKind != kindAtRequest ||
                catalog == null || isLiveAppLocked()
            ) {
                val report = "The Vault session ended before the Gallery copy permission request could open. The Vault original is unchanged; unlock Private Vault and copy again."
                val savedNotice = appendVaultNoticeOnce(
                    report, kindAtRequest ?: VaultKind.ORIGINAL,
                    kindAtRequest != null,
                    "launch-cancelled:copy:" + android.os.SystemClock.elapsedRealtime()
                )
                showVaultOutcomeSegments(
                    report, listOfNotNull(report.takeIf { savedNotice }),
                    kindAtRequest ?: VaultKind.ORIGINAL, kindAtRequest != null,
                    "A previous Vault permission outcome was saved and will be shown when that Vault is unlocked.",
                    useError = true
                )
                return@launch
            }
            val permissionToken = beginVaultPermissionDialog("private-vault-copy-permission")
            if (permissionToken == null) {
                error = "The previous Android picker is still active. Finish it before requesting Gallery write permission."
                return@launch
            }
            pendingGalleryCopyFile = file
            galleryCopyPermissionToken = permissionToken
            runCatching {
            VaultPendingPermissionStore(context).save(VaultPendingPermissionResult(
                operation = "copy",
                token = permissionToken,
                startedAtElapsedRealtime = permissionDialogStartedAt,
                screenOffGeneration = permissionDialogScreenOffAtStart,
                fileId = file.fileId,
                unlockGenerationAtStart = permissionDialogUnlockGenerationAtStart,
                vaultKind = kindAtRequest
            ))
                galleryWritePermissionLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            }.onFailure { failure ->
                val report = "Could not request Gallery write permission: ${failure.message ?: "Unknown error"}"
                val alreadyReported = vaultNoticeAlreadyReported(
                    kindAtRequest, true, permissionToken, report
                )
                val noticeSaved = appendVaultNoticeOnce(
                    report, kindAtRequest, true, permissionToken
                )
                if (noticeSaved) {
                    VaultPendingPermissionStore(context)
                        .markReported("copy", permissionToken)
                }
                val clearNote = when {
                    !noticeSaved ->
                        "This outcome could not be saved, so the saved Vault copy permission record was kept and will be reported again."
                    VaultPendingPermissionStore(context)
                        .read("copy", permissionToken) != null &&
                        !VaultPendingPermissionStore(context).clear("copy", permissionToken) ->
                        "The saved Vault copy permission record could not be discarded; its outcome has been reported and will not be reported again."
                    else -> null
                }
                val clearNoteSaved = clearNote == null || !noticeSaved ||
                    appendVaultNoticeOnce(
                        clearNote, kindAtRequest, true, permissionToken + ":clear"
                    )
                if (noticeSaved && clearNoteSaved) {
                    permissionDialogStartedAt = 0L
                    (context as? MainActivity)?.commitFinishExternalPicker("private-vault-copy-permission", permissionToken)
                    if (galleryCopyPermissionToken == permissionToken) galleryCopyPermissionToken = null
                    pendingGalleryCopyFile = null
                }
                showVaultOutcomeSegments(
                    joinGalleryMessages(
                        if (alreadyReported) null else report, clearNote
                    ),
                    listOfNotNull(
                        report.takeIf { noticeSaved && !alreadyReported },
                        clearNote
                    ),
                    kindAtRequest, true,
                    "A previous Vault permission outcome was saved and will be shown when that Vault is unlocked.",
                    useError = true
                )
            }
            }
        } else {
            runGalleryCopy(file)
        }
    }

    fun runGalleryMove(
        file: VaultCatalogFile,
        existingRecord: VaultPendingPermissionResult? = null
    ) {
        // Session-bound: unknown kind is never guessed as Original;
        // the null-credential/session check below rejects it.
        val activeKind = existingRecord?.vaultKind ?: sessionVaultKind
            ?: VaultKind.FAKE
        val exportCredential = sessionPassphrase?.copyOf()
        val catalogCredential = sessionPassphrase?.copyOf()
        if (exportCredential == null || catalogCredential == null ||
            sessionVaultKind != activeKind
        ) {
            exportCredential?.fill('\u0000')
            catalogCredential?.fill('\u0000')
            if (existingRecord != null) {
                reportExpiredVaultPermission(
                    "Android granted Gallery write permission, but the Vault session ended before the move started. The Vault original is unchanged; unlock Private Vault and move again.",
                    existingRecord.vaultKind, existingRecord.vaultKindKnown,
                    token = existingRecord.token, operation = existingRecord.operation
                ) {
                    clearVaultPermissionRecordAfterReport(
                        existingRecord, "Vault move permission"
                    )
                }
            } else {
                error = "Unlock the Vault before moving media to Gallery."
            }
            pendingGalleryMoveFile = null
            fileToMoveToGallery = null
            return
        }
        val record = beginVaultExecution("move", file, activeKind, existingRecord)
            ?: run {
                exportCredential.fill('\u0000')
                catalogCredential.fill('\u0000')
                pendingGalleryMoveFile = null
                fileToMoveToGallery = null
                return
            }
        busy = true
        error = null
        val screenOffAtStart = currentVaultScreenOffSignal()
        activityTaskScope.launch {
            val activeTask = AppLockActiveTaskTracker.begin()
            try {
                var phaseSaved = true
                val result = withContext(Dispatchers.IO) {
                    try {
                        val exportedUri = factory.copyToGallery(
                            file, exportCredential, activeKind
                        )
                        // Copy-done phase + exported Uri persisted
                        // BEFORE catalogue removal, so an interruption
                        // is reported truthfully with no auto-delete.
                        phaseSaved = updateVaultExecutionPhase(
                            record,
                            VaultPendingPermissionResult.PHASE_COPY_DONE,
                            exportedUri.toString()
                        )
                        var orphanedObjects: Set<String> = emptySet()
                        val updated = factory.updateCatalog(catalogCredential, activeKind) { latest ->
                            orphanedObjects = VaultCatalogMutations
                                .orphanedLocalEncryptedObjectIdsAfterActiveRemoval(latest, file.fileId)
                            VaultCatalogMutations.removeLocalEntry(latest, file.fileId)
                        }
                        val cleanupFailed = orphanedObjects.any { objectId ->
                            runCatching { factory.deleteLocalEncryptedObject(objectId, activeKind) }.isFailure
                        }
                        Pair(updated, cleanupFailed)
                    } finally {
                        exportCredential.fill('\u0000')
                        catalogCredential.fill('\u0000')
                    }
                }
                // Only a matching live session adopts the new catalogue.
                if (!isLiveAppLocked() && catalog != null &&
                    sessionVaultKind == activeKind &&
                    currentVaultScreenOffSignal() == screenOffAtStart
                ) {
                    catalog = result.first
                    factory.invalidatePreviewCache(activeKind, file.fileId)
                    previewBitmapCache.remove(activeKind, file.fileId)
                    videoPosterCache.remove(activeKind, file.fileId)
                    thumbnailCache.remove(file.fileId)?.let(factory::releasePreviewFile)
                }
                finishVaultExecution(
                    record,
                    joinGalleryMessages(
                        if (result.second) {
                            "Gallery copy verified and Vault entry removed. Some unused encrypted storage could not be cleaned up; remaining Vault files are safe."
                        } else {
                            "Moved ${file.encryptedName} to Gallery. The verified Gallery copy is available; the Vault entry was removed. Cloud copies were left unchanged."
                        },
                        if (!phaseSaved) {
                            "The completed copy could not be marked in the saved record; check Gallery and Vault before moving again."
                        } else null
                    ),
                    isError = false
                )
                pendingGalleryMoveFile = null
                fileToMoveToGallery = null
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                VaultExecutionProcessKnowledge.unmark(record.token)
                throw cancelled
            } catch (failure: Exception) {
                finishVaultExecution(
                    record,
                    "Move failed. The Vault original was retained. ${failure.message ?: "Could not complete the Gallery export or encrypted catalogue update."}",
                    isError = true
                )
                pendingGalleryMoveFile = null
                fileToMoveToGallery = null
            } finally {
                activeTask.close()
                lockVaultIfScreenOffDuringOperation(screenOffAtStart)
                busy = false
            }
        }
    }

    val galleryMovePermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        val callbackToken = galleryMovePermissionToken
            ?: (context as? MainActivity)?.currentExternalPickerToken("private-vault-move-permission")
        val pendingResult = VaultPendingPermissionStore(context).read("move", callbackToken)
        if (pendingResult == null) {
            val activity = context as? MainActivity
            if (activity == null ||
                !activity.isExternalPickerTokenCurrent("private-vault-move-permission", callbackToken)
            ) {
                reportStaleVaultCallback(
                    "An expired Gallery move permission result was discarded because it no longer matched the current request. The Vault original was not changed.",
                    token = callbackToken
                )
                return@rememberLauncherForActivityResult
            }
            val hasCorrupt = VaultPendingPermissionStore(context).hasCorruptRecord()
            val corruptNote = corruptVaultNote("Vault permission operation", hasCorrupt) { VaultPendingPermissionStore(context).clearCorruptRecord() }
            val mismatch = if (!hasCorrupt) {
                VaultPendingPermissionStore(context).readAny()
            } else null
            val noticeSavedMismatch = reportStaleVaultCallback(
                    "The Gallery move permission result had no matching saved operation. The Vault original was not changed.",
                    token = callbackToken,
                    extraSegment = corruptNote
                )
            if (noticeSavedMismatch) {
                activity.commitFinishExternalPicker("private-vault-move-permission", callbackToken)
                if (galleryMovePermissionToken == callbackToken) galleryMovePermissionToken = null
            }
            reportVaultPermissionMismatch(mismatch)
            return@rememberLauncherForActivityResult
        }
        val slotOwner = (context as? MainActivity)?.currentExternalPickerToken("private-vault-move-permission")
        if (slotOwner != null && slotOwner != pendingResult.token) {
            reportStaleVaultCallback(
                "An expired Gallery move permission result was discarded because a newer request owns the current dialog. The Vault original was not changed by this callback.",
                    token = pendingResult.token
            )
            return@rememberLauncherForActivityResult
        }
        val screenOff = pendingResult.screenOffGeneration != currentVaultScreenOffSignal()
        val processDeath = (context as? MainActivity)
            ?.externalPickerRestoredAfterProcessDeath(
                "private-vault-move-permission", pendingResult.token
            ) == true
        val permissionExpired = peekVaultPermissionDialog(pendingResult)
        val selected = pendingGalleryMoveFile ?: pendingResult.fileId?.let { fileId ->
            catalog?.files?.firstOrNull { it.fileId == fileId }
        }
        val actuallyGranted = ContextCompat.checkSelfPermission(
            context, Manifest.permission.WRITE_EXTERNAL_STORAGE
        ) == PackageManager.PERMISSION_GRANTED
        val permissionMessage = vaultStoragePermissionResultMessage(
            "move", actuallyGranted, permissionExpired, screenOff, processDeath
        )
        // Record is cleared only after the outcome is determined and
        // being reported; a failed clear marks it reported so the orphan
        // path cannot duplicate or mis-report this operation.
        if (permissionExpired) {
            pendingGalleryMoveFile = null
            fileToMoveToGallery = null
            reportExpiredVaultPermission(
                permissionMessage, pendingResult.vaultKind,
                pendingResult.vaultKindKnown,
                token = pendingResult.token, operation = pendingResult.operation
            ) {
                commitVaultPermissionDialog(pendingResult, permissionExpired)
                if (galleryMovePermissionToken == pendingResult.token) {
                    galleryMovePermissionToken = null
                }
                clearVaultPermissionRecordAfterReport(
                    pendingResult, "Vault move permission"
                )
            }
        } else if (actuallyGranted && selected != null) {
            commitVaultPermissionDialog(pendingResult, permissionExpired)
            if (galleryMovePermissionToken == pendingResult.token) {
                galleryMovePermissionToken = null
            }
            runGalleryMove(selected, pendingResult)
        } else {
            pendingGalleryMoveFile = null
            fileToMoveToGallery = null
            reportExpiredVaultPermission(
                permissionMessage ?: if (actuallyGranted || granted) {
                    "Android granted Gallery write permission, but no pending move operation remained. The Vault original is unchanged."
                } else {
                    "Android did not grant Gallery write permission. The Vault original remains unchanged."
                },
                pendingResult.vaultKind, pendingResult.vaultKindKnown,
                token = pendingResult.token, operation = pendingResult.operation
            ) {
                commitVaultPermissionDialog(pendingResult, permissionExpired)
                if (galleryMovePermissionToken == pendingResult.token) {
                    galleryMovePermissionToken = null
                }
                clearVaultPermissionRecordAfterReport(
                    pendingResult, "Vault move permission"
                )
            }
        }
    }

    fun requestGalleryMove(file: VaultCatalogFile) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_EXTERNAL_STORAGE) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            // Guard verification runs on IO; launch only after it passes.
            val kindAtRequest = sessionVaultKind
            scope.launch {
            if (!guardVaultPermissionLaunch("move")) return@launch
            if (kindAtRequest == null || sessionVaultKind != kindAtRequest ||
                catalog == null || isLiveAppLocked()
            ) {
                val report = "The Vault session ended before the Gallery move permission request could open. The Vault original is unchanged; unlock Private Vault and move again."
                val savedNotice = appendVaultNoticeOnce(
                    report, kindAtRequest ?: VaultKind.ORIGINAL,
                    kindAtRequest != null,
                    "launch-cancelled:move:" + android.os.SystemClock.elapsedRealtime()
                )
                showVaultOutcomeSegments(
                    report, listOfNotNull(report.takeIf { savedNotice }),
                    kindAtRequest ?: VaultKind.ORIGINAL, kindAtRequest != null,
                    "A previous Vault permission outcome was saved and will be shown when that Vault is unlocked.",
                    useError = true
                )
                return@launch
            }
            val permissionToken = beginVaultPermissionDialog("private-vault-move-permission")
            if (permissionToken == null) {
                error = "The previous Android picker is still active. Finish it before requesting Gallery move permission."
                return@launch
            }
            pendingGalleryMoveFile = file
            galleryMovePermissionToken = permissionToken
            runCatching {
            VaultPendingPermissionStore(context).save(VaultPendingPermissionResult(
                operation = "move",
                token = permissionToken,
                startedAtElapsedRealtime = permissionDialogStartedAt,
                screenOffGeneration = permissionDialogScreenOffAtStart,
                fileId = file.fileId,
                unlockGenerationAtStart = permissionDialogUnlockGenerationAtStart,
                vaultKind = kindAtRequest
            ))
                galleryMovePermissionLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            }.onFailure { failure ->
                val report = "Could not request Gallery move permission: ${failure.message ?: "Unknown error"}"
                val alreadyReported = vaultNoticeAlreadyReported(
                    kindAtRequest, true, permissionToken, report
                )
                val noticeSaved = appendVaultNoticeOnce(
                    report, kindAtRequest, true, permissionToken
                )
                if (noticeSaved) {
                    VaultPendingPermissionStore(context)
                        .markReported("move", permissionToken)
                }
                val clearNote = when {
                    !noticeSaved ->
                        "This outcome could not be saved, so the saved Vault move permission record was kept and will be reported again."
                    VaultPendingPermissionStore(context)
                        .read("move", permissionToken) != null &&
                        !VaultPendingPermissionStore(context).clear("move", permissionToken) ->
                        "The saved Vault move permission record could not be discarded; its outcome has been reported and will not be reported again."
                    else -> null
                }
                val clearNoteSaved = clearNote == null || !noticeSaved ||
                    appendVaultNoticeOnce(
                        clearNote, kindAtRequest, true, permissionToken + ":clear"
                    )
                if (noticeSaved && clearNoteSaved) {
                    permissionDialogStartedAt = 0L
                    (context as? MainActivity)?.commitFinishExternalPicker("private-vault-move-permission", permissionToken)
                    if (galleryMovePermissionToken == permissionToken) galleryMovePermissionToken = null
                    pendingGalleryMoveFile = null
                }
                showVaultOutcomeSegments(
                    joinGalleryMessages(
                        if (alreadyReported) null else report, clearNote
                    ),
                    listOfNotNull(
                        report.takeIf { noticeSaved && !alreadyReported },
                        clearNote
                    ),
                    kindAtRequest, true,
                    "A previous Vault permission outcome was saved and will be shown when that Vault is unlocked.",
                    useError = true
                )
            }
            }
        } else {
            runGalleryMove(file)
        }
    }

    val sourceDeleteLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult()
    ) { result ->
        val callbackToken = sourceDeletePermissionToken
            ?: (context as? MainActivity)?.currentExternalPickerToken("private-vault-source-delete")
        val pendingResult = VaultPendingPermissionStore(context).read("source_delete", callbackToken)
        if (pendingResult == null) {
            val activity = context as? MainActivity
            if (activity == null ||
                !activity.isExternalPickerTokenCurrent("private-vault-source-delete", callbackToken)
            ) {
                reportStaleVaultCallback(
                    "An expired Android source-removal result was discarded because it no longer matched the current request. No original file was deleted by this callback.",
                    token = callbackToken
                )
                return@rememberLauncherForActivityResult
            }
            val hasCorrupt = VaultPendingPermissionStore(context).hasCorruptRecord()
            val corruptNote = corruptVaultNote("Vault permission operation", hasCorrupt) { VaultPendingPermissionStore(context).clearCorruptRecord() }
            val mismatch = if (!hasCorrupt) {
                VaultPendingPermissionStore(context).readAny()
            } else null
            val noticeSavedMismatch = reportStaleVaultCallback(
                    "The Android source-removal result had no matching saved Vault import operation. No original file was deleted by this callback.",
                    token = callbackToken,
                    extraSegment = corruptNote
                )
            if (noticeSavedMismatch) {
                activity.commitFinishExternalPicker("private-vault-source-delete", callbackToken)
                if (sourceDeletePermissionToken == callbackToken) sourceDeletePermissionToken = null
            }
            reportVaultPermissionMismatch(mismatch)
            return@rememberLauncherForActivityResult
        }
        val targets = pendingSourceDeleteUris.ifEmpty { pendingResult.sourceUris }
        val importedCount = pendingSourceDeleteImportedCount.takeIf { it > 0 }
            ?: pendingResult.importedCount
        val unsupportedCount = pendingSourceDeleteUnsupportedCount.takeIf { it > 0 }
            ?: pendingResult.unsupportedCount
        val slotOwner = (context as? MainActivity)?.currentExternalPickerToken("private-vault-source-delete")
        if (slotOwner != null && slotOwner != pendingResult.token) {
            reportStaleVaultCallback(
                "An expired Android source-removal result was discarded because a newer request owns the current dialog. No original file was deleted by this callback.",
                    token = pendingResult.token
            )
            return@rememberLauncherForActivityResult
        }
        val capturedToken = pendingResult.token
        val screenOffAtStart = pendingResult.screenOffGeneration
        val permissionExpired = peekVaultPermissionDialog(pendingResult)
        // Record stays saved until verification and proof-clearing are
        // done below; clearing first would lose the outcome on process
        // death and let the orphan path mis-report it.
        sourceDeletePermissionToken = null
        pendingSourceDeleteUris = emptyList()
        pendingSourceDeleteImportedCount = 0
        pendingSourceDeleteUnsupportedCount = 0
        // Activity scope: leaving/recreating this screen must not lose the
        // verified outcome. The captured token decides at the end whether
        // this report may replace the current message or must be saved as
        // an unlock notice behind a newer operation/session.
        // Persist an interim outcome before the long verification; the
        // final report replaces it once (token tombstone).
        val interimReport =
            "A previous Vault source-delete outcome is being verified. Check Gallery and Vault before trying again."
        appendVaultNotice(
            interimReport, pendingResult.vaultKind, pendingResult.vaultKindKnown
        )
        activityTaskScope.launch {
            val verifiedReport = if (targets.isNotEmpty()) {
                val states = withContext(Dispatchers.IO) {
                    queryGalleryConsentStates(context, targets)
                }
                val proofClearFailed = withContext(Dispatchers.IO) {
                    states.filterValues {
                        it == GalleryConsentFileState.MISSING
                    }.keys.count { uri ->
                        runCatching { factory.markGallerySourceRemoved(uri) }.isFailure
                    }
                }
                joinGalleryMessages(
                    vaultSourceDeleteOutcomeMessage(
                        importedCount = importedCount,
                        states = states.values,
                        unsupportedCount = unsupportedCount,
                        proofClearFailed = proofClearFailed
                    ),
                    if (permissionExpired) {
                        "The source-delete result arrived after the Vault permission deadline; no further Vault action was continued."
                    } else if (result.resultCode != Activity.RESULT_OK &&
                        states.values.none { it == GalleryConsentFileState.MISSING }
                    ) {
                        "Android did not approve removal in this request."
                    } else null
                )
            } else {
                joinGalleryMessages(
                    if (permissionExpired) {
                        "$importedCount file(s) were encrypted in Vault. Android's late source-delete result contained no files to verify; no original was removed by this callback."
                    } else {
                        "$importedCount file(s) encrypted in Vault. No source files were selected for deletion."
                    },
                    if (unsupportedCount > 0) {
                        "$unsupportedCount source file(s) could not be safely matched for removal; their originals were not changed by this request."
                    } else null
                )
            }
            // Notice append BEFORE record clear, kind-bound; append
            // failure keeps the record/evidence.
            val alreadyReported = vaultNoticeAlreadyReported(
                pendingResult.vaultKind, pendingResult.vaultKindKnown,
                pendingResult.token
            )
            val noticeSaved = replaceVaultNoticeSegmentOnce(
                interimReport, verifiedReport, pendingResult.vaultKind,
                pendingResult.vaultKindKnown, pendingResult.token
            )
            if (noticeSaved) {
                VaultPendingPermissionStore(context)
                    .markReported(pendingResult.operation, pendingResult.token)
            }
            if (noticeSaved) {
                commitVaultPermissionDialog(pendingResult, permissionExpired)
            }
            val clearNote = if (noticeSaved) {
                withContext(Dispatchers.IO) {
                    clearVaultPermissionRecordAfterReport(
                        pendingResult, "source-delete"
                    )
                }
            } else {
                "This outcome could not be saved, so the saved source-delete record was kept and will be reported again."
            }
            if (clearNote != null) {
                appendVaultNoticeOnce(
                    clearNote, pendingResult.vaultKind,
                    pendingResult.vaultKindKnown, pendingResult.token + ":clear"
                )
            }
            val report = joinGalleryMessages(
                if (alreadyReported) null else verifiedReport, clearNote
            )
            if (!permissionExpired) lockVaultIfScreenOffDuringOperation(screenOffAtStart)
            val newerToken = sourceDeletePermissionToken
            val newerOperation = newerToken != null && newerToken != capturedToken
            if (newerOperation) {
                // Behind a newer operation: segment stays saved.
                if (!noticeSaved && !isLiveAppLocked()) {
                    message = joinGalleryMessages(message, report)
                }
            } else {
                val previousError = error
                showVaultOutcomeSegments(
                    joinGalleryMessages(
                        report,
                        previousError?.takeIf { !report.contains(it) }
                    ),
                    listOfNotNull(
                        verifiedReport.takeIf { noticeSaved && !alreadyReported },
                        clearNote.takeIf { !alreadyReported }
                    ),
                    pendingResult.vaultKind, pendingResult.vaultKindKnown,
                    "A previous Vault source-delete outcome was saved and will be shown when that Vault is unlocked."
                )
                if (!isLiveAppLocked() && catalog != null &&
                    sessionVaultKind == pendingResult.vaultKind
                ) {
                    error = null
                }
            }
        }
    }

    fun exportLocalVault(uri: Uri) {
        val credential = sessionPassphrase?.copyOf()
        val exportKind = sessionVaultKind
        if (credential == null || exportKind == null) {
            credential?.fill('\u0000')
            error = "Unlock the Vault before creating a recovery backup."
            return
        }
        busy = true
        error = null
        val screenOffAtStart = currentVaultScreenOffSignal()
        activityTaskScope.launch {
            val activeTask = AppLockActiveTaskTracker.begin()
            try {
                val result = withContext(Dispatchers.IO) {
                    val output = context.contentResolver.openOutputStream(uri, "w")
                        ?: throw IllegalStateException("Could not open the selected backup location.")
                    output.use { factory.exportLocalRecovery(it, credential, exportKind) }
                }
                if (lockVaultIfScreenOffDuringOperation(screenOffAtStart)) {
                    runCatching { context.contentResolver.delete(uri, null, null) }
                    return@launch
                }
                backupRecoveryCode = result.recoveryCode
                message = "Encrypted Vault recovery backup created and verified (${result.fileCount} item(s)). Save the recovery code shown on screen separately."
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                runCatching { context.contentResolver.delete(uri, null, null) }
                error = failure.message ?: "Could not create the Vault recovery backup."
            } finally {
                activeTask.close()
                lockVaultIfScreenOffDuringOperation(screenOffAtStart)
                credential.fill('\u0000')
                busy = false
            }
        }
    }

    fun findTelegramVaultBackups() {
        val accounts = connectedTelegramAccounts
        if (accounts.isEmpty()) {
            error = "Connect and sign in to your Telegram account first."
            return
        }
        busy = true
        error = null
        message = null
        val screenOffAtStart = currentVaultScreenOffSignal()
        activityTaskScope.launch {
            val activeTask = AppLockActiveTaskTracker.begin()
            try {
                val searchResults = withContext(Dispatchers.IO) {
                    accounts.map { account ->
                        account to runCatching { factory.discoverTelegramVaultManifests(account.id) }
                    }
                }
                if (lockVaultIfScreenOffDuringOperation(screenOffAtStart)) return@launch
                val found = searchResults.flatMap { (account, result) ->
                    result.getOrDefault(emptyList()).map { account.id to it }
                }
                val failedAccounts = searchResults.mapNotNull { (account, result) ->
                    result.exceptionOrNull()?.let { failure ->
                        val accountName = account.displayName.ifBlank { "Telegram account" }
                        "$accountName: ${failure.message ?: "search failed"}"
                    }
                }
                telegramRecoveryCandidates = found
                if (found.isEmpty()) {
                    error = if (failedAccounts.isNotEmpty()) {
                        "Could not search the connected Telegram account(s). ${failedAccounts.joinToString("; ")}"
                    } else {
                        "No Habib Storage encrypted Vault manifest was found in the connected Telegram account(s). Check that you signed in to the original account and that its private Vault channel is still accessible."
                    }
                } else {
                    if (failedAccounts.isNotEmpty()) {
                        message = "Found ${found.size} Vault backup(s). Some accounts could not be searched: ${failedAccounts.joinToString("; ")}"
                    }
                    showTelegramRecoveryCandidates = true
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                error = failure.message ?: "Could not search Telegram for an encrypted Vault backup."
            } finally {
                activeTask.close()
                lockVaultIfScreenOffDuringOperation(screenOffAtStart)
                busy = false
            }
        }
    }

    fun refreshAutomaticCloudBackupAfterRestore(passphrase: CharArray) {
        try {
            val credentialStore = VaultCloudBackupCredentialStore(context)
            if (BackupSettingsRepository(context).getSettings().automaticBackupEnabled) {
                credentialStore.saveOriginalVaultPassword(passphrase)
                VaultCloudBackupScheduler.enqueue(context)
            } else {
                passphrase.fill('\u0000')
                if (credentialStore.hasCredential()) runCatching { credentialStore.clear() }
            }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            passphrase.fill('\u0000')
            error = "Vault was restored, but automatic Telegram backup credentials could not be refreshed: " +
                (failure.message ?: "Unknown error")
        }
    }

    fun restoreTelegramVault(candidate: Pair<String, TelegramVaultChannelCandidate>, passphrase: CharArray) {
        busy = true
        error = null
        val operationStartedAt = android.os.SystemClock.elapsedRealtime()
        val screenOffAtStart = currentVaultScreenOffSignal()
        activityTaskScope.launch {
            val activeTask = AppLockActiveTaskTracker.begin()
            var consumedNotice: String? = null
            var consumedNoticeKind: VaultKind? = null
            var restoreWarning: String? = null
            var restoreWarningSaved = false
            var manifestRestored = false
            try {
                withContext(Dispatchers.IO) {
                    factory.restoreTelegramVaultManifest(candidate.first, candidate.second, passphrase.copyOf())
                }
                manifestRestored = true
                val restored = withContext(Dispatchers.IO) {
                    factory.openByPassword(passphrase.copyOf())
                }
                // Save the warning to the restored kind BEFORE any
                // lock/timeout check, so it cannot be lost.
                restoreWarning = "Telegram Vault recovery completed. The encrypted catalogue was restored. Files remain encrypted in the private Telegram channel until opened in Habib Storage. The previous phone-local backup was disconnected and its files were preserved; choose a new empty folder or restore that backup before enabling automatic backup."
                restoreWarningSaved = pendingUnlockNoticeStore.appendNotice(
                    restoreWarning.orEmpty(), restored.kind
                )
                if (VaultSessionSecurityPolicy.hasPickerTimedOut(
                        operationStartedAt, android.os.SystemClock.elapsedRealtime()
                    ) || VaultSessionSecurityPolicy.shouldLockAfterOperation(
                        screenOffAtStart, currentVaultScreenOffSignal()
                    )
                ) {
                    lockVault()
                    showPasswordDialog = true
                    message = joinGalleryMessages(
                        if (restoreWarningSaved) null else joinGalleryMessages(
                            restoreWarning,
                            "This warning could not be saved for the next unlock."
                        ),
                        "Telegram Vault recovery finished, but the session expired or the phone screen was turned off. Unlock again to view the restored Vault."
                    )
                    return@launch
                }
                if (restored.kind == VaultKind.ORIGINAL) {
                    refreshAutomaticCloudBackupAfterRestore(passphrase.copyOf())
                }
                catalog = restored.catalog
                sessionPassphrase?.fill('\u0000')
                sessionPassphrase = passphrase.copyOf()
                vaultUnlockGeneration = vaultUnlockGenerationStore.advance()
                sessionVaultKind = restored.kind
                noticeSessionKindBeforeLock = restored.kind
                TelegramVaultRecoveryStateStore(context).save(
                    candidate.first,
                    TelegramVaultRecoveryState(searchComplete = true, candidates = emptyList())
                )
                pendingTelegramRecoveries = pendingTelegramRecoveries.filterNot { it.first == candidate.first && it.second == candidate.second }
                connectedCloudAccounts = runCatching {
                    SharedPreferencesCloudAccountRepository(context).getAccounts()
                }.getOrDefault(emptyList())
                currentFolder = null
                showRecycleBin = false
                selectedTelegramRecoveryCandidate = null
                showTelegramRecoveryPassword = false
                telegramRecoveryPassword = ""
                consumedNoticeKind = restored.kind
                consumedNotice = pendingUnlockNoticeStore.consumeNoticeForDisplay(restored.kind)
                message = joinGalleryMessages(
                    joinVaultUnlockMessage(consumedNotice, restoreWarning.orEmpty()),
                    if (pendingUnlockNoticeStore.read(restored.kind) != null) {
                        "A saved Vault notice could not be discarded and may be shown again at the next unlock."
                    } else null
                )
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                // After the manifest restore, never claim the existing
                // Vault was not overwritten or recovery simply failed.
                error = telegramRestoreFailureMessage(
                    manifestRestored, failure.message
                )
            } finally {
                activeTask.close()
                if (VaultSessionSecurityPolicy.hasPickerTimedOut(
                        operationStartedAt, android.os.SystemClock.elapsedRealtime()
                    ) || VaultSessionSecurityPolicy.shouldLockAfterOperation(
                        screenOffAtStart, currentVaultScreenOffSignal()
                    )
                ) {
                    val kind = consumedNoticeKind
                    val resaved = kind?.let {
                        pendingUnlockNoticeStore.reappendShown(it)
                    } ?: true
                    val previousError = error
                    lockVault()
                    showPasswordDialog = true
                    message = joinGalleryMessages(
                        if (restoreWarningSaved) null else restoreWarning,
                        if (resaved) null else joinGalleryMessages(
                            consumedNotice,
                            "This outcome could not be saved for the next unlock."
                        ),
                        previousError,
                        if (previousError != null && manifestRestored) {
                            "The session expired or the phone screen was turned off. Unlock Private Vault with the recovery password to view the restored Vault."
                        } else if (previousError != null) {
                            "Telegram Vault recovery did not finish, and the session expired or the phone screen was turned off. Unlock again and try the recovery again."
                        } else {
                            "Telegram Vault recovery finished, but the session expired or the phone screen was turned off. Unlock again to view the restored Vault."
                        }
                    )
                }
                passphrase.fill('\u0000')
                busy = false
            }
        }
    }

    fun restoreLocalVault(uri: Uri, passphrase: CharArray) {
        val operationStartedAt = android.os.SystemClock.elapsedRealtime()
        busy = true
        error = null
        val enteredCredential = passphrase.copyOf()
        // Keep the currently unlocked (possibly empty) Vault credential separate from
        // the old backup credential entered in the recovery dialog.
        val existingVaultCredential = sessionPassphrase?.copyOf()
        val screenOffAtStart = currentVaultScreenOffSignal()
        activityTaskScope.launch {
            val activeTask = AppLockActiveTaskTracker.begin()
            var restoredPassphrase: CharArray? = null
            var consumedNotice: String? = null
            var consumedNoticeKind: VaultKind? = null
            var restoreWarning: String? = null
            var restoreWarningSaved = false
            var restoreFromLocalFolder = pendingRecoveryIsLocalFolder
            try {
                val restored = withContext(Dispatchers.IO) {
                    if (restoreFromLocalFolder) {
                        factory.restoreLocalIncrementalBackup(uri, passphrase.copyOf(), existingVaultCredential?.copyOf())
                    } else {
                        val input = context.contentResolver.openInputStream(uri)
                            ?: throw IllegalStateException("Could not open the selected recovery archive.")
                        input.use { factory.restoreLocalRecovery(it, passphrase.copyOf(), VaultKind.ORIGINAL, existingVaultCredential?.copyOf()) }
                    }
                }
                restoredPassphrase = restored.vaultPassphrase
                val opened = withContext(Dispatchers.IO) {
                    factory.openByPassword(restored.vaultPassphrase.copyOf())
                }
                // Save the warning BEFORE the lock/timeout check.
                restoreWarning = if (restoreFromLocalFolder) {
                    "Vault recovery completed. Reconnect the local backup folder before relying on automatic backup."
                } else {
                    "Vault recovery completed. All local files passed authentication checks. The previous local backup remains untouched; choose a new empty folder or restore that backup before enabling automatic backup."
                }
                restoreWarningSaved = pendingUnlockNoticeStore.appendNotice(
                    restoreWarning.orEmpty(), opened.kind
                )
                if (VaultSessionSecurityPolicy.hasPickerTimedOut(
                        operationStartedAt,
                        android.os.SystemClock.elapsedRealtime()
                    ) || VaultSessionSecurityPolicy.shouldLockAfterOperation(
                        screenOffAtStart,
                        currentVaultScreenOffSignal()
                    )
                ) {
                    lockVault()
                    showPasswordDialog = true
                    message = joinGalleryMessages(
                        if (restoreWarningSaved) null else joinGalleryMessages(
                            restoreWarning,
                            "This warning could not be saved for the next unlock."
                        ),
                        if (VaultSessionSecurityPolicy.shouldLockAfterOperation(screenOffAtStart, currentVaultScreenOffSignal())) "Vault recovery finished safely, but the phone screen was turned off during it. Unlock again to view the restored files." else "Vault recovery finished safely, but the ten-minute session limit expired. Unlock again to view the restored files."
                    )
                    return@launch
                }
                if (opened.kind == VaultKind.ORIGINAL) {
                    refreshAutomaticCloudBackupAfterRestore(restored.vaultPassphrase.copyOf())
                }
                catalog = opened.catalog
                sessionPassphrase?.fill('\u0000')
                sessionPassphrase = restored.vaultPassphrase.copyOf()
                vaultUnlockGeneration = vaultUnlockGenerationStore.advance()
                if (restored.usedRecoveryCode) {
                    recoveredVaultPassword = restored.vaultPassphrase.concatToString()
                }
                if (restoreFromLocalFolder) {
                    try {
                        val backupConfiguration = LocalVaultBackupConfiguration(context)
                        if (restored.usedRecoveryCode) {
                            backupConfiguration.configureWithRecoveryCode(
                                uri, restored.vaultPassphrase.copyOf(), enteredCredential.copyOf()
                            )
                        } else {
                            // Re-establish device-local worker credentials without modifying
                            // the restored backup set. The next generation refreshes its envelope.
                            backupRecoveryCode = backupConfiguration.configureAfterRestore(
                                uri,
                                restored.vaultPassphrase.copyOf(),
                                restoredFromSelectedBackupFolder = true
                            )
                        }
                        localBackupReconnectUri = null
                        LocalVaultBackupScheduler.enqueue(context)
                        localBackupState = LocalVaultBackupStatus(context).state()
                    } catch (backupFailure: Exception) {
                        localBackupReconnectUri = uri
                        localBackupState = LocalVaultBackupStatus.STATE_ERROR
                        LocalVaultBackupStatus(context).markFailure(
                            backupFailure.message ?: "Backup folder could not be reconnected after restore."
                        )
                        localBackupError = LocalVaultBackupStatus(context).error()
                        error = "Vault restore succeeded, but the backup folder could not be reconnected: " +
                            (backupFailure.message ?: "Unknown error") +
                            ". Your restored Vault is safe. Tap Retry Backup Connection and select the folder again."
                    }
                }
                previewBitmapCache.clearOtherKind(opened.kind)
                videoPosterCache.clearOtherKind(opened.kind)
                factory.clearOtherKindPreviewCache(opened.kind)
                sessionVaultKind = opened.kind
                noticeSessionKindBeforeLock = opened.kind
                currentFolder = null
                showRecycleBin = false
                connectedCloudAccounts = runCatching {
                    SharedPreferencesCloudAccountRepository(context).getAccounts()
                }.getOrDefault(emptyList())
                if (restoreFromLocalFolder && localBackupReconnectUri == null) {
                    val reconnectedWarning =
                        "Local Vault recovery completed. Automatic incremental backup has been reconnected to this phone folder."
                    if (restoreWarningSaved && restoreWarning != null) {
                        restoreWarningSaved = pendingUnlockNoticeStore
                            .replaceNoticeSegment(
                                restoreWarning.orEmpty(), reconnectedWarning, opened.kind
                            )
                    } else {
                        restoreWarningSaved = pendingUnlockNoticeStore
                            .appendNotice(reconnectedWarning, opened.kind)
                    }
                    restoreWarning = reconnectedWarning
                }
                consumedNoticeKind = opened.kind
                consumedNotice = pendingUnlockNoticeStore.consumeNoticeForDisplay(opened.kind)
                message = joinGalleryMessages(
                    joinVaultUnlockMessage(consumedNotice, restoreWarning.orEmpty()),
                    if (pendingUnlockNoticeStore.read(opened.kind) != null) {
                        "A saved Vault notice could not be discarded and may be shown again at the next unlock."
                    } else null
                )
                pendingRecoveryUri = null
                pendingRecoveryIsLocalFolder = false
                recoveryPassword = ""
                showRecoveryPasswordDialog = false
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                error = failure.message ?: "Vault recovery failed. Existing Vault data was not overwritten."
            } finally {
                if (VaultSessionSecurityPolicy.hasPickerTimedOut(
                        operationStartedAt,
                        android.os.SystemClock.elapsedRealtime()
                    ) || VaultSessionSecurityPolicy.shouldLockAfterOperation(
                        screenOffAtStart,
                        currentVaultScreenOffSignal()
                    )
                ) {
                    val previousError = error
                    val kind = consumedNoticeKind
                    val resaved = kind?.let {
                        pendingUnlockNoticeStore.reappendShown(it)
                    } ?: true
                    lockVault()
                    showPasswordDialog = true
                    val screenOffDuringRecovery = VaultSessionSecurityPolicy.shouldLockAfterOperation(
                        screenOffAtStart, currentVaultScreenOffSignal()
                    )
                    message = joinGalleryMessages(
                        if (restoreWarningSaved) null else restoreWarning,
                        if (resaved) null else joinGalleryMessages(
                            consumedNotice,
                            "This outcome could not be saved for the next unlock."
                        ),
                        previousError?.let {
                        if (screenOffDuringRecovery) {
                            "Vault recovery was interrupted by the phone screen turning off: $it Unlock again to continue."
                        } else {
                            "Vault recovery did not finish before the ten-minute session limit expired: $it Unlock again to continue."
                        }
                    } ?: if (screenOffDuringRecovery) {
                        "Vault recovery finished, but the phone screen was turned off during it. Unlock again to view the restored files."
                    } else {
                        "Vault recovery finished, but the ten-minute session limit expired. Unlock again to view the restored files."
                    })
                }
                restoredPassphrase?.fill('\u0000')
                enteredCredential.fill('\u0000')
                activeTask.close()
                lockVaultIfScreenOffDuringOperation(screenOffAtStart)
                existingVaultCredential?.fill('\u0000')
                passphrase.fill('\u0000')
                busy = false
            }
        }
    }

    fun saveCloudGalleryFileToVault(
        cloudAccountId: String,
        entry: com.habib.storage.cloud.TelegramCloudCatalogEntry,
        plaintextFile: java.io.File,
        reportProgress: (String) -> Unit,
        complete: (Boolean, String) -> Unit
    ) {
        val credential = sessionPassphrase?.copyOf()
        val activeKind = sessionVaultKind
        if (credential == null || activeKind != VaultKind.ORIGINAL) {
            credential?.fill('\u0000')
            complete(false, "Unlock the Original Vault before saving Telegram Cloud files to it.")
            return
        }
        if (busy) {
            credential.fill('\u0000')
            complete(false, "Another Private Vault operation is already running. Try again when it finishes.")
            return
        }
        if (cloudAccountId.isBlank() || entry.entryId.isBlank()) {
            credential.fill('\u0000')
            complete(false, "The Telegram Cloud file identity could not be verified.")
            return
        }

        val screenOffAtStart = currentVaultScreenOffSignal()
        busy = true
        error = null
        activityTaskScope.launch {
            val activeTask = AppLockActiveTaskTracker.begin()
            try {
                reportProgress("Checking the existing Vault entry…")
                val opened = withContext(Dispatchers.IO) {
                    factory.openByPassword(credential.copyOf())
                }
                if (lockVaultIfScreenOffDuringOperation(screenOffAtStart)) {
                    complete(false, "The phone screen was turned off. Unlock Private Vault before retrying.")
                    return@launch
                }

                val stableFileId = telegramCloudVaultImportFileId(cloudAccountId, entry.entryId)
                val alreadySaved = telegramCloudVaultImportAlreadyExists(
                    activeFileIds = opened.catalog.files.mapTo(mutableSetOf()) { it.fileId },
                    recycleBinFileIds = opened.catalog.recycleBin.mapTo(mutableSetOf()) { it.file.fileId },
                    targetFileId = stableFileId
                )
                if (alreadySaved) {
                    catalog = opened.catalog
                    complete(true, "This Telegram Cloud file is already saved in Private Vault. No duplicate was created.")
                    return@launch
                }

                require(plaintextFile.isFile && plaintextFile.length() == entry.originalSizeBytes) {
                    "The decrypted Cloud file size could not be verified. Nothing was imported into Vault."
                }
                val targetFolder = when {
                    entry.mimeType.substringBefore(';').trim().startsWith("image/") -> "Pictures"
                    entry.mimeType.substringBefore(';').trim().startsWith("video/") -> "Videos"
                    entry.mimeType.substringBefore(';').trim().startsWith("audio/") -> "Audio"
                    else -> "Files"
                }
                reportProgress("Encrypting and saving to Private Vault…")
                withContext(Dispatchers.IO) {
                    factory.create(VaultKind.ORIGINAL).import(
                        source = plaintextFile.inputStream(),
                        displayName = entry.displayName,
                        mimeType = entry.mimeType,
                        vaultPassphrase = credential.copyOf(),
                        folder = targetFolder,
                        fileId = stableFileId
                    )
                }
                if (lockVaultIfScreenOffDuringOperation(screenOffAtStart)) {
                    complete(false, "Vault import finished, but the phone screen was turned off. Unlock Private Vault to verify the result.")
                    return@launch
                }

                reportProgress("Verifying the encrypted Vault catalogue…")
                val refreshed = withContext(Dispatchers.IO) {
                    factory.openByPassword(credential.copyOf())
                }
                if (lockVaultIfScreenOffDuringOperation(screenOffAtStart)) {
                    complete(false, "Vault import finished, but the phone screen was turned off. Unlock Private Vault to verify the result.")
                    return@launch
                }
                check(refreshed.catalog.files.any { it.fileId == stableFileId }) {
                    "Vault import could not be confirmed in the encrypted catalogue. Check Vault before retrying."
                }
                catalog = refreshed.catalog
                message = "1 Telegram Cloud file was encrypted and added to Private Vault."
                complete(true, "Saved ${entry.displayName} to Private Vault. The Telegram Cloud original was not changed.")
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                complete(false, "Save to Vault was interrupted. Check Private Vault before retrying.")
                throw cancelled
            } catch (failure: Exception) {
                complete(false, failure.message ?: "Could not securely save this Telegram Cloud file to Private Vault.")
            } finally {
                credential.fill('\u0000')
                activeTask.close()
                busy = false
            }
        }
    }

    fun openVaultAndImport(
        passphrase: CharArray,
        imports: List<Uri>,
        targetFolder: String = "Files",
        importStartedAtElapsedRealtime: Long = 0L,
        importScreenOffGenerationAtStart: Int? = null,
        importEvidenceKnown: Boolean = true
    ) {
        val operationStartedAt = importStartedAtElapsedRealtime.takeIf { it > 0L }
            ?: vaultImportStartedAt.takeIf { it > 0L }
            ?: android.os.SystemClock.elapsedRealtime()
        val operationScreenOffAtStart = importScreenOffGenerationAtStart ?: currentVaultScreenOffSignal()
        val importRejectedForScreenOff = VaultSessionSecurityPolicy.shouldLockAfterOperation(
            operationScreenOffAtStart,
            currentVaultScreenOffSignal()
        )
        val importDeadlineExpired = VaultSessionSecurityPolicy.hasPickerTimedOut(
            operationStartedAt,
            android.os.SystemClock.elapsedRealtime()
        )
        if (!importEvidenceKnown && imports.isNotEmpty()) {
            imports.forEach { VaultInstalledAppArchiveFiles.deleteFromUri(context.cacheDir, it) }
            // Evidence lost: reject the selection neutrally, save the
            // outcome, and do NOT lock a fresh session for it.
            passphrase.fill('\u0000')
            pendingUris = emptyList()
            vaultImportStartedAt = 0L
            val report = "The pending Vault import expired or was interrupted, so its selection was discarded. No files were imported. Unlock Private Vault and select files again."
            // Episode-stable marker: selection identity only, never
            // the current time/screen-off generation (evidence is
            // lost, so those would mint a duplicate on every retry).
            // URIs are hashed into the token, never stored raw.
            val evidenceLostToken = evidenceLostImportToken(
                vaultImportOperationToken, targetFolder,
                imports.map { it.toString() }
            )
            val alreadyReported = PendingExpiredNoticeStore(context)
                .hasReportedNotice(
                    PendingExpiredNoticeStore.KEY_PRIVATE_VAULT,
                    evidenceLostToken, report
                )
            val savedNotice = PendingExpiredNoticeStore(context).appendNoticeOnce(
                PendingExpiredNoticeStore.KEY_PRIVATE_VAULT,
                evidenceLostToken,
                report
            )
            showPasswordDialog = true
            message = joinGalleryMessages(
                if (alreadyReported) {
                    "A previous Vault import outcome was saved and will be shown when that Vault is unlocked."
                } else if (savedNotice && catalog != null &&
                    sessionVaultKind == VaultKind.ORIGINAL && !isLiveAppLocked()
                ) {
                    PendingExpiredNoticeStore(context).removeNoticeForDisplay(
                        PendingExpiredNoticeStore.KEY_PRIVATE_VAULT, report
                    )
                    report
                } else if (savedNotice) {
                    "A previous Vault import outcome was saved and will be shown when that Vault is unlocked."
                } else report,
                if (savedNotice) null else
                    "This outcome could not be saved for the next unlock."
            )
            return
        }
        if (importRejectedForScreenOff || importDeadlineExpired) {
            imports.forEach { VaultInstalledAppArchiveFiles.deleteFromUri(context.cacheDir, it) }
            passphrase.fill('\u0000')
            pendingUris = emptyList()
            vaultImportStartedAt = 0L
            lockVault()
            showPasswordDialog = true
            message = if (importRejectedForScreenOff) {
                "The phone screen was turned off while Gallery was open. The pending selection was discarded. Unlock again and select files again."
            } else {
                "The ten-minute Vault import limit expired while Gallery was open. Unlock again and select files again."
            }
            return
        }
        val isFirstVaultCreation = !factory.hasVault()
        busy = true
        error = null
        message = null
        val screenOffAtStart = operationScreenOffAtStart
        activityTaskScope.launch {
            val activeTask = AppLockActiveTaskTracker.begin()
            var consumedNotice: String? = null
            var consumedNoticeKind: VaultKind? = null
            var unlockWarning: String? = null
            try {
            imports.forEach { VaultInstalledAppArchiveFiles.beginImport(context.cacheDir, it) }
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    var opened = factory.openByPassword(passphrase.copyOf())
                    var importedCount = 0
                    val failures = mutableListOf<String>()
                    val importedMediaUris = mutableListOf<Uri>()
                    var unsupportedMediaSourceCount = 0
                    if (imports.isNotEmpty()) {
                        val service = factory.create(opened.kind)
                        imports.forEach { uri ->
                            if (VaultSessionSecurityPolicy.shouldRejectPickerResult(
                                    operationStartedAt,
                                    android.os.SystemClock.elapsedRealtime(),
                                    operationScreenOffAtStart,
                                    currentVaultScreenOffSignal()
                                )
                            ) throw VaultImportDeadlineExceededException()
                            try {
                                val resolver = context.contentResolver
                                val metadata = if (uri.scheme == "file") null else resolver.query(
                                    uri,
                                    arrayOf(OpenableColumns.DISPLAY_NAME),
                                    null, null, null
                                )?.use { cursor ->
                                    if (cursor.moveToFirst()) {
                                        val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                                        if (nameIndex >= 0) cursor.getString(nameIndex) else null
                                    } else null
                                }
                                val displayName = metadata?.takeIf { it.isNotBlank() }
                                    ?: uri.lastPathSegment?.takeIf { it.isNotBlank() }
                                    ?: "Imported file"
                                val mime = resolver.getType(uri)
                                VaultFolderImportPolicy.validate(targetFolder, displayName, mime)?.let { reason ->
                                    throw IllegalArgumentException(reason)
                                }
                                val input = resolver.openInputStream(uri) ?: throw IllegalStateException("Cannot open $displayName")
                                val importedFile = input.use { source ->
                                    service.import(
                                        source = source,
                                        displayName = displayName,
                                        mimeType = mime,
                                        vaultPassphrase = passphrase.copyOf(),
                                        folder = targetFolder
                                    )
                                }
                                importedCount++
                                if (VaultSessionSecurityPolicy.shouldRejectPickerResult(
                                        operationStartedAt,
                                        android.os.SystemClock.elapsedRealtime(),
                                        operationScreenOffAtStart,
                                        currentVaultScreenOffSignal()
                                    )
                                ) throw VaultImportDeadlineExceededException()
                                if (mime?.startsWith("image/") == true || mime?.startsWith("video/") == true) {
                                    val mediaUri = mediaStoreUriForVaultImport(context, uri, mime)
                                    if (mediaUri != null && factory.recordGallerySourceProof(
                                            mediaUri,
                                            importedFile,
                                            passphrase.copyOf(),
                                            opened.kind
                                        )
                                    ) {
                                        importedMediaUris += mediaUri
                                    } else {
                                        // Without a fresh content-identity proof, never ask Android
                                        // to delete the selected Gallery item.
                                        unsupportedMediaSourceCount++
                                    }
                                }
                            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                                throw cancelled
                            } catch (failure: Exception) {
                                if (failure is VaultImportDeadlineExceededException) throw failure
                                failures += failure.message ?: "Import failed"
                            }
                        }
                    }
                    if (VaultSessionSecurityPolicy.shouldRejectPickerResult(
                            operationStartedAt,
                            android.os.SystemClock.elapsedRealtime(),
                            operationScreenOffAtStart,
                            currentVaultScreenOffSignal()
                        )
                    ) throw VaultImportDeadlineExceededException()
                    if (imports.isNotEmpty() && importedCount > 0) {
                        opened = factory.openByPassword(passphrase.copyOf())
                    }
                    VaultImportBatchResult(opened, importedCount, failures, importedMediaUris.distinct(), unsupportedMediaSourceCount)
                }
            }
            result.exceptionOrNull()?.let { failure ->
                if (failure is kotlinx.coroutines.CancellationException) throw failure
            }
            result.onSuccess { batch ->
                if (VaultSessionSecurityPolicy.hasPickerTimedOut(
                        operationStartedAt,
                        android.os.SystemClock.elapsedRealtime()
                    ) || VaultSessionSecurityPolicy.shouldLockAfterOperation(
                        screenOffAtStart,
                        currentVaultScreenOffSignal()
                    )
                ) {
                    lockVault()
                    showPasswordDialog = true
                    pendingUris = emptyList()
                    message = if (VaultSessionSecurityPolicy.shouldLockAfterOperation(screenOffAtStart, currentVaultScreenOffSignal())) "Vault import finished safely, but the phone screen was turned off during it. Unlock again to view the imported files." else "Vault import finished safely, but the ten-minute session limit expired. Unlock again to view the imported files."
                    return@onSuccess
                }
                val opened = batch.opened
                val count = batch.importedCount
                val failures = batch.failures
                if (sessionPassphrase == null) clearVaultThumbnails()
                catalog = opened.catalog
                connectedCloudAccounts = runCatching {
                    SharedPreferencesCloudAccountRepository(context).getAccounts()
                }.onFailure {
                    error = "Vault opened, but connected-drive metadata could not be read: ${it.message ?: "Unknown error"}"
                }.getOrDefault(emptyList())
                sessionPassphrase?.fill('\u0000')
                sessionPassphrase = passphrase.copyOf()
                vaultUnlockGeneration = vaultUnlockGenerationStore.advance()
                previewBitmapCache.clearOtherKind(opened.kind)
                videoPosterCache.clearOtherKind(opened.kind)
                factory.clearOtherKindPreviewCache(opened.kind)
                sessionVaultKind = opened.kind
                noticeSessionKindBeforeLock = opened.kind
                if (isFirstVaultCreation && opened.kind == VaultKind.ORIGINAL &&
                    !LocalVaultBackupConfiguration(context).isConfigured()
                ) {
                    showLocalBackupSetupPrompt = true
                }
                // Every successful unlock must start at the Vault root. The same screen
                // instance is reused when switching between Original and Fake Vaults;
                // stale folder/Recycle Bin navigation can otherwise hide the root folders.
                currentFolder = null
                showRecycleBin = false
                if (opened.kind == VaultKind.ORIGINAL) {
                    runCatching {
                        val cloudCredential = VaultCloudBackupCredentialStore(context)
                        if (BackupSettingsRepository(context).getSettings().automaticBackupEnabled) {
                            cloudCredential.saveOriginalVaultPassword(passphrase.copyOf())
                            VaultCloudBackupScheduler.enqueue(context)
                        } else {
                            cloudCredential.clear()
                        }
                    }.onFailure {
                        error = "Vault unlocked, but automatic cloud-backup credentials could not be secured: ${it.message ?: "Unknown error"}"
                    }
                }
                if (opened.kind == VaultKind.ORIGINAL && LocalVaultBackupConfiguration(context).isConfigured()) {
                    // Reconcile any catalogue commit that may have happened immediately before process death.
                    LocalVaultBackupScheduler.enqueue(context)
                }
                pendingUris = emptyList()
                val unlockMessage = if (count > 0) "$count file(s) encrypted and added to Private Vault."
                    else if (opened.catalog.files.isEmpty()) "Private Vault is ready. Choose files to add."
                    else "Vault unlocked."
                unlockWarning = unlockMessage
                consumedNoticeKind = opened.kind
                consumedNotice = pendingUnlockNoticeStore.consumeNoticeForDisplay(opened.kind)
                message = joinGalleryMessages(
                    joinVaultUnlockMessage(consumedNotice, unlockMessage),
                    if (pendingUnlockNoticeStore.read(opened.kind) != null) {
                        "A saved Vault notice could not be discarded and may be shown again at the next unlock."
                    } else null
                )
                if (count > 0 && batch.importedMediaUris.isNotEmpty()) {
                    val stillVerified = withContext(Dispatchers.IO) {
                        batch.importedMediaUris.filter(factory::isGallerySourceVerified)
                    }
                    val changedSinceImport = batch.importedMediaUris.size - stillVerified.size
                    if (changedSinceImport > 0) {
                        error = joinGalleryMessages(
                            "$count file(s) were encrypted in Vault. $changedSinceImport Gallery file(s) changed or could not be re-verified after import. They were not deleted; import the current files first.",
                            if (batch.unsupportedMediaSourceCount > 0) {
                                "${batch.unsupportedMediaSourceCount} source file(s) could not be safely matched for removal; their originals were not changed by this request."
                            } else null
                        )
                    }
                    if (stillVerified.isNotEmpty()) {
                        val accounting =
                            "$count file(s) were encrypted in Vault; removal of " +
                                "${stillVerified.size} verified original media file(s) was not requested. " +
                                "${batch.unsupportedMediaSourceCount} source file(s) could not be safely matched for removal and were not changed by this request. " +
                                "$changedSinceImport Gallery file(s) changed or could not be re-verified and were not deleted."
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                            val priorError = error
                            if (!guardVaultPermissionLaunch("source_delete")) {
                                error = joinGalleryMessages(priorError, error, accounting)
                            } else {
                                // In-memory pending is set only after begin
                                // succeeds, so a failed begin cannot erase a
                                // previous operation's state.
                                var attemptedToken: String? = null
                                var savedRecord = false
                                runCatching {
                                    // Recheck immediately before requesting deletion. The proof
                                    // binds this URI to the exact encrypted Vault object.
                                    val verifiedAgain = stillVerified.filter(factory::isGallerySourceVerified)
                                    check(verifiedAgain.size == stillVerified.size) {
                                        "A Gallery file changed after import. It was kept; import the current file before deleting it."
                                    }
                                    val request = MediaStore.createDeleteRequest(
                                        context.contentResolver,
                                        verifiedAgain
                                    )
                                    val permissionToken = beginVaultPermissionDialog(
                                        pickerKind = "private-vault-source-delete",
                                        startedAtElapsedRealtime = operationStartedAt,
                                        screenOffGenerationAtStart = operationScreenOffAtStart
                                    ) ?: error("The previous Android picker is still active.")
                                    attemptedToken = permissionToken
                                    sourceDeletePermissionToken = permissionToken
                                    pendingSourceDeleteUris = verifiedAgain
                                    pendingSourceDeleteImportedCount = count
                                    pendingSourceDeleteUnsupportedCount = batch.unsupportedMediaSourceCount
                                    VaultPendingPermissionStore(context).save(VaultPendingPermissionResult(
                                        operation = "source_delete",
                                        token = permissionToken,
                                        startedAtElapsedRealtime = permissionDialogStartedAt,
                                        screenOffGeneration = permissionDialogScreenOffAtStart,
                                        unlockGenerationAtStart = permissionDialogUnlockGenerationAtStart,
                                        sourceUris = verifiedAgain,
                                        importedCount = count,
                                        unsupportedCount = batch.unsupportedMediaSourceCount,
                                        vaultKind = opened.kind
                                    ))
                                    savedRecord = true
                                    sourceDeleteLauncher.launch(IntentSenderRequest.Builder(request.intentSender).build())
                                }.onFailure { failure ->
                                    var clearNote: String? = null
                                    var noticeSaved = false
                                    attemptedToken?.let { token ->
                                        if (savedRecord) {
                                            // Keep the saved record as an orphan:
                                            // reconciliation verifies and reports
                                            // the originals instead of losing them.
                                            clearNote =
                                                "The saved source-delete request was kept and will be verified and reported when Private Vault is reopened or another permission request starts."
                                        } else if (!VaultPendingPermissionStore(context)
                                                .clear("source_delete", token)
                                        ) {
                                            clearNote =
                                                "The saved source-delete record could not be discarded; it will be verified and reported again."
                                        }
                                        // Persist BEFORE committing the picker
                                        // session / clearing evidence. The
                                        // tombstone stops orphan reconcile
                                        // from reporting this token again.
                                        noticeSaved = appendVaultNoticeOnce(
                                            joinGalleryMessages(
                                                "Vault copy is safely encrypted, but Android could not safely request removal: ${failure.message ?: "Unknown error"}",
                                                accounting, clearNote
                                            ),
                                            opened.kind, true, token
                                        )
                                        if (noticeSaved) {
                                            (context as? MainActivity)
                                                ?.commitFinishExternalPicker(
                                                    "private-vault-source-delete", token
                                                )
                                        }
                                        if (noticeSaved) {
                                            if (sourceDeletePermissionToken == token) {
                                                sourceDeletePermissionToken = null
                                            }
                                            PendingPickerLaunchEvidenceStore(context)
                                                .clearIfToken(
                                                    "private-vault-source-delete", token
                                                )
                                        }
                                    }
                                    if (attemptedToken != null &&
                                        sourceDeletePermissionToken == null
                                    ) {
                                        pendingSourceDeleteUris = emptyList()
                                        pendingSourceDeleteImportedCount = 0
                                        pendingSourceDeleteUnsupportedCount = 0
                                    }
                                    error = joinGalleryMessages(
                                        priorError,
                                        "Vault copy is safely encrypted, but Android could not safely request removal: ${failure.message ?: "Unknown error"}",
                                        accounting,
                                        clearNote
                                    )
                                }
                            }
                        } else {
                            error = joinGalleryMessages(
                                error,
                                "Vault copy is safely encrypted. Removing originals requires Android 11 or newer, so removal was not requested.",
                                accounting
                            )
                        }
                    }
                } else if (count > 0 && batch.unsupportedMediaSourceCount > 0) {
                    error = "Vault copy is safely encrypted. ${batch.unsupportedMediaSourceCount} source file(s) could not be verified as the same imported file or do not support safe MediaStore removal; originals remain unchanged."
                }
                // Join, never overwrite: error may already carry the
                // source-delete accounting/guard report from above.
                if (failures.isNotEmpty()) {
                    error = joinGalleryMessages(error, failures.joinToString("\n"))
                }
                val pendingCount = if (opened.kind == VaultKind.ORIGINAL) factory.pendingImportCount() else 0
                if (pendingCount > 0) {
                    error = joinGalleryMessages(
                        error,
                        "$pendingCount encrypted transfer(s) are still waiting to import. They remain protected and will retry the next time you unlock Vault."
                    )
                }
            }.onFailure {
                error = it.message ?: "Unable to open Private Vault. Check your password."
            }
            } finally {
                if (VaultSessionSecurityPolicy.hasPickerTimedOut(
                        operationStartedAt,
                        android.os.SystemClock.elapsedRealtime()
                    ) || VaultSessionSecurityPolicy.shouldLockAfterOperation(
                        screenOffAtStart,
                        currentVaultScreenOffSignal()
                    )
                ) {
                    val previousError = error
                    val kind = consumedNoticeKind
                    val resaved = kind?.let {
                        pendingUnlockNoticeStore.reappendShown(it)
                    } ?: true
                    // Save the unlock outcome before locking so the
                    // locked screen shows only neutral text.
                    val unlockWarningSaved = if (unlockWarning != null && kind != null) {
                        pendingUnlockNoticeStore.appendNotice(unlockWarning.orEmpty(), kind)
                    } else true
                    lockVault()
                    showPasswordDialog = true
                    pendingUris = emptyList()
                    val screenOffDuringImport = VaultSessionSecurityPolicy.shouldLockAfterOperation(
                        screenOffAtStart, currentVaultScreenOffSignal()
                    )
                    message = joinGalleryMessages(
                        if (unlockWarningSaved) null else unlockWarning,
                        if (resaved) null else joinGalleryMessages(
                            consumedNotice,
                            "This outcome could not be saved for the next unlock."
                        ),
                        previousError?.let {
                        if (screenOffDuringImport) {
                            "Vault import was interrupted by the phone screen turning off: $it Unlock again to continue."
                        } else {
                            "Vault import did not finish before the ten-minute session limit expired: $it Unlock again to continue."
                        }
                    } ?: if (screenOffDuringImport) {
                        "Vault import finished, but the phone screen was turned off during it. Unlock again to view the imported files."
                    } else {
                        "Vault import finished, but the ten-minute session limit expired. Unlock again to view the imported files."
                    })
                }
                // Clean handed-off app archives exactly once after import success/failure/cancel.
                imports.forEach { VaultInstalledAppArchiveFiles.finishImport(context.cacheDir, it) }
                // Clear the UI-owned password buffer even if the coroutine is cancelled.
                activeTask.close()
                lockVaultIfScreenOffDuringOperation(screenOffAtStart)
                passphrase.fill('\u0000')
                if (vaultImportStartedAt == operationStartedAt) vaultImportStartedAt = 0L
                busy = false
            }
        }
    }

    fun createRecoveryArchiveDocument(treeUri: Uri): Uri {
        val resolver = context.contentResolver
        val treeId = DocumentsContract.getTreeDocumentId(treeUri)
        val rootUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, treeId)
        fun childDocuments(parent: Uri): List<Triple<String, String, String>> {
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(
                treeUri, DocumentsContract.getDocumentId(parent)
            )
            return resolver.query(
                childrenUri,
                arrayOf(
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                    DocumentsContract.Document.COLUMN_MIME_TYPE
                ),
                null, null, null
            )?.use { cursor ->
                buildList {
                    while (cursor.moveToNext()) {
                        add(Triple(cursor.getString(0), cursor.getString(1), cursor.getString(2)))
                    }
                }
            }.orEmpty()
        }
        val appFolder = childDocuments(rootUri).firstOrNull {
            it.second == "Habib Storage" &&
                it.third == DocumentsContract.Document.MIME_TYPE_DIR
        }?.let { DocumentsContract.buildDocumentUriUsingTree(treeUri, it.first) }
            ?: DocumentsContract.createDocument(
                resolver, rootUri, DocumentsContract.Document.MIME_TYPE_DIR, "Habib Storage"
            )
            ?: throw IllegalStateException("Could not create the Habib Storage backup folder.")
        val existingNames = childDocuments(appFolder).map { it.second }.toSet()
        val baseName = "Habib-Storage-Vault-Recovery"
        var suffix = 1
        var fileName = "$baseName.zip"
        while (fileName in existingNames) {
            suffix++
            fileName = "$baseName-$suffix.zip"
            check(suffix < 10_000) { "Could not create a unique recovery archive name." }
        }
        return DocumentsContract.createDocument(resolver, appFolder, "application/zip", fileName)
            ?: throw IllegalStateException("Could not create the Vault recovery archive.")
    }

    suspend fun configureLocalBackupFolder(treeUri: Uri) {
        val screenOffAtStart = currentVaultScreenOffSignal()
        val credential = sessionPassphrase?.copyOf()
        try {
            require(sessionVaultKind == VaultKind.ORIGINAL) {
                "Automatic local backup is available only for the Original Vault."
            }
            val recoveryCode = withContext(Dispatchers.IO) {
                val configuration = LocalVaultBackupConfiguration(context)
                val passphrase = credential ?: throw IllegalStateException("Unlock the Original Vault first.")
                if (localBackupReconnectUri != null) {
                    configuration.configureAfterRestore(
                        treeUri,
                        passphrase,
                        restoredFromSelectedBackupFolder = localBackupReconnectUri == treeUri
                    )
                } else {
                    configuration.configure(treeUri, passphrase)
                }
            }
            if (lockVaultIfScreenOffDuringOperation(screenOffAtStart)) return
            localBackupReconnectUri = null
            localBackupError = null
            backupRecoveryCode = recoveryCode
            LocalVaultBackupScheduler.enqueue(context)
            localBackupState = LocalVaultBackupStatus(context).state()
            message = "Automatic phone-local incremental backup is set up. Save this Recovery Code separately. Existing backup generations are preserved."
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            error = failure.message ?: "Could not configure automatic phone-local backup."
        } finally {
            credential?.fill('\u0000')
            lockVaultIfScreenOffDuringOperation(screenOffAtStart)
        }
    }

    val recoveryBackupLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { treeUri ->
        val pickerExpired = finishVaultExternalPicker(if (treeUri != null) 1 else 0, "folder", "private-vault-recovery-backup", recoveryBackupPickerToken ?: (context as? MainActivity)?.currentExternalPickerToken("private-vault-recovery-backup"))
        if (!pickerExpired && treeUri != null) {
            val screenOffAtStart = currentVaultScreenOffSignal()
            scope.launch {
                try {
                    require(sessionVaultKind == VaultKind.ORIGINAL) {
                        "Automatic local backup is available only for the Original Vault."
                    }
                    require(LocalVaultBackupLocationPolicy.isPhoneLocalTree(treeUri)) {
                        "Choose phone Internal storage or an SD card. Cloud providers are not supported."
                    }
                    context.contentResolver.takePersistableUriPermission(
                        treeUri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                    )
                    val hasExistingBackup = withContext(Dispatchers.IO) {
                        LocalVaultIncrementalBackupStore(context).hasExistingBackupContent(treeUri)
                    }
                    if (lockVaultIfScreenOffDuringOperation(screenOffAtStart)) return@launch
                    if (hasExistingBackup) {
                        pendingLocalBackupTreeUri = treeUri
                        showExistingLocalBackupWarning = true
                    } else {
                        configureLocalBackupFolder(treeUri)
                    }
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    error = failure.message ?: "Could not inspect the selected phone-local backup folder."
                }
            }
        }
    }

    val recoveryRestoreLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        val expired = finishVaultExternalPicker(if (uri != null) 1 else 0, "backup file", "private-vault-recovery-restore", recoveryRestorePickerToken ?: (context as? MainActivity)?.currentExternalPickerToken("private-vault-recovery-restore"))
        if (!expired && uri != null) {
            pendingRecoveryUri = uri
            pendingRecoveryIsLocalFolder = false
            recoveryPassword = ""
            showRecoveryPasswordDialog = true
        }
    }
    val localRecoveryFolderLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        val expired = finishVaultExternalPicker(if (uri != null) 1 else 0, "folder", "private-vault-local-recovery-folder", localRecoveryFolderPickerToken ?: (context as? MainActivity)?.currentExternalPickerToken("private-vault-local-recovery-folder"))
        if (!expired && uri != null) {
            try {
                require(LocalVaultBackupLocationPolicy.isPhoneLocalTree(uri)) {
                    "Choose the phone-local backup folder. Cloud providers are not supported."
                }
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
                pendingRecoveryUri = uri
                pendingRecoveryIsLocalFolder = true
                recoveryPassword = ""
                showRecoveryPasswordDialog = true
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                error = failure.message ?: "Could not access the selected phone-local backup folder."
            }
        }
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        val pickerActivity = context as? MainActivity
        if (vaultFilesPickerToken == null && pickerActivity != null) {
            vaultFilesPickerToken = pickerActivity.currentExternalPickerToken("private-vault-files")
            if (vaultImportOperationToken == null) {
                vaultImportOperationToken = vaultImportPendingStore.readAny()
                    ?.takeIf { it.pickerToken == vaultFilesPickerToken }?.operationToken
            }
        }
        if (pickerActivity == null ||
            !pickerActivity.isExternalPickerTokenCurrent("private-vault-files", vaultFilesPickerToken)
        ) {
            // Stale callback: joined + persisted, never silent; a
            // newer import's state stays untouched.
            reportStaleVaultCallback(
                "An expired Vault file-picker result was discarded because it no longer matched the current request. No files were imported by this callback.",
                    token = vaultFilesPickerToken
            )
            return@rememberLauncherForActivityResult
        }
        val savedImport = vaultImportPendingStore.read(vaultImportOperationToken)
        val importStartedAt = savedImport?.startedAtElapsedRealtime ?: 0L
        val targetFolder = savedImport?.targetFolder
        val screenOffAtStart = savedImport?.screenOffGeneration ?: currentVaultScreenOffSignal()
        val expired = finishVaultExternalPicker(uris.size, "file", "private-vault-files", vaultFilesPickerToken)
        showVaultGalleryPicker = false
        if (savedImport == null) {
            val hasCorrupt = vaultImportPendingStore.hasCorruptRecord()
            pendingUris = emptyList()
            vaultImportStartedAt = 0L
            val corruptNote = corruptVaultNote("Vault import", hasCorrupt) {
                vaultImportPendingStore.clearCorruptRecord()
            }
            message = when {
                corruptNote != null -> corruptNote
                vaultImportPendingStore.readAny() != null ->
                    "A different previous Vault import is still saved and was not overwritten; reopen Private Vault so it can be verified and reported."
                else ->
                    "The file-picker result had no matching saved Vault import operation. No files were imported."
            }
        } else if (!VaultSessionSecurityPolicy.shouldKeepSelectedPickerUris(expired) || uris.isEmpty()) {
            pendingUris = emptyList()
            vaultImportStartedAt = 0L
            if (expired) {
                showPasswordDialog = true
            } else if (uris.isEmpty()) {
                message = "No files were selected. Private Vault was not changed."
            }
        } else if (targetFolder.isNullOrBlank()) {
            pendingUris = emptyList()
            vaultImportStartedAt = 0L
            error = "The saved Vault import destination is missing. No files were imported."
        } else {
            pendingUris = uris
            // Restore the ORIGINAL deadline/folder: the password dialog must
            // never grant a fresh ten-minute window for this selection.
            vaultImportStartedAt = importStartedAt
            vaultPickerScreenOffAtStart = screenOffAtStart
            importTargetFolder = targetFolder
            val activePassphrase = sessionPassphrase
            if (activePassphrase != null) openVaultAndImport(
                activePassphrase.copyOf(), uris, targetFolder, importStartedAt,
                screenOffAtStart
            ) else showPasswordDialog = true
        }
    }

    /**
     * Launch gate for Gallery/documents import. A corrupt record is
     * cleared+reported; a live record blocks (except live Gallery ->
     * Browse continuity); an expired/orphan record — including this
     * session's own Gallery record after its deadline, which used to
     * wedge Browse behind the save backstop — is reconciled: notice
     * saved kind-bound first, record cleared, outcome reported, and
     * the launch blocked so the next tap starts fresh.
     */
    fun vaultImportLaunchBlocked(forDocumentsBrowse: Boolean): Boolean {
        if (vaultImportPendingStore.hasCorruptRecord()) {
            reportCorruptVaultRecord("Vault import") {
                vaultImportPendingStore.clearCorruptRecord()
            }
            return true
        }
        val record = vaultImportPendingStore.readAny() ?: return false
        val activity = context as? MainActivity
        val expired = VaultSessionSecurityPolicy.shouldRejectPickerResult(
            record.startedAtElapsedRealtime,
            android.os.SystemClock.elapsedRealtime(),
            record.screenOffGeneration,
            currentVaultScreenOffSignal()
        )
        val liveGallery = record.source == "gallery" && showVaultGalleryPicker &&
            record.operationToken == vaultImportOperationToken && !expired
        val liveDocuments = record.source == "documents" && activity != null &&
            activity.isExternalPickerTokenCurrent(
                "private-vault-files", record.pickerToken
            ) && !activity.externalPickerRestoredAfterProcessDeath(
                "private-vault-files", record.pickerToken
            ) && !expired
        if (liveGallery && forDocumentsBrowse) return false
        if (liveGallery || liveDocuments) {
            error = "A previous Vault import is still pending. Finish or cancel it before choosing files again."
            return true
        }
        // Expired/orphan: reconcile under the process-wide claim.
        if (!vaultImportPendingStore.tryClaimReconcile(record.operationToken)) {
            error = "A previous Vault import is already being verified; its outcome will be reported once. Try again in a moment."
            return true
        }
        try {
            val current = vaultImportPendingStore.read(record.operationToken)
                ?: return true
            val processDeath = (current.source == "gallery" &&
                VaultGalleryImportProcessKnowledge.knownOperationToken !=
                current.operationToken) ||
                (activity?.externalPickerRestoredAfterProcessDeath(
                    "private-vault-files", current.pickerToken
                ) == true)
            val screenOff = current.screenOffGeneration != currentVaultScreenOffSignal()
            val report = "A previous Vault import was interrupted before files were chosen" +
                when {
                    processDeath -> " because the app was restarted"
                    screenOff -> " after the phone screen was turned off"
                    VaultSessionSecurityPolicy.hasPickerTimedOut(
                        current.startedAtElapsedRealtime,
                        android.os.SystemClock.elapsedRealtime()
                    ) -> " after the ten-minute limit expired"
                    else -> ""
                } +
                ". No files were imported. Unlock Private Vault and choose files again."
            val alreadyReported = vaultNoticeAlreadyReported(
                current.vaultKind, current.vaultKindKnown, current.operationToken
            )
            val noticeSaved = appendVaultNoticeOnce(
                report, current.vaultKind, current.vaultKindKnown,
                current.operationToken
            )
            val cleared = noticeSaved &&
                vaultImportPendingStore.clear(current.operationToken)
            if (vaultImportOperationToken == current.operationToken) {
                vaultImportOperationToken = null
            }
            showVaultGalleryPicker = false
            pendingUris = emptyList()
            vaultPickerStartedAt = 0L
            vaultImportStartedAt = 0L
            val clearNote = when {
                !noticeSaved ->
                    "This outcome could not be saved for the next unlock, so the saved import record was kept and will be reported again."
                !cleared ->
                    "The saved import record could not be discarded; it will be reported again without duplicating its notice."
                else -> null
            }
            if (clearNote != null && !alreadyReported) {
                appendVaultNoticeOnce(
                    clearNote, current.vaultKind, current.vaultKindKnown,
                    current.operationToken + ":clear"
                )
            }
            val fullReport = joinGalleryMessages(
                if (alreadyReported) null else report, clearNote
            )
            if (current.unlockGenerationAtStart > 0 &&
                shouldLockVaultForExpiredPermissionCallback(
                    current.unlockGenerationAtStart, vaultUnlockGeneration
                ) && (expired || screenOff)
            ) {
                lockVault()
                showPasswordDialog = true
                if (!noticeSaved) message = fullReport
                else if (fullReport.isNotBlank()) message = joinGalleryMessages(
                    message,
                    "A previous Vault import outcome was saved and will be shown when that Vault is unlocked."
                )
            } else {
                showVaultOutcomeSegments(
                    fullReport,
                    listOfNotNull(
                        report.takeIf { noticeSaved && !alreadyReported },
                        clearNote.takeIf { !alreadyReported }
                    ),
                    current.vaultKind, current.vaultKindKnown,
                    "A previous Vault import outcome was saved and will be shown when that Vault is unlocked."
                )
            }
            return true
        } finally {
            vaultImportPendingStore.releaseReconcileClaim(record.operationToken)
        }
    }

    /**
     * End the in-app Gallery picker (cancel/dismiss/expired selection):
     * the outcome is persisted kind-bound BEFORE the import record is
     * cleared, a newer unlock session is never locked by this stale
     * picker, and the notice is shown+consumed only in its own session.
     */
    fun finishVaultGalleryPicker(
        saved: VaultImportPendingOperation?,
        report: String,
        expired: Boolean
    ) {
        val alreadyReported = saved != null && vaultNoticeAlreadyReported(
            saved.vaultKind, saved.vaultKindKnown, saved.operationToken
        )
        val noticeSaved = if (!expired) {
            true
        } else if (saved != null) {
            appendVaultNoticeOnce(
                report, saved.vaultKind, saved.vaultKindKnown, saved.operationToken
            )
        } else {
            PendingExpiredNoticeStore(context).appendNoticeOnce(
                PendingExpiredNoticeStore.KEY_PRIVATE_VAULT,
                deterministicNoticeToken(
                    "vault-gallery-picker-expired",
                    vaultPickerStartedAt.toString(),
                    vaultPickerScreenOffAtStart.toString(),
                    vaultUnlockGeneration.toString(),
                    report
                ),
                report
            )
        }
        var clearNote: String? = null
        if (saved != null) {
            if (expired && !noticeSaved) {
                clearNote = "This outcome could not be saved for the next unlock, so the saved import record was kept and will be reported again."
            } else if (!vaultImportPendingStore.clear(saved.operationToken)) {
                clearNote = "The saved import record could not be discarded; it will be reported again without duplicating its notice."
            }
        }
        if (!expired || noticeSaved) {
            vaultImportOperationToken = null
            vaultPickerStartedAt = 0L
            vaultImportStartedAt = 0L
            vaultPickerScreenOffAtStart = currentVaultScreenOffSignal()
            pendingUris = emptyList()
        }
        showVaultGalleryPicker = false
        if (expired && clearNote != null && saved != null) {
            appendVaultNoticeOnce(
                clearNote, saved.vaultKind, saved.vaultKindKnown,
                saved.operationToken + ":clear"
            )
        }
        val fullReport = joinGalleryMessages(
            if (alreadyReported) null else report, clearNote
        )
        val generationAtStart = saved?.unlockGenerationAtStart
            ?: VaultSessionSecurityPolicy.UNKNOWN_UNLOCK_GENERATION
        if (expired && generationAtStart > 0 &&
            shouldLockVaultForExpiredPermissionCallback(
                generationAtStart, vaultUnlockGeneration
            )
        ) {
            lockVault()
            showPasswordDialog = true
            if (!noticeSaved) message = fullReport
            else if (fullReport.isNotBlank()) message =
                "A previous Vault picker outcome was saved and will be shown when that Vault is unlocked."
        } else if (!expired) {
            if (!isLiveAppLocked()) message = joinGalleryMessages(message, fullReport)
        } else if (saved != null) {
            showVaultOutcomeSegments(
                fullReport,
                listOfNotNull(
                    report.takeIf { noticeSaved && !alreadyReported },
                    clearNote.takeIf { !alreadyReported }
                ),
                saved.vaultKind, saved.vaultKindKnown,
                "A previous Vault picker outcome was saved and will be shown when that Vault is unlocked."
            )
        } else if (!isLiveAppLocked()) {
            message = joinGalleryMessages(
                message,
                if (noticeSaved) {
                    "A previous Vault picker outcome was saved and will be shown when that Vault is unlocked."
                } else {
                    "A previous Vault picker outcome could not be saved for the next unlock."
                },
                clearNote
            )
        }
    }

    fun launchVaultGallery(folder: String) {
        if (vaultImportLaunchBlocked(forDocumentsBrowse = false)) return
        importTargetFolder = folder
        val now = android.os.SystemClock.elapsedRealtime()
        val screenOffGeneration = currentVaultScreenOffSignal()
        val operationToken = java.util.UUID.randomUUID().toString()
        val saved = runCatching { vaultImportPendingStore.save(VaultImportPendingOperation(
            operationToken = operationToken,
            startedAtElapsedRealtime = now,
            screenOffGeneration = screenOffGeneration,
            targetFolder = folder,
            source = "gallery",
            vaultKind = sessionVaultKind ?: VaultKind.ORIGINAL,
            vaultKindKnown = sessionVaultKind != null,
            unlockGenerationAtStart = vaultUnlockGeneration
        )) }
        if (saved.isFailure) {
            error = "Could not preserve the pending Vault import. No files were selected."
            return
        }
        vaultImportOperationToken = operationToken
        VaultGalleryImportProcessKnowledge.knownOperationToken = operationToken
        vaultPickerStartedAt = now
        vaultImportStartedAt = now
        vaultPickerScreenOffAtStart = screenOffGeneration
        lastVaultPickerScreenOffMessageGeneration = -1
        showVaultGalleryPicker = true
    }

    fun launchVaultPicker(folder: String) {
        if (vaultImportLaunchBlocked(forDocumentsBrowse = true)) return
        importTargetFolder = folder
        val now = android.os.SystemClock.elapsedRealtime()
        val screenOffGeneration = currentVaultScreenOffSignal()
        // Reuse the original deadline only for live Gallery->Browse
        // continuity; an orphan/stale record must not poison a fresh pick.
        val existing = vaultImportPendingStore.read(vaultImportOperationToken)?.takeIf {
            it.source == "gallery" && showVaultGalleryPicker &&
                !VaultSessionSecurityPolicy.shouldRejectPickerResult(
                    it.startedAtElapsedRealtime, now,
                    it.screenOffGeneration, screenOffGeneration
                )
        }
        val operationToken = existing?.operationToken ?: java.util.UUID.randomUUID().toString()
        val pending = existing?.copy(targetFolder = folder, source = "documents", pickerToken = null)
            ?: VaultImportPendingOperation(
                operationToken = operationToken,
                startedAtElapsedRealtime = now,
                screenOffGeneration = screenOffGeneration,
                targetFolder = folder,
                source = "documents",
                vaultKind = sessionVaultKind ?: VaultKind.ORIGINAL,
                vaultKindKnown = sessionVaultKind != null,
                unlockGenerationAtStart = vaultUnlockGeneration
            )
        val root = folder.substringBefore('/')
        val mime = when (root) {
            "Pictures" -> "image/*"
            "Videos" -> "video/*"
            "Audio" -> "audio/*"
            "Apps" -> "application/vnd.android.package-archive"
            else -> "*/*"
        }
        val mimeTypes = if (root == "Apps") {
            // Vault Apps accepts both the app-backup archive and individual APK files.
            arrayOf("application/zip", "application/vnd.android.package-archive")
        } else {
            arrayOf(mime)
        }
        val activity = context as? MainActivity
        var launchedToken: String? = null
        val failure = if (activity != null) {
            activity.launchExternalPickerSafelyWithToken("private-vault-files") { token ->
                launchedToken = token
                // Persist the pending import bound to this launch token only
                // after the picker slot is ours; a failed begin must not
                // overwrite a previous operation's pending state.
                vaultImportPendingStore.save(pending.copy(pickerToken = token))
                vaultImportOperationToken = operationToken
                vaultPickerStartedAt = pending.startedAtElapsedRealtime
                vaultImportStartedAt = pending.startedAtElapsedRealtime
                vaultPickerScreenOffAtStart = pending.screenOffGeneration
                lastVaultPickerScreenOffMessageGeneration = -1
                showVaultGalleryPicker = false
                vaultFilesPickerToken = token
                picker.launch(mimeTypes)
            }
        } else {
            IllegalStateException("The file picker needs the main app screen. Nothing was opened.")
        }
        if (failure != null) {
            val report = "Could not open the file picker: ${failure.message ?: "Unknown error"}"
            // A reused live Gallery record is NOT cleared on a documents
            // launch failure; a fresh record clears only after persist.
            val alreadyReported = vaultNoticeAlreadyReported(
                pending.vaultKind, pending.vaultKindKnown,
                operationToken + ":launch", report
            )
            val noticeSaved = if (launchedToken != null) {
                appendVaultNoticeOnce(
                    report, pending.vaultKind, pending.vaultKindKnown,
                    operationToken + ":launch"
                )
            } else false
            if (launchedToken != null && noticeSaved) {
                activity?.commitFinishExternalPicker(
                    "private-vault-files", launchedToken
                )
                if (existing == null) {
                    vaultImportPendingStore.clear(operationToken)
                    vaultImportOperationToken = null
                }
                vaultFilesPickerToken = null
                vaultPickerStartedAt = 0L
                vaultImportStartedAt = 0L
                pendingUris = emptyList()
            }
            showVaultOutcomeSegments(
                joinGalleryMessages(
                    if (alreadyReported) null else report,
                    if (launchedToken != null && !noticeSaved) {
                        "This outcome could not be saved, so the saved import record was kept and will be reported again."
                    } else null
                ),
                listOfNotNull(
                    report.takeIf { noticeSaved && !alreadyReported }
                ),
                pending.vaultKind, pending.vaultKindKnown,
                "A previous Vault import outcome was saved and will be shown when that Vault is unlocked.",
                useError = true
            )
        }
    }

    fun persistCatalog(
        successMessage: String,
        mutation: (VaultCatalog) -> VaultCatalog,
        afterSave: (() -> Unit)? = null,
        onFailure: ((Throwable) -> Unit)? = null
    ) {
        val credential = sessionPassphrase?.copyOf()
        val activeKind = sessionVaultKind
        if (credential == null || activeKind == null) {
            credential?.fill('\u0000')
            val failure = IllegalStateException("Unlock the Vault before changing files.")
            if (onFailure != null) onFailure(failure) else error = failure.message
            return
        }
        // The mutation is applied to the latest committed catalogue while the
        // storage lock is held; never persist a stale Compose snapshot.
        busy = true
        error = null
        val screenOffAtStart = currentVaultScreenOffSignal()
        activityTaskScope.launch {
            val activeTask = AppLockActiveTaskTracker.begin()
            try {
                val result = withContext(Dispatchers.IO) {
                    runCatching {
                        val saveCredential = credential.copyOf()
                        try {
                            factory.updateCatalog(saveCredential, activeKind, mutation)
                        } finally {
                            saveCredential.fill('\u0000')
                        }
                    }
                }
                result.onSuccess { latest ->
                    if (lockVaultIfScreenOffDuringOperation(screenOffAtStart)) return@onSuccess
                    catalog?.files.orEmpty().forEach { previous ->
                        val current = latest.files.firstOrNull { it.fileId == previous.fileId }
                        if (current == null || current.encryptedName != previous.encryptedName ||
                            current.encryptedFolder != previous.encryptedFolder
                        ) {
                            factory.invalidatePreviewCache(activeKind, previous.fileId)
                            previewBitmapCache.remove(activeKind, previous.fileId)
                            videoPosterCache.remove(activeKind, previous.fileId)
                            thumbnailCache.remove(previous.fileId)
                        }
                    }
                    catalog = latest
                    if (activeKind == VaultKind.ORIGINAL) factory.reconcileVerifiedGallerySources(latest)
                    message = successMessage
                    afterSave?.invoke()
                }
                    .onFailure { failure ->
                    if (onFailure != null) onFailure(failure)
                    else error = failure.message ?: "Unable to save Vault changes."
                }
            } finally {
                activeTask.close()
                lockVaultIfScreenOffDuringOperation(screenOffAtStart)
                credential.fill('\u0000')
                busy = false
            }
        }
    }

    fun purgeRecycleBinEntries(fileIds: Set<String>, successMessage: String) {
        val purgeKind = sessionVaultKind ?: return
        val current = catalog ?: return
        val objectIds = try {
            VaultCatalogMutations.orphanedLocalEncryptedObjectIdsAfterRecycleBinRemoval(current, fileIds)
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            error = failure.message ?: "Could not prepare Recycle Bin cleanup."
            return
        }
        persistCatalog(
            successMessage,
            mutation = { latest -> latest.copy(recycleBin = latest.recycleBin.filterNot { it.file.fileId in fileIds }) }
        ) {
            factory.invalidatePreviewCaches(purgeKind, fileIds) { fileId ->
                previewBitmapCache.remove(purgeKind, fileId)
                videoPosterCache.remove(purgeKind, fileId)
                context.imageLoader.memoryCache?.remove(
                    MemoryCache.Key(previewBitmapCache.key(purgeKind, fileId))
                )
                context.imageLoader.memoryCache?.remove(
                    MemoryCache.Key("vault-thumb-${purgeKind.name.lowercase()}-$fileId")
                )
                thumbnailCache.remove(fileId)?.let(factory::releasePreviewFile)
            }
            val screenOffAtStart = currentVaultScreenOffSignal()
            scope.launch {
                val cleanup = withContext(Dispatchers.IO) {
                    objectIds.mapNotNull { objectId ->
                        runCatching {
                            factory.deleteLocalEncryptedObject(objectId, purgeKind)
                        }.exceptionOrNull()
                    }
                }
                if (lockVaultIfScreenOffDuringOperation(screenOffAtStart)) return@launch
                message = when {
                    cleanup.isNotEmpty() -> "$successMessage Some unused encrypted storage could not be cleaned up; your remaining Vault files are safe."
                    objectIds.isEmpty() -> "$successMessage No unshared local encrypted objects needed cleanup."
                    else -> "$successMessage ${objectIds.size} unused encrypted object(s) permanently removed. Cloud copies were not changed."
                }
            }
        }
    }

    fun prefetchAdjacentVaultPreviews(
        selected: VaultCatalogFile,
        kind: VaultKind,
        passphrase: CharArray
    ) {
        val folder = currentFolder ?: selected.encryptedFolder ?: return
        val neighbors = listOf(-1, 1).mapNotNull { direction ->
            VaultPreviewNavigation.adjacent(
                files = catalog?.files.orEmpty(),
                currentFileId = selected.fileId,
                folder = folder,
                direction = direction
            )
        }.filter { !it.localEncryptedObjectId.isNullOrBlank() }
        if (neighbors.isEmpty()) return
        previewPrefetchJob?.cancel()
        val credential = passphrase.copyOf()
        val screenOffAtStart = currentVaultScreenOffSignal()
        previewPrefetchJob = scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    for (neighbor in neighbors) {
                        if (currentVaultScreenOffSignal() != screenOffAtStart) break
                        val extension = vaultPreviewCacheExtension(neighbor) ?: continue
                        if (factory.findCachedPreview(kind, neighbor.fileId, extension) != null) continue
                        val objectId = neighbor.localEncryptedObjectId ?: continue
                        val fileCredential = credential.copyOf()
                        try {
                            val decrypted = try {
                                when {
                                    extension == "pdf" ->
                                        factory.decryptPdfPreview(objectId, fileCredential, kind, neighbor.fileId)
                                    extension in setOf("mp4", "m4v", "3gp", "webm", "mkv", "mov") ->
                                        factory.decryptVideoPreview(objectId, extension, fileCredential, kind, neighbor.fileId)
                                    extension in setOf("mp3", "m4a", "aac", "wav", "ogg", "flac", "opus", "amr") ->
                                        factory.decryptAudioPreview(objectId, extension, fileCredential, kind, neighbor.fileId)
                                    else ->
                                        factory.decryptImagePreview(objectId, extension, fileCredential, kind, neighbor.fileId)
                                }
                            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                                throw cancelled
                            } catch (_: Exception) {
                                null
                            }
                            // Cached entries are retained; oversized one-off files are discarded.
                            decrypted?.let(factory::releasePreviewFile)
                        } finally {
                            fileCredential.fill('\u0000')
                        }
                    }
                }
            } finally {
                credential.fill('\u0000')
            }
        }
    }

    fun navigateVaultPreview(step: Int) {
        val selected = previewFile ?: return
        val activeFolder = currentFolder ?: selected.encryptedFolder ?: return
        VaultPreviewNavigation.adjacent(
            files = catalog?.files.orEmpty(),
            currentFileId = selected.fileId,
            folder = activeFolder,
            direction = step
        )?.let { adjacent ->
            // Resolve cache synchronously so a cache hit never flashes the Secure Preview dialog.
            val kind = sessionVaultKind
            val cached = kind?.let { activeKind ->
                vaultPreviewCacheExtension(adjacent)?.let { extension ->
                    factory.findCachedPreview(activeKind, adjacent.fileId, extension)
                }
            }
            previewError = null
            previewContentFile = cached
            previewFile = adjacent
            if (cached != null) {
                sessionPassphrase?.let { prefetchAdjacentVaultPreviews(adjacent, kind ?: return@let, it) }
            }
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            previewPrefetchJob?.cancel()
            previewPrefetchJob = null
            TelegramCloudGallerySessionHolder.clear(context)
            sessionPassphrase = clearVaultSessionPassphrase(sessionPassphrase)
        }
    }

    DisposableEffect(previewContentFile) {
        val activePreview = previewContentFile
        onDispose { activePreview?.let(factory::releasePreviewFile) }
    }

    LaunchedEffect(previewFile, sessionPassphrase) {
        val selected = previewFile
        val activePassphrase = sessionPassphrase
        if (selected != null && previewContentFile == null && !previewing) {
            val fileExtension = selected.encryptedName.substringAfterLast('.', "").lowercase()
            val isImage = selected.encryptedMimeType?.startsWith("image/") == true ||
                fileExtension in setOf("jpg", "jpeg", "png", "webp", "gif", "bmp", "heic", "heif")
            val isVideo = selected.encryptedMimeType?.startsWith("video/") == true ||
                fileExtension in setOf("mp4", "m4v", "3gp", "webm", "mkv", "mov")
            val isAudio = selected.encryptedMimeType?.startsWith("audio/") == true ||
                fileExtension in setOf("mp3", "m4a", "aac", "wav", "ogg", "flac", "opus", "amr")
            val isPdf = selected.encryptedMimeType?.equals("application/pdf", ignoreCase = true) == true ||
                fileExtension == "pdf"
            if (!isImage && !isVideo && !isAudio && !isPdf) {
                previewError = "Preview is available for image, video, audio, and PDF files."
            } else if (activePassphrase == null) {
                previewError = "Unlock the Vault to preview this file."
            } else {
                val cacheKind = sessionVaultKind
                if (cacheKind != null) {
                    val cacheExtension = when {
                        isPdf -> "pdf"
                        isVideo -> previewVideoExtensionForMime(selected.encryptedMimeType, selected.encryptedName)
                        isAudio -> previewAudioExtensionForMime(selected.encryptedMimeType, selected.encryptedName)
                        else -> previewExtensionForMime(selected.encryptedMimeType, selected.encryptedName)
                    }
                    factory.findCachedPreview(cacheKind, selected.fileId, cacheExtension)?.let { cached ->
                        previewContentFile = cached
                        previewError = null
                        prefetchAdjacentVaultPreviews(selected, cacheKind, activePassphrase)
                        return@LaunchedEffect
                    }
                }
                previewing = true
                previewError = if (selected.localEncryptedObjectId == null) {
                    "Downloading the encrypted backup from Telegram…"
                } else null
                val entered = activePassphrase.copyOf()
                val activeKind = sessionVaultKind
                if (activeKind == null) {
                    entered.fill('\u0000')
                    previewError = "Unlock the Vault to preview this file."
                    previewing = false
                    return@LaunchedEffect
                }
                val screenOffAtStart = currentVaultScreenOffSignal()
                val activeTask = AppLockActiveTaskTracker.begin()
                try {
                    val result = withContext(Dispatchers.IO) {
                        runCatching {
                            val preview = if (selected.localEncryptedObjectId.isNullOrBlank()) {
                                check(activeKind == VaultKind.ORIGINAL) {
                                    "Remote Telegram recovery is available only for the Original Vault."
                                }
                                val extension = when {
                                    isPdf -> "pdf"
                                    isVideo -> previewVideoExtensionForMime(selected.encryptedMimeType, selected.encryptedName)
                                    isAudio -> previewAudioExtensionForMime(selected.encryptedMimeType, selected.encryptedName)
                                    else -> previewExtensionForMime(selected.encryptedMimeType, selected.encryptedName)
                                }
                                factory.decryptTelegramPreview(selected, extension, entered.copyOf())
                            } else {
                                val objectId = selected.localEncryptedObjectId
                                when {
                                    isPdf -> factory.decryptPdfPreview(objectId, entered.copyOf(), activeKind, selected.fileId)
                                    isVideo -> factory.decryptVideoPreview(
                                        objectId,
                                        previewVideoExtensionForMime(selected.encryptedMimeType, selected.encryptedName),
                                        entered.copyOf(),
                                        activeKind,
                                        selected.fileId
                                    )
                                    isAudio -> factory.decryptAudioPreview(
                                        objectId,
                                        previewAudioExtensionForMime(selected.encryptedMimeType, selected.encryptedName),
                                        entered.copyOf(),
                                        activeKind,
                                        selected.fileId
                                    )
                                    else -> factory.decryptImagePreview(
                                        objectId,
                                        previewExtensionForMime(selected.encryptedMimeType, selected.encryptedName),
                                        entered.copyOf(),
                                        activeKind,
                                        selected.fileId
                                    )
                                }
                            }
                            selected to preview
                        }
                    }
                    result.onSuccess { (readyFile, preview) ->
                        if (VaultSessionSecurityPolicy.shouldLockAfterOperation(
                                screenOffAtStart,
                                currentVaultScreenOffSignal()
                            )
                        ) {
                            factory.releasePreviewFile(preview)
                            lockVaultIfScreenOffDuringOperation(screenOffAtStart)
                        } else {
                            previewFile = readyFile
                            previewContentFile = preview
                            previewError = null
                            prefetchAdjacentVaultPreviews(readyFile, activeKind, activePassphrase)
                        }
                    }.onFailure {
                        previewError = it.message ?: "Unable to download or decrypt this file preview."
                    }
                } finally {
                    activeTask.close()
                    lockVaultIfScreenOffDuringOperation(screenOffAtStart)
                    entered.fill('\u0000')
                    previewing = false
                }
            }
        }
    }

    if (previewFile != null && previewContentFile == null) {
        AlertDialog(
            onDismissRequest = { if (!previewing) { previewFile = null; previewError = null } },
            title = { Text("Secure Preview") },
            text = {
                Column {
                    Text(
                        previewError ?: "Opening your encrypted file securely…",
                        color = if (previewError == null) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error,
                        fontSize = 12.sp
                    )
                    if (previewing) {
                        Spacer(Modifier.height(12.dp))
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = !previewing,
                    onClick = { previewFile = null; previewError = null }
                ) { Text("Close") }
            }
        )
    }

    val activePreviewBitmapKey = previewFile?.let {
        previewBitmapCache.key(sessionVaultKind ?: VaultKind.ORIGINAL, it.fileId)
    }

    if (previewContentFile != null && previewFile != null) {
        SharedMediaPreviewDialog(
            source = PreviewMediaSource.FileSource(previewContentFile!!),
            displayName = previewFile!!.encryptedName,
            sourceMimeType = previewFile!!.encryptedMimeType,
            imageCacheKey = activePreviewBitmapKey,
            cachedImageBitmap = activePreviewBitmapKey?.let(previewBitmapCache::get),
            onImageBitmapReady = { bitmap ->
                activePreviewBitmapKey?.let { previewBitmapCache.put(it, bitmap) }
            },
            cachedVideoPoster = activePreviewBitmapKey?.let(videoPosterCache::get),
            onVideoPosterReady = { bitmap ->
                activePreviewBitmapKey?.let { videoPosterCache.put(it, bitmap) }
            },
            onDismiss = {
                previewContentFile = null
                previewFile = null
                previewPassword = ""
            },
            footerText = "Temporary decrypted preview — stored only in app-private cache.",
            onRename = {
                val selected = previewFile
                previewContentFile = null
                previewFile = null
                previewError = null
                if (selected != null) {
                    fileToRename = selected
                    renamedFileName = selected.encryptedName
                    fileRenameDialogError = null
                }
            },
            onDelete = {
                val selected = previewFile
                previewContentFile = null
                previewFile = null
                previewError = null
                if (selected != null) fileToDelete = selected
            },
            onCopyToGallery = {
                previewFile?.let(::requestGalleryCopy)
            },
            onSwipeNext = { navigateVaultPreview(+1) },
            onSwipePrevious = { navigateVaultPreview(-1) }
        )
    }

    val dismissVaultPasswordDialog: () -> Unit = {
        if (!busy) {
            showPasswordDialog = false
            pendingUris.forEach { VaultInstalledAppArchiveFiles.deleteFromUri(context.cacheDir, it) }
            pendingUris = emptyList()
            vaultImportStartedAt = 0L
            vaultPickerStartedAt = 0L
            vaultPickerScreenOffAtStart = currentVaultScreenOffSignal()
            password = ""
            passwordConfirmation = ""
        }
    }

    if (showPasswordDialog) {
        AlertDialog(
            onDismissRequest = dismissVaultPasswordDialog,
            title = { Text(if (factory.hasVault()) "Unlock Private Vault" else "Create Private Vault") },
            text = {
                Column {
                    Text(
                        if (factory.hasVault() && pendingUris.isNotEmpty()) "Enter your existing Vault password to import selected files."
                        else if (factory.hasVault()) "Enter your existing Vault password to unlock Private Vault."
                        else "Create a Vault password. A separate recovery code will be generated when you create a backup.",
                        fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(Modifier.height(12.dp))
                    OutlinedTextField(
                        value = password,
                        onValueChange = { password = it },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        label = { Text("Vault password") },
                        visualTransformation = if (showPassword) VisualTransformation.None else PasswordVisualTransformation(),
                        trailingIcon = {
                            IconButton(onClick = { showPassword = !showPassword }) {
                                Icon(if (showPassword) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                                    contentDescription = if (showPassword) "Hide password" else "Show password")
                            }
                        },
                        enabled = !busy
                    )
                    if (!factory.hasVault()) {
                        OutlinedTextField(
                            value = passwordConfirmation,
                            onValueChange = { passwordConfirmation = it },
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true,
                            label = { Text("Confirm Vault password") },
                            visualTransformation = if (showPassword) VisualTransformation.None else PasswordVisualTransformation(),
                            enabled = !busy
                        )
                        if (passwordConfirmation.isNotEmpty() && password != passwordConfirmation) {
                            Text("Passwords do not match.", fontSize = 11.sp, color = MaterialTheme.colorScheme.error)
                        }
                        Text("Use at least 6 characters. Keep it safe; it is not stored by the app.", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = !busy && password.length >= 6 && (factory.hasVault() || password == passwordConfirmation),
                    onClick = {
                        val entered = password.toCharArray()
                        password = ""
                        passwordConfirmation = ""
                        showPasswordDialog = false
                        val unlockContext = VaultSessionSecurityPolicy.createUnlockAttemptContext(
                            nowElapsedRealtime = android.os.SystemClock.elapsedRealtime(),
                            currentScreenOffGeneration = currentVaultScreenOffSignal(),
                            hasPendingImports = pendingUris.isNotEmpty(),
                            pendingImportStartedAt = vaultImportStartedAt,
                            pendingImportScreenOffGeneration = vaultPickerScreenOffAtStart
                        )
                        openVaultAndImport(
                            entered, pendingUris, importTargetFolder,
                            unlockContext.startedAtElapsedRealtime,
                            unlockContext.screenOffGeneration,
                            importEvidenceKnown = unlockContext.evidenceKnown
                        )
                    }
                ) { Text(if (factory.hasVault()) "Unlock & Import" else "Create & Import") }
            },
            dismissButton = {
                TextButton(enabled = !busy, onClick = dismissVaultPasswordDialog) { Text("Cancel") }
            }
        )
    }

    if (showExistingLocalBackupWarning) {
        AlertDialog(
            onDismissRequest = {
                showExistingLocalBackupWarning = false
                pendingLocalBackupTreeUri = null
            },
            title = { Text("Existing Backup Found") },
            text = {
                Text(
                    "This folder already contains backup data. Habib Storage will preserve all existing backup generations and will not delete them. If this is an older Vault backup and the current Vault is empty, backup will be stopped to protect the older recovery data. Restore the old Vault or choose a new folder.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontSize = 13.sp
                )
            },
            confirmButton = {
                TextButton(
                    enabled = !busy,
                    onClick = {
                        val selected = pendingLocalBackupTreeUri
                        pendingLocalBackupTreeUri = null
                        showExistingLocalBackupWarning = false
                        if (selected != null) scope.launch { configureLocalBackupFolder(selected) }
                    }
                ) { Text("Continue") }
            },
            dismissButton = {
                TextButton(onClick = {
                    showExistingLocalBackupWarning = false
                    pendingLocalBackupTreeUri = null
                }) { Text("Cancel") }
            }
        )
    }

    if (showLocalBackupSetupPrompt) {
        AlertDialog(
            onDismissRequest = { showLocalBackupSetupPrompt = false },
            title = { Text("Enable Local Backup?") },
            text = {
                Text(
                    "Choose a phone folder once. Habib Storage will create its backup folder there and automatically back up your Original Vault. You can skip this and enable it later.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontSize = 13.sp
                )
            },
            confirmButton = {
                TextButton(
                    enabled = !busy,
                    onClick = {
                        showLocalBackupSetupPrompt = false
                        launchVaultExternalPicker("private-vault-recovery-backup", "Could not open the backup-folder picker", { recoveryBackupPickerToken = it }) { recoveryBackupLauncher.launch(null) }
                    }
                ) { Text("Allow") }
            },
            dismissButton = {
                TextButton(onClick = { showLocalBackupSetupPrompt = false }) { Text("Not now") }
            }
        )
    }

    fun performTelegramDownload(target: VaultCatalogFile, saveOutsideVault: Boolean) {
        val downloadCredential = sessionPassphrase?.copyOf()
        val refreshCredential = if (saveOutsideVault) null else sessionPassphrase?.copyOf()
        val destination = if (saveOutsideVault) downloadLocationRepository.getLocation() else null
        if (downloadCredential == null || (!saveOutsideVault && refreshCredential == null) ||
            (saveOutsideVault && destination == null)
        ) {
            downloadCredential?.fill('\u0000')
            refreshCredential?.fill('\u0000')
            error = when {
                sessionPassphrase == null -> "Unlock the Vault before downloading this file."
                saveOutsideVault && destination == null -> "Choose a folder in Cloud Download Location before saving outside the Vault."
                else -> "Could not prepare the download. Please try again."
            }
            return
        }
        val downloadKind = sessionVaultKind
        if (saveOutsideVault && downloadKind == null) {
            downloadCredential.fill('\u0000')
            refreshCredential?.fill('\u0000')
            error = "Unlock the Vault before downloading this file."
            return
        }
        fileToDownload = null
        val screenOffAtStart = currentVaultScreenOffSignal()
        activityTaskScope.launch {
            val activeTask = AppLockActiveTaskTracker.begin()
            busy = true
            try {
                if (saveOutsideVault) {
                    withContext(Dispatchers.IO) {
                        factory.exportFileToPhone(
                            target,
                            downloadCredential,
                            destination!!.treeUri,
                            downloadKind!!
                        )
                    }
                    message = "File saved to ${destination!!.displayName}. The Telegram copy was not changed."
                } else {
                    withContext(Dispatchers.IO) {
                        factory.downloadFileFromTelegram(target.fileId, downloadCredential)
                    }
                    val refreshed = withContext(Dispatchers.IO) {
                        factory.verifyOriginalVaultPassword(refreshCredential!!)
                    }
                    if (lockVaultIfScreenOffDuringOperation(screenOffAtStart)) {
                        message = "Telegram download finished, but the phone screen was turned off. Unlock again to view the Vault."
                        return@launch
                    }
                    catalog = refreshed
                    if (sessionVaultKind == VaultKind.ORIGINAL &&
                        LocalVaultBackupConfiguration(context).isConfigured()
                    ) {
                        LocalVaultBackupScheduler.enqueue(context)
                        localBackupState = LocalVaultBackupStatus(context).state()
                        localBackupError = null
                    }
                    message = "Encrypted Telegram copy downloaded and verified in this Vault. Local backup has been queued if configured."
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                downloadCredential.fill('\u0000')
                refreshCredential?.fill('\u0000')
                error = failure.message ?: "Could not download this Telegram file."
            } finally {
                activeTask.close()
                lockVaultIfScreenOffDuringOperation(screenOffAtStart)
                downloadCredential.fill('\u0000')
                refreshCredential?.fill('\u0000')
                busy = false
            }
        }
    }

    if (fileToDownload != null) {
        val downloadFile = fileToDownload!!
        AlertDialog(
            onDismissRequest = { if (!busy) fileToDownload = null },
            title = { Text("Save Vault File to Phone") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Save an unencrypted copy of this Vault file to a folder on your phone.", color = MaterialTheme.colorScheme.onSurface, fontSize = 13.sp)
                    if (downloadFile.localEncryptedObjectId.isNullOrBlank()) {
                        Text("Download to Vault keeps an encrypted copy inside Private Vault.", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
                    }
                    Text(
                        savedDownloadLocation?.let { "Phone folder: ${it.displayName}" }
                            ?: "Choose a phone folder to continue. The encrypted Vault original will remain unchanged.",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        fontSize = 12.sp
                    )
                }
            },
            confirmButton = {
                Column(Modifier.fillMaxWidth()) {
                    if (downloadFile.localEncryptedObjectId.isNullOrBlank()) {
                        TextButton(
                            modifier = Modifier.fillMaxWidth(),
                            enabled = !busy,
                            onClick = { performTelegramDownload(downloadFile, saveOutsideVault = false) }
                        ) { Text("Download to Vault") }
                    }
                    TextButton(
                        modifier = Modifier.fillMaxWidth(),
                        enabled = !busy,
                        onClick = {
                            if (savedDownloadLocation == null) {
                                launchVaultExternalPicker("private-vault-phone-folder", "Could not open the phone download-folder picker", { phoneExportFolderPickerToken = it }) { phoneExportFolderPicker.launch(null) }
                            } else {
                                performTelegramDownload(downloadFile, saveOutsideVault = true)
                            }
                        }
                    ) { Text(if (savedDownloadLocation == null) "Choose Folder" else "Save to Phone") }
                }
            },
            dismissButton = {
                TextButton(enabled = !busy, onClick = { fileToDownload = null }) { Text("Cancel") }
            }
        )
    }

    if (fileToBackup != null) {
        val backupFile = fileToBackup!!
        AlertDialog(
            onDismissRequest = {
                if (!busy) {
                    fileToBackup = null
                    selectedTelegramBackupAccountIds = emptySet()
                }
            },
            title = { Text("Back up to Telegram Private Channel") },
            text = {
                Column(
                    modifier = Modifier.fillMaxWidth().heightIn(max = 320.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        "The file is encrypted by Habib Storage before upload. Telegram receives only an opaque encrypted document, not a viewable photo, video, or PDF.",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        fontSize = 12.sp
                    )
                    if (connectedTelegramAccounts.isEmpty()) {
                        Text(
                            "No connected Telegram account is available. Connect a Telegram account first.",
                            color = MaterialTheme.colorScheme.error,
                            fontSize = 12.sp
                        )
                    } else {
                        Text("Choose where to store this encrypted copy:", color = MaterialTheme.colorScheme.onSurface, fontWeight = FontWeight.SemiBold, fontSize = 12.sp)
                        connectedTelegramAccounts.forEach { account ->
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Checkbox(
                                    checked = account.id in selectedTelegramBackupAccountIds,
                                    onCheckedChange = { checked ->
                                        selectedTelegramBackupAccountIds =
                                            if (checked) selectedTelegramBackupAccountIds + account.id
                                            else selectedTelegramBackupAccountIds - account.id
                                    },
                                    enabled = !busy
                                )
                                Column {
                                    Text(account.displayName, color = MaterialTheme.colorScheme.onSurface, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text("A private channel will be created automatically if needed.", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 10.sp)
                                }
                            }
                        }
                    }
                    Text(
                        "Local encrypted storage is released only after the selected Telegram copy is verified.",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        fontSize = 11.sp
                    )
                }
            },
            confirmButton = {
                TextButton(
                    enabled = !busy &&
                        selectedTelegramBackupAccountIds.isNotEmpty() &&
                        connectedTelegramAccounts.isNotEmpty() &&
                        backupFile.localEncryptedObjectId != null,
                    onClick = {
                        val active = sessionPassphrase
                        if (active == null) {
                            error = "Unlock the Original Vault before backing up."
                            return@TextButton
                        }
                        val selectedIds = selectedTelegramBackupAccountIds.toSet()
                        val uploadPassword = active.copyOf()
                        val refreshPassword = active.copyOf()
                        fileToBackup = null
                        selectedTelegramBackupAccountIds = emptySet()
                        busy = true
                        error = null
                        val screenOffAtStart = currentVaultScreenOffSignal()
                        activityTaskScope.launch {
                            val activeTask = AppLockActiveTaskTracker.begin()
                            try {
                                val uploadResult = withContext(Dispatchers.IO) {
                                    runCatching {
                                        factory.uploadFileToTelegram(backupFile.fileId, uploadPassword, selectedIds)
                                    }
                                }
                                val refreshedCatalog = withContext(Dispatchers.IO) {
                                    runCatching { factory.openCatalog(refreshPassword) }
                                }
                                if (lockVaultIfScreenOffDuringOperation(screenOffAtStart)) return@launch
                                refreshedCatalog.onSuccess {
                                    if (!lockVaultIfScreenOffDuringOperation(screenOffAtStart)) catalog = it
                                }.onFailure { error = it.message ?: "Backup completed, but the Vault list could not refresh." }
                                // Telegram upload updates destination receipts in the encrypted
                                // Vault catalogue; include that metadata change in local backup.
                                if (sessionVaultKind == VaultKind.ORIGINAL &&
                                    LocalVaultBackupConfiguration(context).isConfigured()
                                ) {
                                    LocalVaultBackupScheduler.enqueue(context)
                                    localBackupState = LocalVaultBackupStatus(context).state()
                                    localBackupError = null
                                }
                                uploadResult.onSuccess { result ->
                                    val allSelectedVerified = selectedIds.all { it in result.verifiedDestinationIds }
                                    if (allSelectedVerified && result.failedDestinationIds.isEmpty()) {
                                        message = "Encrypted Telegram backup verified. The Original Vault copy remains safely stored on this phone and available offline."
                                    } else {
                                        error = "Some Telegram backups could not be verified. The Original Vault local copy remains safely stored on this phone."
                                    }
                                }.onFailure {
                                    error = it.message ?: "Telegram backup failed. The local encrypted original was kept."
                                }
                            } finally {
                                activeTask.close()
                                lockVaultIfScreenOffDuringOperation(screenOffAtStart)
                                busy = false
                            }
                        }
                    }
                ) { Text(if (busy) "Uploading…" else "Upload encrypted copy") }
            },
            dismissButton = {
                TextButton(
                    enabled = !busy,
                    onClick = {
                        fileToBackup = null
                        selectedTelegramBackupAccountIds = emptySet()
                    }
                ) { Text("Cancel") }
            }
        )
    }

    if (backupRecoveryCode != null) {
        AlertDialog(
            onDismissRequest = { },
            title = { Text("Save Your Vault Recovery Code") },
            text = {
                Column {
                    Text("Keep this code somewhere separate from your phone and backup archive. It can recover your previous Vault password if you forget it. If you lose both the code and password, the encrypted backup cannot be opened.", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
                    Spacer(Modifier.height(12.dp))
                    Text(backupRecoveryCode!!.chunked(8).joinToString("\n"), color = MaterialTheme.colorScheme.onSurface, fontWeight = FontWeight.Bold, fontSize = 18.sp)
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    context.getSystemService(android.content.ClipboardManager::class.java)
                        ?.setPrimaryClip(android.content.ClipData.newPlainText("Vault recovery code", backupRecoveryCode.orEmpty()))
                    message = "Recovery code copied. Store it safely and separately from the backup."
                }) { Text("Copy Code") }
            },
            dismissButton = {
                TextButton(onClick = { backupRecoveryCode = null }) { Text("I Saved It") }
            }
        )
    }

    if (recoveredVaultPassword != null) {
        AlertDialog(
            onDismissRequest = { },
            title = { Text("Previous Vault Password Recovered") },
            text = {
                Column {
                    Text("Your previous Vault password was recovered using the recovery code. Save it securely; it is still the password used to unlock this Vault.", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
                    Spacer(Modifier.height(12.dp))
                    Text(recoveredVaultPassword!!, color = MaterialTheme.colorScheme.onSurface, fontWeight = FontWeight.Bold, fontSize = 18.sp)
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    context.getSystemService(android.content.ClipboardManager::class.java)
                        ?.setPrimaryClip(android.content.ClipData.newPlainText("Recovered Vault password", recoveredVaultPassword.orEmpty()))
                    message = "Recovered Vault password copied. Store it safely."
                }) { Text("Copy Password") }
            },
            dismissButton = {
                TextButton(onClick = { recoveredVaultPassword = null }) { Text("I Saved It") }
            }
        )
    }

    if (showTelegramRecoveryCandidates) {
        AlertDialog(
            onDismissRequest = { if (!busy) showTelegramRecoveryCandidates = false },
            title = { Text("Choose Telegram Vault Backup") },
            text = {
                Column(
                    modifier = Modifier.fillMaxWidth().heightIn(max = 320.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text("Select the private channel containing the encrypted Vault manifest. Channel titles alone are not used to identify a backup.", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
                    telegramRecoveryCandidates.forEach { (accountId, candidate) ->
                        val accountName = connectedTelegramAccounts.firstOrNull { it.id == accountId }?.displayName ?: "Telegram account"
                        OutlinedButton(
                            onClick = {
                                selectedTelegramRecoveryCandidate = accountId to candidate
                                showTelegramRecoveryCandidates = false
                                telegramRecoveryPassword = ""
                                showTelegramRecoveryPassword = true
                            },
                            modifier = Modifier.fillMaxWidth(),
                            enabled = !busy
                        ) {
                            Column(Modifier.fillMaxWidth()) {
                                Text(candidate.title, color = MaterialTheme.colorScheme.onSurface, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text("$accountName • encrypted manifest", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { showTelegramRecoveryCandidates = false }) { Text("Cancel") } }
        )
    }

    if (showTelegramRecoveryPassword) {
        AlertDialog(
            onDismissRequest = { if (!busy) { showTelegramRecoveryPassword = false; selectedTelegramRecoveryCandidate = null; telegramRecoveryPassword = "" } },
            title = { Text("Unlock Telegram Vault Backup") },
            text = {
                Column {
                    Text("Enter the previous Original Vault password. Habib Storage will decrypt and validate the manifest before restoring it. Existing non-empty local Vault data will not be overwritten.", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
                    error?.let { Text(it, color = MaterialTheme.colorScheme.error, fontSize = 12.sp, modifier = Modifier.padding(top = 6.dp)) }
                    Spacer(Modifier.height(10.dp))
                    OutlinedTextField(
                        value = telegramRecoveryPassword,
                        onValueChange = { telegramRecoveryPassword = it.take(128) },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        label = { Text("Previous Vault password") },
                        visualTransformation = PasswordVisualTransformation(),
                        enabled = !busy
                    )
                }
            },
            confirmButton = {
                TextButton(
                    enabled = !busy && telegramRecoveryPassword.length >= 6 && selectedTelegramRecoveryCandidate != null,
                    onClick = {
                        val candidate = selectedTelegramRecoveryCandidate ?: return@TextButton
                        val credential = telegramRecoveryPassword.toCharArray()
                        restoreTelegramVault(candidate, credential)
                    }
                ) { Text(if (busy) "Restoring…" else "Restore Vault") }
            },
            dismissButton = {
                TextButton(enabled = !busy, onClick = {
                    showTelegramRecoveryPassword = false
                    selectedTelegramRecoveryCandidate = null
                    telegramRecoveryPassword = ""
                }) { Text("Cancel") }
            }
        )
    }

    if (showRecoveryPasswordDialog) {
        AlertDialog(
            onDismissRequest = { if (!busy) { showRecoveryPasswordDialog = false; pendingRecoveryUri = null; pendingRecoveryIsLocalFolder = false; recoveryPassword = "" } },
            title = { Text("Restore Private Vault") },
            text = {
                Column {
                    Text(
                        "Enter the latest Vault password you used before reinstalling or clearing app storage. You can also use the 32-character Recovery Code saved for this backup. Recovery verifies the encrypted catalogue and every file before installing anything.",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        fontSize = 12.sp
                    )
                    error?.let { Text(it, color = MaterialTheme.colorScheme.error, fontSize = 12.sp, modifier = Modifier.padding(top = 6.dp)) }
                    Spacer(Modifier.height(10.dp))
                    OutlinedTextField(
                        value = recoveryPassword,
                        onValueChange = { recoveryPassword = it.take(128) },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        label = { Text("Previous password / Recovery Code") },
                        visualTransformation = PasswordVisualTransformation(),
                        enabled = !busy
                    )
                }
            },
            confirmButton = {
                TextButton(
                    enabled = !busy && recoveryPassword.length >= 6 && pendingRecoveryUri != null,
                    onClick = {
                        val uri = pendingRecoveryUri ?: return@TextButton
                        val credential = recoveryPassword.toCharArray()
                        recoveryPassword = ""
                        restoreLocalVault(uri, credential)
                    }
                ) { Text(if (busy) "Restoring…" else "Restore") }
            },
            dismissButton = {
                TextButton(enabled = !busy, onClick = {
                    showRecoveryPasswordDialog = false
                    pendingRecoveryUri = null
                    pendingRecoveryIsLocalFolder = false
                    recoveryPassword = ""
                }) { Text("Cancel") }
            }
        )
    }

    if (showFakeVaultSetup) {
        AlertDialog(
            onDismissRequest = { if (!busy) { showFakeVaultSetup = false; fakePassword = ""; fakePasswordConfirmation = "" } },
            title = { Text("Create Fake Vault") },
            text = {
                Column {
                    Text(
                        "Set a different password. Entering it later will open a separate empty Vault. Files added there stay local and are never uploaded.",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        fontSize = 12.sp
                    )
                    Spacer(Modifier.height(10.dp))
                    OutlinedTextField(
                        value = fakePassword,
                        onValueChange = { fakePassword = it },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        label = { Text("Fake Vault password") },
                        visualTransformation = if (showFakePassword) VisualTransformation.None else PasswordVisualTransformation(),
                        trailingIcon = {
                            IconButton(onClick = { showFakePassword = !showFakePassword }) {
                                Icon(if (showFakePassword) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                                    contentDescription = if (showFakePassword) "Hide password" else "Show password")
                            }
                        },
                        enabled = !busy
                    )
                    OutlinedTextField(
                        value = fakePasswordConfirmation,
                        onValueChange = { fakePasswordConfirmation = it },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        label = { Text("Confirm Fake Vault password") },
                        visualTransformation = PasswordVisualTransformation(),
                        enabled = !busy
                    )
                    Text("At least 6 characters. It must be different from your current Vault password.", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 11.sp)
                    error?.let { Text(it, color = MaterialTheme.colorScheme.error, fontSize = 12.sp, modifier = Modifier.padding(top = 6.dp)) }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = !busy && fakePassword.length >= 6 && fakePassword == fakePasswordConfirmation,
                    onClick = {
                        val original = sessionPassphrase?.copyOf() ?: return@TextButton
                        val fake = fakePassword.toCharArray()
                        val screenOffAtStart = currentVaultScreenOffSignal()
                        busy = true
                        activityTaskScope.launch {
                            val activeTask = AppLockActiveTaskTracker.begin()
                            try {
                                val result = withContext(Dispatchers.IO) {
                                    runCatching { factory.createFakeVault(original, fake) }
                                }
                                if (lockVaultIfScreenOffDuringOperation(screenOffAtStart)) return@launch
                                showFakeVaultSetup = false
                                fakePassword = ""
                                fakePasswordConfirmation = ""
                                result.onSuccess {
                                    message = "Fake Vault created. Lock this Vault, then enter its separate password to open it."
                                }.onFailure {
                                    error = it.message ?: "Unable to create the separate Vault."
                                }
                            } finally {
                                activeTask.close()
                                lockVaultIfScreenOffDuringOperation(screenOffAtStart)
                                original.fill('\u0000')
                                fake.fill('\u0000')
                                busy = false
                            }
                        }
                    }
                ) { Text("Create") }
            },
            dismissButton = {
                TextButton(enabled = !busy, onClick = {
                    showFakeVaultSetup = false
                    fakePassword = ""
                    fakePasswordConfirmation = ""
                }) { Text("Cancel") }
            }
        )
    }

    if (showLockConfirmation) {
        AlertDialog(
            onDismissRequest = { showLockConfirmation = false },
            title = { Text("Lock Private Vault?") },
            text = { Text("Lock the Vault and close the current session?") },
            confirmButton = { TextButton(enabled = !busy, onClick = lockVault) { Text("Lock Vault") } },
            dismissButton = { TextButton(onClick = { showLockConfirmation = false }) { Text("Cancel") } }
        )
    }

    if (showBackupDetailsDialog && catalog != null && sessionVaultKind == VaultKind.ORIGINAL) {
        val backupConfigured = LocalVaultBackupConfiguration(context).isConfigured()
        AlertDialog(
            onDismissRequest = { showBackupDetailsDialog = false },
            title = { Text("Phone-local automatic backup") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Status: " + vaultBackupStatusLabel(localBackupState))
                    if (!backupConfigured) {
                        Text("Backup চালু নেই — অ্যাপ মুছলে বা Clear Data দিলে সব ফাইল হারাবে।")
                    } else if (localBackupState != LocalVaultBackupStatus.STATE_UP_TO_DATE) {
                        Text(
                            if (localBackupState == LocalVaultBackupStatus.STATE_ERROR) {
                                "Backup needs attention. Do not clear app storage until the issue is fixed and backup is up to date."
                            } else {
                                "Do not clear app storage until backup shows Up to date. Pending changes are still only on this phone."
                            }
                        )
                    }
                    localBackupError?.let { reason ->
                        Text("Backup reason: $reason")
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = !busy,
                    onClick = {
                        showBackupDetailsDialog = false
                        launchVaultExternalPicker("private-vault-recovery-backup", "Could not open the backup-folder picker", { recoveryBackupPickerToken = it }) { recoveryBackupLauncher.launch(null) }
                    }
                ) { Text(if (backupConfigured) "Change Auto Backup Folder" else "Enable Backup") }
            },
            dismissButton = {
                TextButton(onClick = { showBackupDetailsDialog = false }) { Text("Close") }
            }
        )
    }

    // Inside an opened folder the big root header/backup chrome is hidden so
    // the file list gets almost the whole screen; root stays exactly as before.
    val vaultFolderOpen = catalog != null && currentFolder != null &&
        !showRecycleBin && selectedCloudGalleryAccountId == null
    val vaultLayout = vaultFolderLayout(vaultFolderOpen)

    Column(
        Modifier.fillMaxSize().background(
            Brush.verticalGradient(listOf(Color(0xFF09295F), Color(0xFF03163B)))
        ).padding(
            when {
                selectedCloudGalleryAccountId != null -> 8.dp
                vaultFolderOpen -> 8.dp
                catalog != null -> 16.dp
                else -> 18.dp
            }
        ).then(
            if (catalog != null && currentFolder == null && selectedCloudGalleryAccountId == null) Modifier.verticalScroll(rememberScrollState())
            else Modifier
        )
    ) {
        if (selectedCloudGalleryAccountId == null && catalog == null) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.Lock, contentDescription = null, tint = Color.White, modifier = Modifier.size(30.dp))
                Spacer(Modifier.width(10.dp))
                Column {
                    Text("Private Vault", color = Color.White, fontSize = 24.sp, fontWeight = FontWeight.Bold)
                    Text("Encrypted files stored privately on this phone", color = Color.White.copy(alpha = .75f), fontSize = 11.sp)
                }
            }
            Spacer(Modifier.height(18.dp))
        }

        val visibleVaultMessage = joinGalleryMessages(message, error)
        if (busy || visibleVaultMessage != null) {
            val cloudGalleryOpen = selectedCloudGalleryAccountId != null
            Card(
                modifier = Modifier.fillMaxWidth().padding(bottom = if (cloudGalleryOpen) 4.dp else if (vaultFolderOpen) 8.dp else 12.dp),
                colors = CardDefaults.cardColors(containerColor = Color(0xFF173B70)),
                shape = RoundedCornerShape(if (cloudGalleryOpen) 10.dp else 14.dp)
            ) {
                Column(
                    Modifier.fillMaxWidth().padding(if (cloudGalleryOpen) 6.dp else 10.dp),
                    verticalArrangement = Arrangement.spacedBy(if (cloudGalleryOpen) 2.dp else 4.dp)
                ) {
                    if (busy) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(18.dp),
                                color = Color(0xFFFFC928),
                                strokeWidth = 2.dp
                            )
                            Text(
                                "Working in Private Vault…",
                                modifier = Modifier.weight(1f),
                                color = Color.White,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                    visibleVaultMessage?.let {
                        CompactExpandableMessage(
                            text = it,
                            color = if (error != null) Color(0xFFFFB4AB) else Color(0xFFB7F7D0),
                            maxLines = vaultLayout.messageMaxLines,
                            fontSize = 12.sp,
                            onDismiss = ::dismissVisibleVaultNotices
                        )
                    }
                }
            }
        }

        if (selectedCloudGalleryAccountId != null && sessionVaultKind == VaultKind.ORIGINAL) {
            TelegramCloudGalleryScreen(
                modifier = Modifier.weight(1f),
                accountId = selectedCloudGalleryAccountId,
                onBack = { selectedCloudGalleryAccountId = null },
                onAddMedia = onAddMedia,
                screenOffSignal = ::currentVaultScreenOffSignal,
                onScreenOffDuringOperation = { lockVaultIfScreenOffDuringOperation(it) },
                onSaveToVault = { entry, plaintextFile, reportProgress, complete ->
                    saveCloudGalleryFileToVault(
                        selectedCloudGalleryAccountId.orEmpty(),
                        entry,
                        plaintextFile,
                        reportProgress,
                        complete
                    )
                }
            )
        } else if (catalog == null) {
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = Color.White),
                shape = RoundedCornerShape(18.dp)
            ) {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(max = 520.dp)
                        .verticalScroll(rememberScrollState())
                        .padding(20.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Icon(Icons.Default.Lock, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(44.dp))
                    Spacer(Modifier.height(10.dp))
                    Text(
                        if (factory.hasVault()) "Vault Locked" else "Welcome Back to Private Vault",
                        color = MaterialTheme.colorScheme.onSurface, fontWeight = FontWeight.Bold, fontSize = 18.sp
                    )
                    Text(
                        if (factory.hasVault()) {
                            "Unlock your existing Vault, or restore an older backup if you need to recover a previous Vault."
                        } else {
                            "If you reinstalled Habib Storage or cleared its storage, restore your previous Vault before creating a new one. Choose the phone-local backup folder and enter the latest Vault password you used before reinstalling. A Recovery Code is also supported."
                        },
                        color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center, fontSize = 12.sp
                    )
                    Spacer(Modifier.height(16.dp))
                    if (catalog == null) {
                        Button(
                            onClick = { launchVaultExternalPicker("private-vault-local-recovery-folder", "Could not open the Vault backup-folder picker", { localRecoveryFolderPickerToken = it }) { localRecoveryFolderLauncher.launch(null) } },
                            enabled = !busy,
                            modifier = Modifier.fillMaxWidth()
                        ) { Text("Restore Previous Vault") }
                        Spacer(Modifier.height(6.dp))
                        Text(
                            "Use your previous Vault password or the backup's Recovery Code.",
                            color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center, fontSize = 11.sp
                        )
                        Spacer(Modifier.height(8.dp))
                        OutlinedButton(
                            onClick = { launchVaultExternalPicker("private-vault-recovery-restore", "Could not open the recovery ZIP picker", { recoveryRestorePickerToken = it }) { recoveryRestoreLauncher.launch(arrayOf("*/*")) } },
                            enabled = !busy,
                            modifier = Modifier.fillMaxWidth()
                        ) { Text("Restore from older recovery ZIP") }
                        if (connectedCloudAccounts.any { it.provider == com.habib.storage.cloud.CloudProvider.TELEGRAM }) {
                            Text(
                                "Telegram checks each account once when it first connects. Any backup found stays here until you choose to restore it; reconnecting does not trigger another search.",
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                fontSize = 12.sp
                            )
                            pendingTelegramRecoveries.forEach { (accountId, candidate) ->
                                val account = connectedCloudAccounts.firstOrNull { it.id == accountId }
                                val isConnected = account?.enabled == true &&
                                    account.connectionState == com.habib.storage.cloud.CloudConnectionState.CONNECTED
                                OutlinedButton(
                                    onClick = {
                                        selectedTelegramRecoveryCandidate = accountId to candidate
                                        telegramRecoveryPassword = ""
                                        showTelegramRecoveryPassword = true
                                    },
                                    enabled = !busy && isConnected,
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Column(Modifier.fillMaxWidth()) {
                                        Text(if (isConnected) "Restore ${candidate.title}" else "Connect ${account?.displayName ?: "Telegram account"} to restore")
                                        Text(
                                            if (isConnected) "${account?.displayName ?: "Telegram account"} • encrypted backup found"
                                            else "Backup found earlier • no new search required",
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            fontSize = 11.sp
                                        )
                                    }
                                }
                            }
                            Spacer(Modifier.height(8.dp))
                        }
                        Spacer(Modifier.height(12.dp))
                        HorizontalDivider(color = Color(0xFFE5EAF1))
                        Spacer(Modifier.height(12.dp))
                        Text("Or start fresh", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
                        Spacer(Modifier.height(6.dp))
                    }
                    Button(
                        onClick = {
                            pendingUris.forEach { VaultInstalledAppArchiveFiles.deleteFromUri(context.cacheDir, it) }
                            pendingUris = emptyList()
                            showPasswordDialog = true
                        },
                        enabled = !busy,
                        modifier = if (!factory.hasVault()) Modifier.fillMaxWidth() else Modifier
                    ) {
                        Text(if (factory.hasVault()) "Unlock Vault" else "Create New Vault")
                    }
                }
            }

        } else {
            if (vaultLayout.showRootHeader) {
                Card(
                    colors = CardDefaults.cardColors(containerColor = Color(0xFF12264D)),
                    shape = RoundedCornerShape(18.dp)
                ) {
                    Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(
                                Modifier.size(40.dp).clip(RoundedCornerShape(12.dp)).background(Color(0xFF1D3A6E)),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(Icons.Default.Lock, null, tint = Color(0xFF22D3EE), modifier = Modifier.size(22.dp))
                            }
                            Spacer(Modifier.width(10.dp))
                            Column(Modifier.weight(1f)) {
                                Text("${catalog!!.files.size} private file(s)", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text("Encrypted and stored privately", color = Color.White.copy(alpha = .7f), fontSize = 11.sp)
                            }
                            Row(
                                Modifier.clip(RoundedCornerShape(50)).background(Color(0xFF14532D)).padding(horizontal = 8.dp, vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Box(Modifier.size(7.dp).clip(RoundedCornerShape(50)).background(Color(0xFF22C55E)))
                                Spacer(Modifier.width(5.dp))
                                Text("Vault unlocked", color = Color(0xFF86EFAC), fontSize = 11.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
                            }
                        }
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            VaultHeaderAction(
                                label = if (showRecycleBin) "Back to Vault" else "Recycle Bin (${catalog!!.recycleBin.size})",
                                icon = Icons.Default.Delete,
                                enabled = !busy,
                                modifier = Modifier.weight(1f)
                            ) { showRecycleBin = !showRecycleBin; currentFolder = null }
                            if (!showRecycleBin) {
                                VaultHeaderAction(
                                    label = "New Folder",
                                    icon = Icons.Default.Add,
                                    enabled = !busy,
                                    modifier = Modifier.weight(1f)
                                ) { showCreateFolderDialog = true }
                            }
                            if (!showRecycleBin && sessionVaultKind == VaultKind.ORIGINAL) {
                                VaultHeaderAction(
                                    label = "Restore",
                                    icon = Icons.Default.Refresh,
                                    enabled = !busy,
                                    modifier = Modifier.weight(1f)
                                ) { launchVaultExternalPicker("private-vault-local-recovery-folder", "Could not open the Vault backup-folder picker", { localRecoveryFolderPickerToken = it }) { localRecoveryFolderLauncher.launch(null) } }
                                VaultHeaderAction(
                                    label = "Recovery ZIP",
                                    icon = Icons.Default.Backup,
                                    enabled = !busy,
                                    modifier = Modifier.weight(1f)
                                ) { launchVaultExternalPicker("private-vault-recovery-restore", "Could not open the recovery ZIP picker", { recoveryRestorePickerToken = it }) { recoveryRestoreLauncher.launch(arrayOf("*/*")) } }
                            }
                        }
                        if (!showRecycleBin && sessionVaultKind == VaultKind.ORIGINAL &&
                            LocalVaultBackupConfiguration(context).isConfigured()
                        ) {
                            TextButton(
                                onClick = { launchVaultExternalPicker("private-vault-recovery-backup", "Could not open the backup-folder picker", { recoveryBackupPickerToken = it }) { recoveryBackupLauncher.launch(null) } },
                                enabled = !busy
                            ) {
                                Text("Change Auto Backup Folder", color = Color(0xFF7DD3FC), fontSize = 12.sp)
                            }
                        }
                        if (!showRecycleBin && sessionVaultKind == VaultKind.ORIGINAL &&
                            localBackupReconnectUri != null
                        ) {
                            TextButton(
                                onClick = { launchVaultExternalPicker("private-vault-recovery-backup", "Could not open the backup-folder picker", { recoveryBackupPickerToken = it }) { recoveryBackupLauncher.launch(null) } },
                                enabled = !busy
                            ) {
                                Text("Retry Backup Connection", color = Color(0xFFFFD18A), fontSize = 12.sp)
                            }
                        }
                    }
                }
            }
            if (vaultLayout.showBackupStatusText) {
                if (sessionVaultKind == VaultKind.ORIGINAL) {
                    Text(
                        "Phone-local automatic backup: " + when (localBackupState) {
                            LocalVaultBackupStatus.STATE_PENDING -> "Pending"
                            LocalVaultBackupStatus.STATE_RUNNING -> "Backing up"
                            LocalVaultBackupStatus.STATE_UP_TO_DATE -> "Up to date"
                            LocalVaultBackupStatus.STATE_ERROR -> "Backup error"
                            else -> "Not configured"
                        },
                        color = Color.White.copy(alpha = .82f),
                        fontSize = 11.sp
                    )
                    if (!LocalVaultBackupConfiguration(context).isConfigured()) {
                        Text(
                            "Backup চালু নেই — অ্যাপ মুছলে বা Clear Data দিলে সব ফাইল হারাবে।",
                            color = Color(0xFFFFD18A),
                            fontSize = 11.sp
                        )
                        TextButton(
                            onClick = { launchVaultExternalPicker("private-vault-recovery-backup", "Could not open the backup-folder picker", { recoveryBackupPickerToken = it }) { recoveryBackupLauncher.launch(null) } },
                            enabled = !busy
                        ) { Text("Enable Backup", color = Color.White) }
                    } else if (localBackupState != LocalVaultBackupStatus.STATE_UP_TO_DATE) {
                        Text(
                            if (localBackupState == LocalVaultBackupStatus.STATE_ERROR) {
                                "Backup needs attention. Do not clear app storage until the issue is fixed and backup is up to date."
                            } else {
                                "Do not clear app storage until backup shows Up to date. Pending changes are still only on this phone."
                            },
                            color = Color(0xFFFFD18A),
                            fontSize = 10.sp
                        )
                    }
                    localBackupError?.let { reason ->
                        Text(
                            "Backup reason: $reason",
                            color = Color(0xFFFFD18A),
                            fontSize = 10.sp
                        )
                    }
                }
                Spacer(Modifier.height(8.dp))
            }
            if (showRecycleBin) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Local Vault Recycle Bin", color = Color.White, fontWeight = FontWeight.SemiBold)
                        Text("Deleted items remain encrypted on this phone until permanently removed.", color = Color.White.copy(alpha = .72f), fontSize = 11.sp)
                    }
                    TextButton(
                        onClick = { showEmptyRecycleBinConfirmation = true },
                        enabled = !busy && catalog!!.recycleBin.isNotEmpty()
                    ) { Text("Empty Bin", color = Color.White) }
                }
                if (catalog!!.recycleBin.isEmpty()) {
                    Text("Recycle Bin is empty.", color = Color.White.copy(alpha = .8f), modifier = Modifier.fillMaxWidth().padding(20.dp), textAlign = TextAlign.Center)
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        catalog!!.recycleBin.sortedByDescending { it.deletedAtEpochMillis }.forEach { entry ->
                            Card(colors = CardDefaults.cardColors(containerColor = Color.White), shape = RoundedCornerShape(12.dp)) {
                                Column(Modifier.fillMaxWidth().padding(12.dp)) {
                                    Text(entry.file.encryptedName, color = MaterialTheme.colorScheme.onSurface, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text("Original folder: ${entry.originalFolder ?: "Vault root"}", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text(
                                        "Deleted: ${java.text.DateFormat.getDateTimeInstance().format(java.util.Date(entry.deletedAtEpochMillis))} • ${formatVaultSize(entry.file.originalSizeBytes)}",
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        fontSize = 10.sp
                                    )
                                    if (entry.file.destinations.isNotEmpty()) {
                                        Text("Remote copies remain unchanged.", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 10.sp)
                                    }
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                                        TextButton(
                                            enabled = !busy,
                                            onClick = {
                                                try {
                                                    persistCatalog(
                                                        "File restored to its original folder.",
                                                        mutation = { latest ->
                                                            VaultCatalogMutations.restoreFromRecycleBin(latest, entry.file.fileId)
                                                        }
                                                    )
                                                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                                                    throw cancelled
                                                } catch (failure: Exception) {
                                                    error = failure.message ?: "Could not restore this file."
                                                }
                                            }
                                        ) { Text("Restore") }
                                        TextButton(
                                            enabled = !busy,
                                            onClick = { fileToPurge = entry.file }
                                        ) { Text("Delete permanently", color = MaterialTheme.colorScheme.error) }
                                    }
                                }
                            }
                        }
                    }
                }
            } else if (currentFolder == null) {
                if (sessionVaultKind == VaultKind.ORIGINAL) {
                    Text("Connected drives", color = Color.White, fontWeight = FontWeight.SemiBold)
                    if (destinationSections.isEmpty()) {
                        Text(
                            "No connected cloud drives yet. Connect a destination account to see its verified Vault copies here.",
                            color = Color.White.copy(alpha = .72f),
                            fontSize = 11.sp
                        )
                    } else {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            destinationSections.forEach { section ->
                                VaultDestinationSectionCard(section) { accountId ->
                                    selectedCloudGalleryAccountId = accountId
                                }
                            }
                        }
                    }
                    Spacer(Modifier.height(10.dp))
                }
                Text("Vault folders", color = Color.White, fontWeight = FontWeight.SemiBold)
                // Keep the five standard folders visible in their intended order,
                // even when older catalogues contain only custom folder entries.
                // "Pictures" remains the encrypted legacy path; show the user-facing
                // name "Photos" without moving or rewriting any existing file records.
                val visibleRootFolders = (VaultCatalog.DEFAULT_FOLDERS + catalog!!.folders)
                    .distinct()
                    .filter { !it.contains('/') && it in catalog!!.folders }
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    visibleRootFolders.forEach { folder ->
                        var showFolderActionsMenu by remember(folder) { mutableStateOf(false) }
                        val count = catalog!!.files.count { file ->
                            file.encryptedFolder == folder ||
                                (folder == "Pictures" && file.encryptedFolder == "Photos") ||
                                file.encryptedFolder?.startsWith("$folder/") == true
                        }
                        Card(colors = CardDefaults.cardColors(containerColor = Color.White), shape = RoundedCornerShape(14.dp)) {
                            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Default.FolderOpen, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(28.dp))
                                Spacer(Modifier.width(10.dp))
                                Column(Modifier.weight(1f).clickable { currentFolder = folder }) {
                                    Text(if (folder == "Pictures") "Photos" else folder, color = MaterialTheme.colorScheme.onSurface, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text("$count item(s)", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 11.sp)
                                }
                                TextButton(onClick = { launchVaultGallery(folder) }, enabled = !busy) {
                                    Icon(Icons.Default.Add, null); Text("Add")
                                }
                                if (folder !in VaultCatalog.DEFAULT_FOLDERS) {
                                    IconButton(onClick = { showFolderActionsMenu = true }, enabled = !busy) {
                                        Icon(Icons.Default.MoreVert, contentDescription = "Folder actions", tint = MaterialTheme.colorScheme.primary)
                                    }
                                    DropdownMenu(
                                        expanded = showFolderActionsMenu,
                                        onDismissRequest = { showFolderActionsMenu = false }
                                    ) {
                                        DropdownMenuItem(
                                            text = { Text("Rename") },
                                            onClick = {
                                                showFolderActionsMenu = false
                                                folderToRename = folder
                                                renamedFolderName = folder.substringAfterLast('/')
                                                folderRenameDialogError = null
                                            }
                                        )
                                        DropdownMenuItem(
                                            text = { Text("Delete", color = MaterialTheme.colorScheme.error) },
                                            onClick = { showFolderActionsMenu = false; folderToDelete = folder }
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
                if (sessionVaultKind == VaultKind.ORIGINAL) {
                    FakeVaultSettingsSection(
                        factory = factory,
                        originalPassphrase = sessionPassphrase,
                        enabled = !busy,
                        onBusyChange = { busy = it },
                        onPasswordChanged = {
                            previewPrefetchJob?.cancel()
                            previewPrefetchJob = null
                            previewBitmapCache.clearKind(VaultKind.FAKE)
                            videoPosterCache.clearKind(VaultKind.FAKE)
                        },
                        onMessage = { message = it },
                        onError = { error = it },
                        screenOffSignal = ::currentVaultScreenOffSignal,
                        onScreenOffDuringOperation = { lockVaultIfScreenOffDuringOperation(it) }
                    )
                    OriginalVaultPasswordSection(
                        factory = factory,
                        currentPassphrase = sessionPassphrase,
                        enabled = !busy,
                        onBusyChange = { busy = it },
                        onPasswordChanged = { updated ->
                            previewPrefetchJob?.cancel()
                            previewPrefetchJob = null
                            previewBitmapCache.clearKind(VaultKind.ORIGINAL)
                            videoPosterCache.clearKind(VaultKind.ORIGINAL)
                            sessionPassphrase?.fill('\u0000')
                            sessionPassphrase = updated.copyOf()
                            runCatching {
                                val cloudCredential = VaultCloudBackupCredentialStore(context)
                                if (BackupSettingsRepository(context).getSettings().automaticBackupEnabled) {
                                    cloudCredential.saveOriginalVaultPassword(updated.copyOf())
                                    VaultCloudBackupScheduler.enqueue(context)
                                } else {
                                    cloudCredential.clear()
                                }
                            }.onFailure {
                                error = "Vault password changed, but automatic cloud-backup credentials could not be refreshed: ${it.message ?: "Unknown error"}"
                            }
                            updated.fill('\u0000')
                        },
                        onMessage = { message = it },
                        onError = { error = it },
                        screenOffSignal = ::currentVaultScreenOffSignal,
                        onScreenOffDuringOperation = { lockVaultIfScreenOffDuringOperation(it) }
                    )
                }
                Text("Open a folder to browse, organize, or add files.", color = Color.White.copy(alpha = .75f), fontSize = 11.sp)
            } else {
                val activeFolder = currentFolder!!
                val parentFolder = activeFolder.substringBeforeLast('/', "").takeIf { it.isNotBlank() }
                val prefix = "$activeFolder/"
                val childFolders = catalog!!.folders.filter { it.startsWith(prefix) && !it.removePrefix(prefix).contains('/') }.sorted()
                val visibleVaultFiles = catalog!!.files.filter { file ->
                    file.encryptedFolder == activeFolder || (activeFolder == "Pictures" && file.encryptedFolder == "Photos")
                }
                // Slim one-line folder bar; the active custom folder can be renamed here.
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = { currentFolder = parentFolder }) { Text("‹ Back", color = Color.White) }
                    Text(
                        vaultFolderBarTitle(activeFolder, childFolders.size + visibleVaultFiles.size),
                        color = Color.White,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (vaultBackupWarningVisible(
                            sessionVaultKind,
                            LocalVaultBackupConfiguration(context).isConfigured(),
                            localBackupState
                        )
                    ) {
                        IconButton(onClick = { showBackupDetailsDialog = true }) {
                            Icon(
                                Icons.Default.Warning,
                                contentDescription = "Backup needs attention",
                                tint = Color(0xFFFFD18A)
                            )
                        }
                    }
                    TextButton(onClick = { launchVaultGallery(activeFolder) }, enabled = !busy) {
                        Icon(Icons.Default.Add, null, tint = Color.White); Text("Add", color = Color.White)
                    }
                    Box {
                        IconButton(onClick = { showFolderBarMenu = true }) {
                            Icon(Icons.Default.MoreVert, contentDescription = "Folder options", tint = Color.White)
                        }
                        DropdownMenu(
                            expanded = showFolderBarMenu,
                            onDismissRequest = { showFolderBarMenu = false }
                        ) {
                            if (activeFolder !in VaultCatalog.DEFAULT_FOLDERS) {
                                DropdownMenuItem(
                                    text = { Text("Rename folder") },
                                    enabled = !busy,
                                    onClick = {
                                        showFolderBarMenu = false
                                        folderToRename = activeFolder
                                        renamedFolderName = activeFolder.substringAfterLast('/')
                                        folderRenameDialogError = null
                                    }
                                )
                            }
                            DropdownMenuItem(
                                text = { Text("New Folder") },
                                enabled = !busy,
                                onClick = {
                                    showFolderBarMenu = false
                                    showCreateFolderDialog = true
                                }
                            )
                            DropdownMenuItem(
                                text = { Text("Recycle Bin (${catalog!!.recycleBin.size})") },
                                enabled = !busy,
                                onClick = {
                                    showFolderBarMenu = false
                                    showRecycleBin = true
                                    currentFolder = null
                                }
                            )
                            DropdownMenuItem(
                                text = { Text("Lock Vault") },
                                enabled = !busy,
                                onClick = {
                                    showFolderBarMenu = false
                                    showLockConfirmation = true
                                }
                            )
                        }
                    }
                }
                LazyColumn(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    items(childFolders, key = { it }) { child ->
                        var showChildFolderActionsMenu by remember(child) { mutableStateOf(false) }
                        Card(colors = CardDefaults.cardColors(containerColor = Color.White), shape = RoundedCornerShape(12.dp)) {
                            Row(Modifier.fillMaxWidth().padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Default.FolderOpen, null, tint = MaterialTheme.colorScheme.primary)
                                Spacer(Modifier.width(10.dp))
                                Text(child.substringAfterLast('/'), color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.weight(1f).clickable { currentFolder = child }, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                IconButton(onClick = { showChildFolderActionsMenu = true }, enabled = !busy) {
                                    Icon(Icons.Default.MoreVert, contentDescription = "Folder actions", tint = MaterialTheme.colorScheme.primary)
                                }
                                DropdownMenu(
                                    expanded = showChildFolderActionsMenu,
                                    onDismissRequest = { showChildFolderActionsMenu = false }
                                ) {
                                    DropdownMenuItem(
                                        text = { Text("Rename") },
                                        onClick = {
                                            showChildFolderActionsMenu = false
                                            folderToRename = child
                                            renamedFolderName = child.substringAfterLast('/')
                                            folderRenameDialogError = null
                                        }
                                    )
                                    DropdownMenuItem(
                                        text = { Text("Delete", color = MaterialTheme.colorScheme.error) },
                                        onClick = { showChildFolderActionsMenu = false; folderToDelete = child }
                                    )
                                }
                            }
                        }
                    }
                    items(visibleVaultFiles, key = { it.fileId }) { file ->
                        VaultFileRow(
                            file = file, factory = factory, sessionPassphrase = sessionPassphrase,
                            vaultKind = sessionVaultKind ?: VaultKind.ORIGINAL,
                            cachedThumbnail = thumbnailCache[file.fileId],
                            actionsEnabled = !busy,
                            canDownload = !file.localEncryptedObjectId.isNullOrBlank() ||
                                (sessionVaultKind == VaultKind.ORIGINAL && file.destinations.any { copy ->
                                    copy.status == com.habib.storage.vault.VaultRemoteCopyStatus.VERIFIED &&
                                        !copy.remoteObjectId.isNullOrBlank() &&
                                        connectedCloudAccounts.any { account ->
                                            account.id == copy.accountId &&
                                                account.vaultBackupGeneration == copy.accountGeneration &&
                                                account.provider == com.habib.storage.cloud.CloudProvider.TELEGRAM &&
                                                account.enabled
                                        }
                                }),
                            onThumbnailReady = { thumbnail ->
                                if (thumbnailCache.containsKey(file.fileId)) factory.releasePreviewFile(thumbnail)
                                else thumbnailCache[file.fileId] = thumbnail
                            },
                            screenOffSignal = ::currentVaultScreenOffSignal,
                            onScreenOffDuringOperation = { lockVaultIfScreenOffDuringOperation(it) },
                            onPreview = {
                                val activeKind = sessionVaultKind ?: VaultKind.ORIGINAL
                                previewContentFile = vaultPreviewCacheExtension(file)?.let { extension ->
                                    factory.findCachedPreview(activeKind, file.fileId, extension)
                                }
                                previewFile = file
                                previewError = null
                                if (previewContentFile != null) {
                                    sessionPassphrase?.let { prefetchAdjacentVaultPreviews(file, activeKind, it) }
                                }
                            },
                            onMove = { selectedFileForAction = file; folderAction = "Move"; showDestinationDialog = true },
                            onCopy = { selectedFileForAction = file; folderAction = "Copy"; showDestinationDialog = true },
                            onMoveToGallery = { fileToMoveToGallery = file },
                            onBackup = {
                                if (sessionVaultKind != VaultKind.ORIGINAL) {
                                    error = "Only the Original Vault can be backed up to Telegram."
                                } else if (file.localEncryptedObjectId.isNullOrBlank()) {
                                    error = "Download the encrypted file into this Vault before creating another remote copy."
                                } else {
                                    fileToBackup = file
                                    selectedTelegramBackupAccountIds = emptySet()
                                }
                            },
                            onDownload = {
                                if (!busy) {
                                    savedDownloadLocation = downloadLocationRepository.getLocation()
                                    fileToDownload = file
                                }
                            },
                            onDelete = { fileToDelete = file },
                            onRename = {
                                fileToRename = file
                                renamedFileName = file.encryptedName
                                fileRenameDialogError = null
                            }
                        )
                    }
                    if (childFolders.isEmpty() && visibleVaultFiles.isEmpty()) {
                        item {
                            Text(
                                "This folder is empty. Tap Add to select one or more files.",
                                color = Color.White,
                                textAlign = TextAlign.Center,
                                modifier = Modifier.fillMaxWidth().padding(20.dp)
                            )
                        }
                    }
                }
            }
            if (vaultLayout.showBottomLockButton) {
                TextButton(onClick = { showLockConfirmation = true }, enabled = !busy) { Text("Lock Vault", color = Color.White) }
            }
        }

        if (showCreateFolderDialog && catalog != null) {
            AlertDialog(
                onDismissRequest = {
                    if (!busy) {
                        showCreateFolderDialog = false
                        newFolderName = ""
                        createFolderDialogError = null
                    }
                },
                title = { Text("Create folder") },
                text = { Column {
                    Text("Create inside ${currentFolder ?: "Vault root"}.")
                    OutlinedTextField(
                        value = newFolderName,
                        onValueChange = { newFolderName = it; createFolderDialogError = null },
                        label = { Text("Folder name") },
                        singleLine = true,
                        enabled = !busy
                    )
                    createFolderDialogError?.let {
                        Text(it, color = MaterialTheme.colorScheme.error, fontSize = 12.sp, modifier = Modifier.padding(top = 6.dp))
                    }
                } },
                confirmButton = {
                    TextButton(enabled = newFolderName.trim().isNotEmpty() && !busy, onClick = {
                        val request = VaultFolderCreateSnapshot(currentFolder, newFolderName.trim())
                        createFolderDialogError = null
                        persistCatalog(
                            "Folder created.",
                            mutation = request::apply,
                            afterSave = {
                                showCreateFolderDialog = false
                                newFolderName = ""
                                createFolderDialogError = null
                            },
                            onFailure = { failure ->
                                createFolderDialogError = failure.message ?: "Could not create folder."
                            }
                        )
                    }) { Text(if (busy) "Creating…" else "Create") }
                },
                dismissButton = {
                    TextButton(enabled = !busy, onClick = {
                        showCreateFolderDialog = false
                        newFolderName = ""
                        createFolderDialogError = null
                    }) { Text("Cancel") }
                }
            )
        }

        if (showDestinationDialog && selectedFileForAction != null && catalog != null) {
            AlertDialog(
                onDismissRequest = { showDestinationDialog = false; selectedFileForAction = null },
                title = { Text("$folderAction file") },
                text = { Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    LazyColumn(Modifier.heightIn(max = 320.dp)) {
                    items(catalog!!.folders.sorted(), key = { it }) { destination ->
                        TextButton(onClick = {
                            try {
                                val selected = selectedFileForAction!!
                                val action = folderAction
                                persistCatalog(
                                    if (action == "Move") "File moved." else "File copied inside Vault.",
                                    mutation = { latest ->
                                        if (action == "Move") {
                                            VaultCatalogMutations.moveFile(latest, selected.fileId, destination)
                                        } else {
                                            VaultCatalogMutations.copyFile(latest, selected.fileId, destination)
                                        }
                                    }
                                )
                                showDestinationDialog = false; selectedFileForAction = null
                            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                                throw cancelled
                            } catch (failure: Exception) { error = failure.message ?: "File operation failed." }
                        }, modifier = Modifier.fillMaxWidth()) { Text(destination) }
                    }
                    }
                    error?.let { Text(it, color = MaterialTheme.colorScheme.error, fontSize = 12.sp, modifier = Modifier.padding(top = 6.dp)) }
                } },
                confirmButton = { TextButton(onClick = { showDestinationDialog = false; selectedFileForAction = null }) { Text("Cancel") } }
            )
        }

        fileToMoveToGallery?.let { selected ->
            AlertDialog(
                onDismissRequest = { if (!busy) fileToMoveToGallery = null },
                title = { Text("Move to Phone Gallery?") },
                text = { Column {
                    Text("An authenticated copy will be exported and its size verified in Phone Gallery first. Only after the encrypted Vault catalogue is safely updated will the local Vault entry be removed. If export or saving fails, the Vault original stays. Cloud copies remain unchanged.")
                    error?.let { Text(it, color = MaterialTheme.colorScheme.error, fontSize = 12.sp, modifier = Modifier.padding(top = 6.dp)) }
                } },
                confirmButton = { TextButton(enabled = !busy, onClick = { requestGalleryMove(selected) }) { Text("Move to Gallery") } },
                dismissButton = { TextButton(enabled = !busy, onClick = { fileToMoveToGallery = null }) { Text("Cancel") } }
            )
        }

        fileToDelete?.let { selected ->
            AlertDialog(
                onDismissRequest = { cancelVaultDeleteConfirmation { fileToDelete = null } },
                title = { Text("Move to Recycle Bin?") },
                text = { Column {
                    Text(if (selected.destinations.isNotEmpty())
                        "This item also has cloud copies. Only its Local Vault entry will move to Recycle Bin; cloud copies remain unchanged."
                        else "Move ${selected.encryptedName} to the Local Vault Recycle Bin? You can restore it later.")
                    error?.let { Text(it, color = MaterialTheme.colorScheme.error, fontSize = 12.sp, modifier = Modifier.padding(top = 6.dp)) }
                } },
                confirmButton = { TextButton(enabled = !busy, onClick = {
                    if (deleteConfirmationExpired()) return@TextButton
                    try {
                        persistCatalog(
                            "File moved to Recycle Bin.",
                            mutation = { latest ->
                                VaultCatalogMutations.moveToRecycleBin(
                                    latest, selected.fileId, System.currentTimeMillis()
                                )
                            }
                        ) {
                            thumbnailCache.remove(selected.fileId)?.let(factory::releasePreviewFile)
                        }
                        fileToDelete = null
                    } catch (cancelled: kotlinx.coroutines.CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) { error = failure.message ?: "Could not move file to Recycle Bin." }
                }) { Text("Move to Recycle Bin") } },
                dismissButton = { TextButton(onClick = { cancelVaultDeleteConfirmation { fileToDelete = null } }) { Text("Cancel") } }
            )
        }

        fileToPurge?.let { selected ->
            AlertDialog(
                onDismissRequest = { if (!busy) cancelVaultDeleteConfirmation { fileToPurge = null } },
                title = { Text("Permanently delete this Vault item?") },
                text = {
                    Column {
                        Text("This removes the item from the Local Vault Recycle Bin. Its local encrypted object is deleted only if no other active or recycled Vault entry references it. Cloud copies remain unchanged.")
                        error?.let { Text(it, color = MaterialTheme.colorScheme.error, fontSize = 12.sp, modifier = Modifier.padding(top = 6.dp)) }
                    }
                },
                confirmButton = {
                    TextButton(
                        enabled = !busy,
                        onClick = {
                            if (deleteConfirmationExpired()) return@TextButton
                            val current = catalog
                            if (current == null) {
                                error = "Unlock the Vault before deleting items."
                                fileToPurge = null
                            } else {
                                purgeRecycleBinEntries(setOf(selected.fileId), "Item permanently removed from Recycle Bin.")
                                fileToPurge = null
                            }
                        }
                    ) { Text("Delete permanently", color = MaterialTheme.colorScheme.error) }
                },
                dismissButton = {
                    TextButton(onClick = { cancelVaultDeleteConfirmation { fileToPurge = null } }, enabled = !busy) { Text("Cancel") }
                }
            )
        }

        if (showEmptyRecycleBinConfirmation && catalog != null) {
            AlertDialog(
                onDismissRequest = { if (!busy) cancelVaultDeleteConfirmation { showEmptyRecycleBinConfirmation = false } },
                title = { Text("Empty Local Vault Recycle Bin?") },
                text = {
                    Column {
                        Text("All ${catalog!!.recycleBin.size} recycled item(s) will be removed from this phone Local Vault. Encrypted objects shared with active Vault files will be kept. Cloud copies are not deleted.")
                        error?.let { Text(it, color = MaterialTheme.colorScheme.error, fontSize = 12.sp, modifier = Modifier.padding(top = 6.dp)) }
                    }
                },
                confirmButton = {
                    TextButton(
                        enabled = !busy && catalog!!.recycleBin.isNotEmpty(),
                        onClick = {
                            if (deleteConfirmationExpired()) return@TextButton
                            val ids = catalog!!.recycleBin.map { it.file.fileId }.toSet()
                            if (ids.isNotEmpty()) {
                                purgeRecycleBinEntries(ids, "Local Vault Recycle Bin emptied.")
                            }
                            showEmptyRecycleBinConfirmation = false
                        }
                    ) { Text("Empty Bin", color = MaterialTheme.colorScheme.error) }
                },
                dismissButton = {
                    TextButton(onClick = { cancelVaultDeleteConfirmation { showEmptyRecycleBinConfirmation = false } }, enabled = !busy) { Text("Cancel") }
                }
            )
        }

        fileToRename?.let { selected ->
            AlertDialog(
                onDismissRequest = {
                    if (!busy) {
                        fileToRename = null
                        renamedFileName = ""
                        fileRenameDialogError = null
                    }
                },
                title = { Text("Rename file") },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        OutlinedTextField(
                            value = renamedFileName,
                            onValueChange = { renamedFileName = it; fileRenameDialogError = null },
                            label = { Text("File name") },
                            singleLine = true,
                            enabled = !busy
                        )
                        fileRenameDialogError?.let {
                            Text(it, color = MaterialTheme.colorScheme.error, fontSize = 12.sp)
                        }
                    }
                },
                confirmButton = {
                    TextButton(enabled = !busy && renamedFileName.trim().isNotEmpty(), onClick = {
                        val request = VaultFileRenameSnapshot(selected.fileId, renamedFileName.trim())
                        fileRenameDialogError = null
                        persistCatalog(
                            "File renamed.",
                            mutation = request::apply,
                            afterSave = {
                                fileToRename = null
                                renamedFileName = ""
                                fileRenameDialogError = null
                            },
                            onFailure = { failure ->
                                fileRenameDialogError = failure.message ?: "Could not rename file."
                            }
                        )
                    }) { Text(if (busy) "Saving…" else "Save") }
                },
                dismissButton = {
                    TextButton(enabled = !busy, onClick = {
                        fileToRename = null
                        renamedFileName = ""
                        fileRenameDialogError = null
                    }) { Text("Cancel") }
                }
            )
        }

        folderToRename?.let { selected ->
            AlertDialog(
                onDismissRequest = {
                    if (!busy) {
                        folderToRename = null
                        renamedFolderName = ""
                        folderRenameDialogError = null
                    }
                },
                title = { Text("Rename folder") },
                text = {
                    Column {
                        Text("Rename ${selected.substringAfterLast('/')} and keep all files and subfolders inside it.")
                        OutlinedTextField(
                            value = renamedFolderName,
                            onValueChange = { renamedFolderName = it; folderRenameDialogError = null },
                            label = { Text("Folder name") },
                            singleLine = true,
                            enabled = !busy
                        )
                        folderRenameDialogError?.let {
                            Text(it, color = MaterialTheme.colorScheme.error, fontSize = 12.sp, modifier = Modifier.padding(top = 6.dp))
                        }
                    }
                },
                confirmButton = {
                    TextButton(
                        enabled = !busy && renamedFolderName.trim().isNotEmpty(),
                        onClick = {
                            val request = VaultFolderRenameSnapshot(selected, renamedFolderName.trim())
                            folderRenameDialogError = null
                            persistCatalog(
                                "Folder renamed.",
                                mutation = request::apply,
                                afterSave = {
                                    val openPath = currentFolder
                                    if (openPath == request.path || openPath?.startsWith("${request.path}/") == true) {
                                        val parent = request.path.substringBeforeLast('/', "").takeIf { it.isNotBlank() }
                                        currentFolder = listOfNotNull(parent, request.name).joinToString("/") +
                                            openPath!!.removePrefix(request.path)
                                    }
                                    folderToRename = null
                                    renamedFolderName = ""
                                    folderRenameDialogError = null
                                },
                                onFailure = { failure ->
                                    folderRenameDialogError = failure.message ?: "Could not rename folder."
                                }
                            )
                        }
                    ) { Text(if (busy) "Saving…" else "Save") }
                },
                dismissButton = {
                    TextButton(enabled = !busy, onClick = {
                        folderToRename = null
                        renamedFolderName = ""
                        folderRenameDialogError = null
                    }) { Text("Cancel") }
                }
            )
        }

        folderToDelete?.let { selected ->
            AlertDialog(
                onDismissRequest = { cancelVaultDeleteConfirmation { folderToDelete = null } },
                title = { Text("Delete folder tree?") },
                text = { Column {
                    Text("This removes the selected folder and its empty subfolders only. If any file or Recycle Bin item exists anywhere inside, deletion is blocked and your data stays safe.")
                    error?.let { Text(it, color = MaterialTheme.colorScheme.error, fontSize = 12.sp, modifier = Modifier.padding(top = 6.dp)) }
                } },
                confirmButton = { TextButton(enabled = !busy, onClick = {
                    if (deleteConfirmationExpired()) return@TextButton
                    try {
                        persistCatalog(
                            "Empty folder tree deleted.",
                            mutation = { latest -> VaultCatalogMutations.deleteFolder(latest, selected, true) }
                        )
                    } catch (cancelled: kotlinx.coroutines.CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        error = failure.message ?: "Could not delete folder."
                    }
                    folderToDelete = null
                }) { Text("Delete") } },
                dismissButton = { TextButton(enabled = !busy, onClick = { cancelVaultDeleteConfirmation { folderToDelete = null } }) { Text("Cancel") } }
            )
        }

    }

    if (showVaultGalleryPicker) {
        Dialog(
            onDismissRequest = {
                val saved = vaultImportPendingStore.read(vaultImportOperationToken)
                val startedAt = saved?.startedAtElapsedRealtime ?: vaultPickerStartedAt
                val screenOffGeneration = saved?.screenOffGeneration ?: vaultPickerScreenOffAtStart
                val screenWasTurnedOff = VaultSessionSecurityPolicy.shouldLockAfterOperation(
                    screenOffGeneration,
                    currentVaultScreenOffSignal()
                )
                val expired = VaultSessionSecurityPolicy.hasPickerTimedOut(
                    startedAt,
                    android.os.SystemClock.elapsedRealtime()
                )
                val processDeath = saved != null &&
                    VaultGalleryImportProcessKnowledge.knownOperationToken !=
                    saved.operationToken
                if (screenWasTurnedOff) {
                    lastVaultPickerScreenOffMessageGeneration = currentVaultScreenOffSignal()
                }
                finishVaultGalleryPicker(
                    saved,
                    vaultGalleryCancelMessage(
                        when {
                            processDeath && (screenWasTurnedOff || expired) ->
                                VaultPickerExpiryCause.PROCESS_DEATH
                            screenWasTurnedOff -> VaultPickerExpiryCause.SCREEN_OFF
                            expired -> VaultPickerExpiryCause.TIMEOUT
                            else -> null
                        }
                    ),
                    expired = screenWasTurnedOff || expired
                )
            },
            properties = DialogProperties(usePlatformDefaultWidth = false)
        ) {
            Box(Modifier.fillMaxSize().background(Color.White)) {
                DeviceGalleryScreen(
                    initialTab = VaultFolderImportPolicy.initialTab(importTargetFolder),
                    vaultImportTargetFolder = importTargetFolder,
                    vaultImportStartedAtElapsedRealtime = vaultImportStartedAt,
                    vaultImportScreenOffGenerationAtStart = vaultPickerScreenOffAtStart,
                    onBrowseStorage = { launchVaultPicker(importTargetFolder) },
                    onVaultImportSelected = { uris, targetFolder ->
                        val saved = vaultImportPendingStore.read(vaultImportOperationToken)
                        val importStartedAt = saved?.startedAtElapsedRealtime ?: 0L
                        val savedTargetFolder = saved?.targetFolder
                        val screenOffGeneration = saved?.screenOffGeneration ?: currentVaultScreenOffSignal()
                        val screenWasTurnedOff = VaultSessionSecurityPolicy.shouldLockAfterOperation(
                            screenOffGeneration,
                            currentVaultScreenOffSignal()
                        )
                        val expired = saved == null || VaultSessionSecurityPolicy.shouldRejectPickerResult(
                            importStartedAt,
                            android.os.SystemClock.elapsedRealtime(),
                            screenOffGeneration,
                            currentVaultScreenOffSignal()
                        )
                        if (saved == null) {
                            uris.forEach { VaultInstalledAppArchiveFiles.deleteFromUri(context.cacheDir, it) }
                            val hasCorrupt = vaultImportPendingStore.hasCorruptRecord()
                            vaultImportOperationToken = null
                            vaultPickerStartedAt = 0L
                            showVaultGalleryPicker = false
                            pendingUris = emptyList()
                            vaultImportStartedAt = 0L
                            val corruptNote = corruptVaultNote("Vault import", hasCorrupt) {
                                vaultImportPendingStore.clearCorruptRecord()
                            }
                            message = when {
                                corruptNote != null -> corruptNote
                                vaultImportPendingStore.readAny() != null ->
                                    "A different previous Vault import is still saved and was not overwritten; reopen Private Vault so it can be verified and reported."
                                else ->
                                    "The Gallery selection had no matching saved Vault import operation. No files were imported."
                            }
                        } else if (expired) {
                            uris.forEach { VaultInstalledAppArchiveFiles.deleteFromUri(context.cacheDir, it) }
                            if (screenWasTurnedOff) {
                                lastVaultPickerScreenOffMessageGeneration = currentVaultScreenOffSignal()
                            }
                            val processDeath =
                                VaultGalleryImportProcessKnowledge.knownOperationToken !=
                                    saved.operationToken
                            finishVaultGalleryPicker(
                                saved,
                                vaultPickerExpiryMessage(
                                    VaultSessionSecurityPolicy.pickerExpiryCause(
                                        processDeath = processDeath,
                                        screenOff = screenWasTurnedOff,
                                        startedAtElapsedRealtime = importStartedAt,
                                        nowElapsedRealtime =
                                            android.os.SystemClock.elapsedRealtime(),
                                        evidenceKnown = importStartedAt > 0L ||
                                            processDeath || screenWasTurnedOff
                                    ).toVaultPickerExpiryCause(),
                                    uris.size
                                ),
                                expired = true
                            )
                        } else if (savedTargetFolder.isNullOrBlank() || savedTargetFolder != targetFolder) {
                            uris.forEach { VaultInstalledAppArchiveFiles.deleteFromUri(context.cacheDir, it) }
                            val mismatchReport = "The saved Vault import destination does not match the Gallery selection. No files were imported."
                            val mismatchAlready = vaultNoticeAlreadyReported(
                                saved.vaultKind, saved.vaultKindKnown,
                                saved.operationToken, mismatchReport
                            )
                            val mismatchSaved = appendVaultNoticeOnce(
                                mismatchReport, saved.vaultKind,
                                saved.vaultKindKnown, saved.operationToken
                            )
                            val cleared = mismatchSaved &&
                                vaultImportPendingStore.clear(saved.operationToken)
                            val clearNote = when {
                                !mismatchSaved ->
                                    "This outcome could not be saved, so the saved import record was kept and will be reported again."
                                !cleared ->
                                    "The saved import record could not be discarded; it will be reported again when Private Vault is reopened."
                                else -> null
                            }
                            val clearNoteSaved = clearNote == null ||
                                appendVaultNoticeOnce(
                                    clearNote, saved.vaultKind,
                                    saved.vaultKindKnown,
                                    saved.operationToken + ":clear"
                                )
                            // UI token/state clear only after every
                            // segment persisted; an append failure
                            // keeps them for reconciliation.
                            if (mismatchSaved && clearNoteSaved) {
                                vaultImportOperationToken = null
                                vaultPickerStartedAt = 0L
                                showVaultGalleryPicker = false
                                pendingUris = emptyList()
                                vaultImportStartedAt = 0L
                            }
                            showVaultOutcomeSegments(
                                joinGalleryMessages(
                                    if (mismatchAlready) null else mismatchReport,
                                    clearNote
                                ),
                                listOfNotNull(
                                    mismatchReport.takeIf {
                                        mismatchSaved && !mismatchAlready
                                    },
                                    clearNote.takeIf { clearNoteSaved }
                                ),
                                saved.vaultKind, saved.vaultKindKnown,
                                "A previous Vault import outcome was saved and will be shown when that Vault is unlocked.",
                                useError = true
                            )
                        } else {
                            vaultImportPendingStore.clear(saved.operationToken)
                            vaultImportOperationToken = null
                            vaultPickerStartedAt = 0L
                            showVaultGalleryPicker = false
                            pendingUris = uris
                            vaultImportStartedAt = importStartedAt
                            vaultPickerScreenOffAtStart = screenOffGeneration
                            importTargetFolder = savedTargetFolder
                            val activePassphrase = sessionPassphrase
                            if (activePassphrase != null) openVaultAndImport(
                                activePassphrase.copyOf(), uris, savedTargetFolder, importStartedAt,
                                screenOffGeneration
                            ) else showPasswordDialog = true
                        }
                    },
                    onCancelVaultImport = {
                        val saved = vaultImportPendingStore.read(vaultImportOperationToken)
                        val screenOffGeneration = saved?.screenOffGeneration ?: vaultPickerScreenOffAtStart
                        val startedAt = saved?.startedAtElapsedRealtime ?: vaultImportStartedAt
                        val screenWasTurnedOff = VaultSessionSecurityPolicy.shouldLockAfterOperation(
                            screenOffGeneration,
                            currentVaultScreenOffSignal()
                        )
                        val timedOut = VaultSessionSecurityPolicy.hasPickerTimedOut(
                            startedAt,
                            android.os.SystemClock.elapsedRealtime()
                        )
                        if (screenWasTurnedOff) {
                            lastVaultPickerScreenOffMessageGeneration = currentVaultScreenOffSignal()
                        }
                        val processDeath = saved != null &&
                            VaultGalleryImportProcessKnowledge.knownOperationToken !=
                            saved.operationToken
                        finishVaultGalleryPicker(
                            saved,
                            vaultGalleryCancelMessage(
                                when {
                                    processDeath && (screenWasTurnedOff || timedOut) ->
                                        VaultPickerExpiryCause.PROCESS_DEATH
                                    screenWasTurnedOff -> VaultPickerExpiryCause.SCREEN_OFF
                                    timedOut -> VaultPickerExpiryCause.TIMEOUT
                                    else -> null
                                }
                            ),
                            expired = screenWasTurnedOff || timedOut
                        )
                    }
                )
            }
        }
    }
}


@Composable
private fun VaultHeaderAction(
    label: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    Column(
        modifier
            .heightIn(min = 68.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(Color(0xFF1D3A6E))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(vertical = 10.dp, horizontal = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        Icon(icon, contentDescription = label, tint = Color(0xFF7DD3FC), modifier = Modifier.size(20.dp))
        Text(
            label,
            color = Color.White,
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
            textAlign = TextAlign.Center,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun VaultDestinationSectionCard(
    section: VaultDestinationSection,
    onOpenTelegramGallery: (String) -> Unit
) {
    var expanded by remember(section.account.id) { mutableStateOf(false) }
    val isTelegram = section.account.provider == com.habib.storage.cloud.CloudProvider.TELEGRAM
    val providerLabel = when (section.account.provider) {
        com.habib.storage.cloud.CloudProvider.TELEGRAM -> "Telegram"
        com.habib.storage.cloud.CloudProvider.GOOGLE_DRIVE -> "Google Drive"
        com.habib.storage.cloud.CloudProvider.DROPBOX -> "Dropbox"
        com.habib.storage.cloud.CloudProvider.ONE_DRIVE -> "OneDrive"
    }
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = Color.White),
        shape = RoundedCornerShape(14.dp)
    ) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth().clickable {
                    if (isTelegram) onOpenTelegramGallery(section.account.id) else expanded = !expanded
                },
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(Icons.Default.FolderOpen, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(26.dp))
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text(providerLabel, color = MaterialTheme.colorScheme.onSurface, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                    Text(section.account.displayName, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 11.sp)
                    Text(
                        "${section.verifiedFileCount} verified file(s) • ${formatVaultSize(section.storedBytes)} stored",
                        color = MaterialTheme.colorScheme.primary,
                        fontSize = 11.sp
                    )
                }
                Text(if (isTelegram) "Open gallery" else if (expanded) "Hide" else "View", color = MaterialTheme.colorScheme.primary, fontSize = 11.sp)
            }
            if (expanded) {
                Spacer(Modifier.height(8.dp))
                if (!isTelegram) {
                    Text(
                        "Cloud gallery browsing is not available for this provider yet. Only verified Vault backup records are shown here.",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        fontSize = 11.sp
                    )
                }
                if (section.files.isEmpty()) {
                    Text(
                        "No verified files stored in this destination yet.",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        fontSize = 11.sp
                    )
                } else {
                    section.files.forEach { file ->
                        val remoteSize = file.destinations.firstOrNull {
                            it.accountId == section.account.id &&
                                it.status == com.habib.storage.vault.VaultRemoteCopyStatus.VERIFIED
                        }?.actualRemoteSizeBytes ?: 0L
                        Row(
                            Modifier.fillMaxWidth().padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(Icons.Default.Photo, null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text(
                                file.encryptedName,
                                color = MaterialTheme.colorScheme.onSurface,
                                fontSize = 11.sp,
                                modifier = Modifier.weight(1f)
                            )
                            Text(formatVaultSize(remoteSize), color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 10.sp)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun VaultFileRow(
    file: VaultCatalogFile,
    factory: AndroidVaultImportServiceFactory,
    sessionPassphrase: CharArray?,
    vaultKind: VaultKind,
    cachedThumbnail: java.io.File?,
    canDownload: Boolean,
    actionsEnabled: Boolean,
    onThumbnailReady: (java.io.File) -> Unit,
    screenOffSignal: () -> Int,
    onScreenOffDuringOperation: (Int) -> Unit,
    onPreview: () -> Unit,
    onMove: () -> Unit,
    onCopy: () -> Unit,
    onMoveToGallery: () -> Unit,
    onBackup: () -> Unit,
    onDownload: () -> Unit,
    onDelete: () -> Unit,
    onRename: () -> Unit
) {
    var thumbnailFile by remember(file.fileId) { mutableStateOf(cachedThumbnail) }
    LaunchedEffect(file.fileId, sessionPassphrase, cachedThumbnail) {
        thumbnailFile = cachedThumbnail
        // A cached decrypted thumbnail is already ready. Do not decrypt it again:
        // the duplicate result could be released while the row is displaying it.
        if (cachedThumbnail != null) return@LaunchedEffect
        val isImage = file.encryptedMimeType?.startsWith("image/") == true
        val activePassphrase = sessionPassphrase
        val objectId = file.localEncryptedObjectId
        if (isImage && activePassphrase != null && objectId != null) {
            val credential = activePassphrase.copyOf()
            val screenOffAtStart = screenOffSignal()
            try {
                val result = vaultThumbnailSemaphore.withPermit {
                    withContext(Dispatchers.IO) {
                        runCatching {
                            factory.decryptImagePreview(
                                objectId,
                                previewExtensionForMime(file.encryptedMimeType, file.encryptedName),
                                credential.copyOf(),
                                vaultKind,
                                file.fileId
                            )
                        }
                    }
                }
                if (screenOffSignal() != screenOffAtStart) {
                    onScreenOffDuringOperation(screenOffAtStart)
                    return@LaunchedEffect
                }
                result.onSuccess {
                    thumbnailFile = it
                    onThumbnailReady(it)
                }
            } finally {
                credential.fill('\u0000')
            }
        }
    }
    Card(
        modifier = Modifier.fillMaxWidth().clickable(enabled = actionsEnabled, onClick = onPreview),
        colors = CardDefaults.cardColors(containerColor = Color.White),
        shape = RoundedCornerShape(14.dp)
    ) {
        Row(Modifier.fillMaxWidth().padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
            if (thumbnailFile != null) {
                AsyncImage(
                    model = ImageRequest.Builder(LocalContext.current)
                        .data(thumbnailFile)
                        // Decode a thumbnail-sized bitmap instead of the original full-resolution photo.
                        .size(256, 256)
                        .memoryCacheKey("vault-thumb-${vaultKind.name.lowercase()}-${file.fileId}")
                        .diskCacheKey(null)
                        .crossfade(false)
                        .build(),
                    contentDescription = file.encryptedName,
                    modifier = Modifier.size(76.dp).clip(RoundedCornerShape(10.dp)),
                    contentScale = ContentScale.Crop
                )
            } else {
                Icon(Icons.Default.Photo, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(56.dp).padding(12.dp))
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(file.encryptedName, color = MaterialTheme.colorScheme.onSurface, fontWeight = FontWeight.SemiBold, fontSize = 13.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text("${file.encryptedMimeType ?: "File"} • ${formatVaultSize(file.originalSizeBytes)}", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(file.encryptedFolder ?: "Other files", color = MaterialTheme.colorScheme.primary, fontSize = 10.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    if (file.localEncryptedObjectId != null) "Encrypted on this phone"
                    else "Local copy released • remote copy required",
                    color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 10.sp
                )
                var showFileActionsMenu by remember { mutableStateOf(false) }
                Row(
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    TextButton(
                        onClick = onMove,
                        enabled = actionsEnabled,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                    ) {
                        Text("Move", fontSize = 12.sp, maxLines = 1)
                    }
                    TextButton(
                        onClick = onCopy,
                        enabled = actionsEnabled,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                    ) {
                        Text("Copy", fontSize = 12.sp, maxLines = 1)
                    }
                    IconButton(onClick = { showFileActionsMenu = true }, enabled = actionsEnabled) {
                        Icon(
                            imageVector = Icons.Default.MoreVert,
                            contentDescription = "More file actions",
                            tint = MaterialTheme.colorScheme.primary
                        )
                    }
                    DropdownMenu(
                        expanded = showFileActionsMenu,
                        onDismissRequest = { showFileActionsMenu = false }
                    ) {
                        DropdownMenuItem(
                            text = { Text("Move") },
                            onClick = { showFileActionsMenu = false; onMove() },
                            enabled = actionsEnabled
                        )
                        DropdownMenuItem(
                            text = { Text("Copy") },
                            onClick = { showFileActionsMenu = false; onCopy() },
                            enabled = actionsEnabled
                        )
                        DropdownMenuItem(
                            text = { Text("To Gallery") },
                            onClick = { showFileActionsMenu = false; onMoveToGallery() },
                            enabled = actionsEnabled
                        )
                        if (vaultKind == VaultKind.ORIGINAL && file.localEncryptedObjectId != null) {
                            DropdownMenuItem(
                                text = { Text("Telegram") },
                                onClick = { showFileActionsMenu = false; onBackup() },
                                enabled = actionsEnabled
                            )
                        }
                        if (canDownload) {
                            DropdownMenuItem(
                                text = { Text("Save to Phone") },
                                onClick = { showFileActionsMenu = false; onDownload() },
                                enabled = actionsEnabled
                            )
                        }
                        DropdownMenuItem(
                            text = { Text("Rename") },
                            onClick = { showFileActionsMenu = false; onRename() },
                            enabled = actionsEnabled
                        )
                        DropdownMenuItem(
                            text = { Text("Delete", color = MaterialTheme.colorScheme.error) },
                            onClick = { showFileActionsMenu = false; onDelete() },
                            enabled = actionsEnabled
                        )
                    }
                }
            }
        }
    }
}


private data class VaultImportBatchResult(
    val opened: com.habib.storage.cloud.OpenedPrivateVault,
    val importedCount: Int,
    val failures: List<String>,
    val importedMediaUris: List<Uri>,
    val unsupportedMediaSourceCount: Int
)

/**
 * Returns a deletable MediaStore URI only for image/video items selected from MediaStore.
 * SAF/cloud/document-provider URIs are deliberately excluded: their originals are never
 * removed by guessing provider-specific delete behavior.
 */
private fun mediaStoreUriForVaultImport(context: android.content.Context, uri: Uri, mimeType: String): Uri? {
    if (!mimeType.startsWith("image/") && !mimeType.startsWith("video/")) return null
    if (uri.authority == "media") return uri
    if (!DocumentsContract.isDocumentUri(context, uri) ||
        uri.authority != "com.android.providers.media.documents") return null

    val documentId = runCatching { DocumentsContract.getDocumentId(uri) }.getOrNull() ?: return null
    val separator = documentId.indexOf(':')
    if (separator <= 0 || separator == documentId.lastIndex) return null
    val type = documentId.substring(0, separator)
    val mediaId = documentId.substring(separator + 1).toLongOrNull() ?: return null
    val collection = when (type) {
        "image" -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        "video" -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        else -> return null
    }
    return ContentUris.withAppendedId(collection, mediaId)
}

private fun formatVaultSize(bytes: Long): String {
    if (bytes < 1024L) return "$bytes B"
    val units = listOf("KB", "MB", "GB", "TB")
    var value = bytes.toDouble()
    var index = -1
    do { value /= 1024.0; index++ } while (value >= 1024.0 && index < units.lastIndex)
    return String.format(java.util.Locale.US, "%.1f %s", value, units[index])
}

private fun previewVideoExtensionForMime(mimeType: String?, displayName: String? = null): String {
    val supported = setOf("mp4", "m4v", "3gp", "webm", "mkv", "mov")
    val namedExtension = displayName?.substringAfterLast('.', "")?.lowercase()
    if (namedExtension != null && namedExtension in supported) return namedExtension
    return when (mimeType?.lowercase()) {
        "video/mp4" -> "mp4"
        "video/x-m4v" -> "m4v"
        "video/3gpp" -> "3gp"
        "video/webm" -> "webm"
        "video/x-matroska" -> "mkv"
        "video/quicktime" -> "mov"
        else -> "mp4"
    }
}

private fun previewAudioExtensionForMime(mimeType: String?, displayName: String): String {
    val supported = setOf("mp3", "m4a", "aac", "wav", "ogg", "flac", "opus", "amr")
    val namedExtension = displayName.substringAfterLast('.', "").lowercase()
    if (namedExtension in supported) return namedExtension
    return when (mimeType?.lowercase()) {
        "audio/mpeg" -> "mp3"
        "audio/mp4", "audio/x-m4a" -> "m4a"
        "audio/aac" -> "aac"
        "audio/wav", "audio/x-wav" -> "wav"
        "audio/ogg", "application/ogg" -> "ogg"
        "audio/flac", "audio/x-flac" -> "flac"
        "audio/opus" -> "opus"
        "audio/amr" -> "amr"
        else -> throw IllegalArgumentException("This audio format cannot be previewed in Private Vault.")
    }
}

private fun vaultPreviewCacheExtension(file: VaultCatalogFile): String? {
    val extension = file.encryptedName.substringAfterLast('.', "").lowercase()
    val mime = file.encryptedMimeType?.substringBefore(';')?.trim()?.lowercase()
    return when {
        mime == "application/pdf" || extension == "pdf" -> "pdf"
        mime?.startsWith("video/") == true || extension in setOf("mp4", "m4v", "3gp", "webm", "mkv", "mov") ->
            previewVideoExtensionForMime(mime, file.encryptedName)
        mime?.startsWith("audio/") == true || extension in setOf("mp3", "m4a", "aac", "wav", "ogg", "flac", "opus", "amr") ->
            previewAudioExtensionForMime(mime, file.encryptedName)
        mime?.startsWith("image/") == true || extension in setOf("jpg", "jpeg", "png", "webp", "gif", "bmp", "heic", "heif") ->
            previewExtensionForMime(mime, file.encryptedName)
        else -> null
    }
}

private fun previewExtensionForMime(mimeType: String?, displayName: String? = null): String {
    val supported = setOf("jpg", "jpeg", "png", "webp", "gif", "bmp", "heic", "heif")
    val namedExtension = displayName?.substringAfterLast('.', "")?.lowercase()
    if (namedExtension != null && namedExtension in supported) return namedExtension
    return when (mimeType?.lowercase()) {
        "image/jpeg" -> "jpg"
        "image/png" -> "png"
        "image/webp" -> "webp"
        "image/gif" -> "gif"
        else -> "img"
    }
}