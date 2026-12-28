package com.habib.storage

import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Apps
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.graphics.Color
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

private data class ExportableInstalledApp(
    val packageName: String,
    val label: String,
    val applicationInfo: ApplicationInfo,
    val packageInfo: PackageInfo
)

@Composable
internal fun InstalledAppBackupScreen() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val packageManager = context.packageManager
    val apps = remember(context) {
        val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        packageManager.queryIntentActivities(launcherIntent, PackageManager.MATCH_ALL)
            .mapNotNull { it.activityInfo?.applicationInfo }
            .distinctBy { it.packageName }
            .mapNotNull { info ->
                runCatching {
                    val packageInfo = if (Build.VERSION.SDK_INT >= 33) {
                        packageManager.getPackageInfo(info.packageName, PackageManager.PackageInfoFlags.of(0))
                    } else {
                        @Suppress("DEPRECATION")
                        packageManager.getPackageInfo(info.packageName, 0)
                    }
                    ExportableInstalledApp(
                        packageName = info.packageName,
                        label = packageManager.getApplicationLabel(info).toString(),
                        applicationInfo = info,
                        packageInfo = packageInfo
                    )
                }.getOrNull()
            }
            .sortedBy { it.label.lowercase() }
    }
    val pendingStore = remember(context) { InstalledAppExportPendingStore(context) }
    var selectedPackages by remember { mutableStateOf(pendingStore.readSelection()) }
    var exportPickerToken by rememberSaveable { mutableStateOf<String?>(null) }
    var status by remember { mutableStateOf<String?>(null) }
    val activityTaskScope = (context as? MainActivity)?.lifecycleScope ?: scope
    /**
     * Persist [segments] first, then show [display] and remove exactly
     * those segments — but only while live-unlocked. Completion during
     * App Lock keeps the saved segments for entry after unlock.
     */
    fun persistAndShowInstalledNotice(
        segments: List<String>,
        display: String,
        token: String? = null
    ): Boolean {
        val store = PendingExpiredNoticeStore(context)
        // Per-segment accounting: each segment gets its own content-
        // derived tombstone (stable when the segment list shifts; the
        // legacy index token still counts as already-reported). An
        // already-reported segment is SAVED — never a false "could
        // not be saved" — and is neither re-appended nor shown again.
        var displayText = display
        val savedSegments = mutableListOf<String>()
        var allSaved = true
        segments.forEachIndexed { index, segment ->
            val segmentToken = token?.let { noticeSegmentToken(it, segment) }
            val legacyToken = token?.let { it + ":seg" + index }
            // Token-less segments use the content tombstone, so a
            // stale repeat is already-reported, never re-shown.
            val already = store.hasReportedNotice(
                PendingExpiredNoticeStore.KEY_INSTALLED_EXPORT,
                segmentToken, segment
            ) || store.hasReportedToken(
                PendingExpiredNoticeStore.KEY_INSTALLED_EXPORT, legacyToken
            )
            if (already) {
                displayText = removeNoticeSegmentText(displayText, segment)
                    ?: displayText
            } else if (store.appendNoticeOnce(
                    PendingExpiredNoticeStore.KEY_INSTALLED_EXPORT,
                    segmentToken, segment
                )
            ) {
                savedSegments += segment
            } else {
                allSaved = false
            }
        }
        if ((context as? MainActivity)?.isAppUnlockedLive != true && allSaved) {
            return allSaved
        }
        status = joinGalleryMessages(
            status, displayText,
            if (!allSaved) "This outcome could not be saved to show again later." else null
        )
        if ((context as? MainActivity)?.isAppUnlockedLive == true) {
            savedSegments.forEach {
                store.removeNoticeForDisplay(
                    PendingExpiredNoticeStore.KEY_INSTALLED_EXPORT, it
                )
            }
        }
        return allSaved
    }

    fun reportInstalledNotice(report: String, token: String? = null) =
        persistAndShowInstalledNotice(listOf(report), report, token)

    /** Corrupt record: report saved before clear; save failure keeps it. */
    fun reportCorruptInstalledRecord() {
        val base = "A previous app export could not be verified. " +
            "The selected destination may contain an empty or incomplete ZIP; check it before relying on it."
        val store = PendingExpiredNoticeStore(context)
        if (!store.appendNotice(PendingExpiredNoticeStore.KEY_INSTALLED_EXPORT, base)) {
            status = joinGalleryMessages(
                status, base,
                "This outcome could not be saved, so the saved record was kept and will be reported again."
            )
            return
        }
        val cleared = pendingStore.clearCorruptRecord()
        val report = corruptRecordReport(
            base, cleared,
            clearedTail = "It was discarded. Export again when ready.",
            unclearedTail = "It could not be discarded. Restart the app, then export again."
        )
        // Label-scoped replace: earlier corrupt segment (any tail) goes.
        val finalSaved = store.replaceCorruptNotice(
            PendingExpiredNoticeStore.KEY_INSTALLED_EXPORT, "app export", base, report
        )
        if (!finalSaved) {
            // Warning persisted as its own segment beside the base:
            // App-locked, both stay saved and show together later.
            store.appendNotice(
                PendingExpiredNoticeStore.KEY_INSTALLED_EXPORT,
                CORRUPT_FINAL_UNSAVED_WARNING
            )
        }
        if ((context as? MainActivity)?.isAppUnlockedLive != true) return
        if (finalSaved) {
            status = joinGalleryMessages(status, report)
            store.removeNoticeForDisplay(
                PendingExpiredNoticeStore.KEY_INSTALLED_EXPORT, report
            )
        } else {
            status = joinGalleryMessages(
                status, base, CORRUPT_FINAL_UNSAVED_WARNING
            )
            store.removeNoticeForDisplay(
                PendingExpiredNoticeStore.KEY_INSTALLED_EXPORT, base
            )
            store.removeNoticeForDisplay(
                PendingExpiredNoticeStore.KEY_INSTALLED_EXPORT,
                CORRUPT_FINAL_UNSAVED_WARNING
            )
        }
    }
    fun clearPendingNote(token: String): String? =
        if (pendingStore.clearPending(token)) null else
            "The saved app-export record could not be discarded; it will be reported again when this screen is reopened."
    fun updateSelection(next: Set<String>) {
        selectedPackages = next
        runCatching { pendingStore.saveSelection(next) }.onFailure {
            status = "The app selection could not be preserved on this device."
        }
    }
    var exporting by remember { mutableStateOf(false) }
    var pickerScreenOffAtStart by remember {
        mutableStateOf((context as? MainActivity)?.vaultScreenOffSignal ?: 0)
    }
    DisposableEffect(Unit) {
        onDispose {
            val store = PendingExpiredNoticeStore(context)
            val activity = context as? MainActivity
            when {
                activity?.isChangingConfigurations == true -> Unit
                activity?.isAppUnlockedLive != true -> store.reappendShownOrWarn(
                    PendingExpiredNoticeStore.KEY_INSTALLED_EXPORT
                )
                else -> store.acknowledgeShownOrWarn(
                    PendingExpiredNoticeStore.KEY_INSTALLED_EXPORT
                )
            }
        }
    }
    // Reconcile an export interrupted by process death. A record whose
    // picker slot is still current is left to its callback.
    LaunchedEffect(Unit) {
        // Saved expired/orphan reports show once on entry, then clear.
        val noticeStore = PendingExpiredNoticeStore(context)
        var consumedEntryNotice: String? = null
        noticeStore.consumeNoticeForDisplay(PendingExpiredNoticeStore.KEY_INSTALLED_EXPORT)
            ?.let {
                consumedEntryNotice = it
                status = joinGalleryMessages(
                    status, it,
                    if (noticeStore.read(
                            PendingExpiredNoticeStore.KEY_INSTALLED_EXPORT
                        ) != null
                    ) {
                        "This outcome could not be removed from the saved notices and may be shown again."
                    } else null
                )
            }
        if (pendingStore.hasCorruptRecord()) {
            reportCorruptInstalledRecord()
            return@LaunchedEffect
        }
        var orphan = pendingStore.readAnyPending() ?: return@LaunchedEffect
        // Executing in this process: wait like Gallery instead of
        // skipping into a wedge nobody reports. Lease expiry under a
        // live writer is reported once; the record is never freed.
        var leaseReported = false
        while (InstalledExportActiveTokens.isActive(orphan.token)) {
            if (!leaseReported && VaultSessionSecurityPolicy.hasPickerTimedOut(
                    orphan.executingStartedAtElapsedRealtime
                        .takeIf { it > 0L } ?: orphan.startedAtElapsedRealtime,
                    android.os.SystemClock.elapsedRealtime()
                )
            ) {
                leaseReported = true
                reportInstalledNotice(
                    "A previous app export is still writing after its time limit, so its outcome could not be verified yet. Its saved record was kept and no duplicate export was started; it will be reported when it finishes."
                )
            }
            delay(500L)
            val current = pendingStore.readAnyPending()
            if (current == null || current.token != orphan.token) {
                if (current == null && pendingStore.hasCorruptRecord()) {
                    reportCorruptInstalledRecord()
                }
                // Record cleared by the executing writer in this
                // process: it owns the outcome report, so reporting
                // "finished" here would duplicate it.
                return@LaunchedEffect
            }
            orphan = current
        }
        val activity = context as? MainActivity
        val slotCurrent = activity != null &&
            activity.isExternalPickerTokenCurrent("installed-app-export", orphan.token)
        val expired = activity?.externalPickerRestoredAfterProcessDeath(
            "installed-app-export", orphan.token
        ) == true || VaultSessionSecurityPolicy.shouldRejectPickerResult(
            orphan.startedAtElapsedRealtime,
            android.os.SystemClock.elapsedRealtime(),
            orphan.screenOffGeneration,
            activity?.vaultScreenOffSignal ?: orphan.screenOffGeneration
        )
        if (slotCurrent && !expired &&
            orphan.phase == InstalledAppExportPendingOperation.PHASE_AWAITING_CALLBACK
        ) {
            return@LaunchedEffect
        }
        if (!pendingStore.tryClaimReconcile(orphan.token)) {
            status = joinGalleryMessages(
                status,
                "A previous app export is already being verified; its outcome will be reported once."
            )
            return@LaunchedEffect
        }
        try {
            val current = pendingStore.readPending(orphan.token)
                ?: return@LaunchedEffect
            val report = if (current.phase == InstalledAppExportPendingOperation.PHASE_EXECUTING) {
                "A previous app export was interrupted while writing. The selected destination may contain an empty or incomplete ZIP; check it before relying on it. No success was confirmed."
            } else {
                "A previous app export was interrupted before a destination was confirmed. No archive was confirmed saved; if a destination file was created, it may be empty. Export again."
            }
            val already = PendingExpiredNoticeStore(context).hasReportedToken(
                PendingExpiredNoticeStore.KEY_INSTALLED_EXPORT, current.token
            )
            // Notice saved BEFORE the record clears / session commits.
            val noticeSaved = PendingExpiredNoticeStore(context).appendNoticeOnce(
                PendingExpiredNoticeStore.KEY_INSTALLED_EXPORT, current.token, report
            )
            if (slotCurrent && noticeSaved) {
                activity?.commitFinishExternalPicker(
                    "installed-app-export", current.token
                )
                PendingPickerLaunchEvidenceStore(context)
                    .clearIfToken("installed-app-export", current.token)
            }
            val clearNote = if (noticeSaved) {
                clearPendingNote(current.token)
            } else {
                "This outcome could not be saved, so the saved app-export record was kept and will be reported again when this screen is reopened."
            }
            // Entry duplicate guard: a segment already consumed+shown
            // at this entry is not shown a second time.
            val alreadyShown = already || (consumedEntryNotice != null &&
                VaultPendingUnlockNoticeStore.containsNoticeSegment(
                    consumedEntryNotice!!, report
                ))
            val segments = listOfNotNull(
                report.takeIf { noticeSaved }, clearNote
            )
            persistAndShowInstalledNotice(
                if (already) listOfNotNull(clearNote) else segments,
                joinGalleryMessages(
                    if (alreadyShown) null else report, clearNote,
                    if (!noticeSaved) {
                        "This outcome could not be saved to show again later."
                    } else null
                ),
                current.token?.let { it + ":clear" }
            )
        } finally {
            pendingStore.releaseReconcileClaim(orphan.token)
        }
    }

    val exportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/zip")
    ) { uri: Uri? ->
        val activity = context as? MainActivity
        val callbackToken = exportPickerToken
            ?: activity?.currentExternalPickerToken("installed-app-export")
        val pending = pendingStore.readPending(callbackToken)
        val tokenIsCurrent = callbackToken != null && activity != null &&
            activity.isExternalPickerTokenCurrent("installed-app-export", callbackToken)
        if (!tokenIsCurrent) {
            // Stale callback: joined message + persisted notice, never
            // silent, and newer state is not touched.
            reportInstalledNotice(
                "An expired app-export result was discarded because it no longer matched the current request. No archive was created by this callback; export again.",
                callbackToken
            )
            return@rememberLauncherForActivityResult
        }
        val token: String = callbackToken
            ?: return@rememberLauncherForActivityResult
        if (pending == null) {
            val hasCorrupt = pendingStore.hasCorruptRecord()
            val corruptBase = "A previous app export could not be verified. " +
                "The selected destination may contain an empty or incomplete ZIP; check it before relying on it."
            val corruptSaved = !hasCorrupt || PendingExpiredNoticeStore(context)
                .appendNotice(PendingExpiredNoticeStore.KEY_INSTALLED_EXPORT, corruptBase)
            val corruptNote = if (!hasCorrupt) null else if (!corruptSaved) {
                joinGalleryMessages(
                    corruptBase,
                    "This outcome could not be saved, so the saved record was kept and will be reported again."
                )
            } else {
                val clearedCorrupt = pendingStore.clearCorruptRecord()
                val note = corruptRecordReport(
                    corruptBase, clearedCorrupt,
                    clearedTail = "It was discarded. Export again when ready.",
                    unclearedTail =
                        "It could not be discarded. Restart the app, then export again."
                )
                val replaced = PendingExpiredNoticeStore(context)
                    .replaceCorruptNotice(
                        PendingExpiredNoticeStore.KEY_INSTALLED_EXPORT,
                        "app export", corruptBase, note
                    )
                if (replaced) note else {
                    PendingExpiredNoticeStore(context).appendNotice(
                        PendingExpiredNoticeStore.KEY_INSTALLED_EXPORT,
                        CORRUPT_FINAL_UNSAVED_WARNING
                    )
                    joinGalleryMessages(
                        corruptBase, CORRUPT_FINAL_UNSAVED_WARNING
                    )
                }
            }
            val mismatchNote = if (!hasCorrupt &&
                pendingStore.readAnyPending() != null
            ) {
                "A different previous app export is still saved and was not overwritten; reopen this screen so it can be verified and reported."
            } else null
            val noMatchReport =
                "The app-export result had no matching saved operation. No archive was confirmed saved; if a destination file was created, it may be empty."
            val noMatchAlready = PendingExpiredNoticeStore(context)
                .hasReportedNotice(
                    PendingExpiredNoticeStore.KEY_INSTALLED_EXPORT,
                    callbackToken, noMatchReport
                )
            val noMatchSaved = PendingExpiredNoticeStore(context).appendNoticeOnce(
                PendingExpiredNoticeStore.KEY_INSTALLED_EXPORT,
                callbackToken, noMatchReport
            )
            val segmentsSaved = persistAndShowInstalledNotice(
                listOfNotNull(
                    noMatchReport.takeIf { noMatchSaved && !noMatchAlready },
                    corruptNote, mismatchNote
                ),
                joinGalleryMessages(
                    if (noMatchAlready) null else noMatchReport,
                    corruptNote, mismatchNote
                ),
                callbackToken?.let { it + ":clear" }
            )
            if (noMatchSaved && segmentsSaved) {
                activity?.commitFinishExternalPicker(
                    "installed-app-export", callbackToken
                )
                PendingPickerLaunchEvidenceStore(context)
                    .clearIfToken("installed-app-export", callbackToken)
                exportPickerToken = null
            }
            return@rememberLauncherForActivityResult
        }
        val processDeath = activity?.externalPickerRestoredAfterProcessDeath(
            "installed-app-export", callbackToken
        ) == true
        val pickerPeek = activity?.peekExternalPickerExpiry(
            "installed-app-export", callbackToken
        )
        val pickerExpired = pickerPeek?.expired != false ||
            VaultSessionSecurityPolicy.shouldRejectPickerResult(
                pending.startedAtElapsedRealtime,
                android.os.SystemClock.elapsedRealtime(),
                pending.screenOffGeneration,
                activity?.vaultScreenOffSignal ?: pending.screenOffGeneration
            )
        val screenOff = (activity?.vaultScreenOffSignal ?: pending.screenOffGeneration) != pending.screenOffGeneration
        if (pickerExpired) {
            val report = if (processDeath) {
                "The app was restarted while the export-location picker was open, so the selection was discarded. No archive was confirmed saved; if a destination file was created, it may be empty. Export again."
            } else {
                externalPickerExpiryMessage(
                    itemDescription = "export location",
                    screenOff = screenOff,
                    hasSelection = uri != null
                ) + " No archive was confirmed saved; if a destination file was created, it may be empty."
            }
            val already = PendingExpiredNoticeStore(context).hasReportedNotice(
                PendingExpiredNoticeStore.KEY_INSTALLED_EXPORT,
                callbackToken, report
            )
            val noticeSaved = PendingExpiredNoticeStore(context).appendNoticeOnce(
                PendingExpiredNoticeStore.KEY_INSTALLED_EXPORT, callbackToken, report
            )
            val clearNote = if (noticeSaved) clearPendingNote(token) else
                "This outcome could not be saved, so the saved app-export record was kept and will be reported again when this screen is reopened."
            val segmentsSaved = persistAndShowInstalledNotice(
                listOfNotNull(
                    report.takeIf { noticeSaved && !already }, clearNote
                ),
                joinGalleryMessages(if (already) null else report, clearNote),
                callbackToken?.let { it + ":clear" }
            )
            if (noticeSaved && segmentsSaved) {
                activity?.commitFinishExternalPicker(
                    "installed-app-export", callbackToken
                )
                PendingPickerLaunchEvidenceStore(context)
                    .clearIfToken("installed-app-export", callbackToken)
                exportPickerToken = null
            }
        } else if (uri == null) {
            val report = "Export cancelled. No app files were changed. " +
                "No archive was confirmed saved; if a destination file was created, it may be empty."
            val already = PendingExpiredNoticeStore(context).hasReportedNotice(
                PendingExpiredNoticeStore.KEY_INSTALLED_EXPORT,
                callbackToken, report
            )
            val noticeSaved = PendingExpiredNoticeStore(context).appendNoticeOnce(
                PendingExpiredNoticeStore.KEY_INSTALLED_EXPORT, callbackToken, report
            )
            val clearNote = if (noticeSaved) clearPendingNote(token) else
                "This outcome could not be saved, so the saved app-export record was kept and will be reported again when this screen is reopened."
            val segmentsSaved = persistAndShowInstalledNotice(
                listOfNotNull(
                    report.takeIf { noticeSaved && !already }, clearNote
                ),
                joinGalleryMessages(
                    if (already) null else report, clearNote
                ),
                callbackToken?.let { it + ":clear" }
            )
            if (noticeSaved && segmentsSaved) {
                activity?.commitFinishExternalPicker(
                    "installed-app-export", callbackToken
                )
                PendingPickerLaunchEvidenceStore(context)
                    .clearIfToken("installed-app-export", callbackToken)
                exportPickerToken = null
            }
        } else {
            val selected = apps.filter { it.packageName in pending.selectedPackages }
            if (selected.size != pending.selectedPackages.size) {
                val report = "One or more selected apps are no longer available for export. " +
                    "No archive was confirmed saved; if a destination file was created, it may be empty."
                val already = PendingExpiredNoticeStore(context).hasReportedNotice(
                    PendingExpiredNoticeStore.KEY_INSTALLED_EXPORT,
                    callbackToken, report
                )
                val noticeSaved = PendingExpiredNoticeStore(context)
                    .appendNoticeOnce(
                        PendingExpiredNoticeStore.KEY_INSTALLED_EXPORT,
                        callbackToken, report
                    )
                val clearNote = if (noticeSaved) clearPendingNote(token) else
                    "This outcome could not be saved, so the saved app-export record was kept and will be reported again when this screen is reopened."
                val segmentsSaved = persistAndShowInstalledNotice(
                    listOfNotNull(
                        report.takeIf { noticeSaved && !already }, clearNote
                    ),
                    joinGalleryMessages(if (already) null else report, clearNote),
                    callbackToken?.let { it + ":clear" }
                )
                if (noticeSaved && segmentsSaved) {
                    activity?.commitFinishExternalPicker(
                        "installed-app-export", callbackToken
                    )
                    PendingPickerLaunchEvidenceStore(context)
                        .clearIfToken("installed-app-export", callbackToken)
                    exportPickerToken = null
                }
                return@rememberLauncherForActivityResult
            }
            // Keep the record through execution so process death mid-write
            // is reported instead of leaving a silent partial archive.
            if (!pendingStore.markExecuting(token, uri.toString())) {
                val report = "The export could not be preserved safely, so writing was not started. " +
                    "No archive was confirmed saved; if a destination file was created, it may be empty."
                val already = PendingExpiredNoticeStore(context).hasReportedNotice(
                    PendingExpiredNoticeStore.KEY_INSTALLED_EXPORT,
                    callbackToken, report
                )
                val noticeSaved = PendingExpiredNoticeStore(context)
                    .appendNoticeOnce(
                        PendingExpiredNoticeStore.KEY_INSTALLED_EXPORT,
                        callbackToken, report
                    )
                val clearNote = if (noticeSaved) clearPendingNote(token) else
                    "This outcome could not be saved, so the saved app-export record was kept and will be reported again when this screen is reopened."
                val segmentsSaved = persistAndShowInstalledNotice(
                    listOfNotNull(
                        report.takeIf { noticeSaved && !already }, clearNote
                    ),
                    joinGalleryMessages(if (already) null else report, clearNote),
                    callbackToken?.let { it + ":clear" }
                )
                if (noticeSaved && segmentsSaved) {
                    activity?.commitFinishExternalPicker(
                        "installed-app-export", callbackToken
                    )
                    PendingPickerLaunchEvidenceStore(context)
                        .clearIfToken("installed-app-export", callbackToken)
                    exportPickerToken = null
                }
                return@rememberLauncherForActivityResult
            }
            // Execution handoff: the executing record is kept, so its
            // outcome is still reported truthfully when writing ends.
            activity?.commitFinishExternalPicker(
                "installed-app-export", callbackToken
            )
            exportPickerToken = null
            InstalledExportActiveTokens.mark(token)
            exporting = true
            activityTaskScope.launch {
                val result = runCatching {
                    // Build and close the complete archive in app-private temporary storage first.
                    // The user-selected document is touched only after ZIP creation succeeds.
                    val tempZip = withContext(Dispatchers.IO) {
                        File.createTempFile("habib-app-backup-", ".zip", context.cacheDir)
                    }
                    try {
                        withContext(Dispatchers.IO) {
                            ZipOutputStream(tempZip.outputStream().buffered()).use { zip ->
                                val metadata = JSONArray()
                                selected.forEach { app ->
                                    val versionCode = if (Build.VERSION.SDK_INT >= 28) {
                                        app.packageInfo.longVersionCode
                                    } else {
                                        @Suppress("DEPRECATION")
                                        app.packageInfo.versionCode.toLong()
                                    }
                                    metadata.put(JSONObject().apply {
                                        put("label", app.label)
                                        put("packageName", app.packageName)
                                        put("versionName", app.packageInfo.versionName ?: "")
                                        put("versionCode", versionCode)
                                    })
                                    val baseApk = File(app.applicationInfo.sourceDir)
                                    check(baseApk.isFile && baseApk.canRead()) {
                                        "The base APK for ${app.label} is not readable on this Android device."
                                    }
                                    zip.putNextEntry(ZipEntry("apps/${app.packageName}/base.apk"))
                                    try {
                                        baseApk.inputStream().use { it.copyTo(zip) }
                                    } catch (cancelled: kotlinx.coroutines.CancellationException) {
                                        throw cancelled
                                    } catch (failure: Exception) {
                                        throw IllegalStateException(
                                            "Failed to read the base APK for ${app.label}.",
                                            failure
                                        )
                                    }
                                    zip.closeEntry()

                                    app.applicationInfo.splitSourceDirs.orEmpty().forEachIndexed { index, splitPath ->
                                        val splitApk = File(splitPath)
                                        check(splitApk.isFile && splitApk.canRead()) {
                                            "Split APK ${splitApk.name} for ${app.label} is missing or unreadable."
                                        }
                                        zip.putNextEntry(ZipEntry("apps/${app.packageName}/split-$index.apk"))
                                        try {
                                            splitApk.inputStream().use { it.copyTo(zip) }
                                        } catch (cancelled: kotlinx.coroutines.CancellationException) {
                                            throw cancelled
                                        } catch (failure: Exception) {
                                            throw IllegalStateException(
                                                "Failed to read split APK ${splitApk.name} for ${app.label}.",
                                                failure
                                            )
                                        }
                                        zip.closeEntry()
                                    }
                                }
                                zip.putNextEntry(ZipEntry("metadata.json"))
                                zip.write(metadata.toString(2).toByteArray(Charsets.UTF_8))
                                zip.closeEntry()
                            }
                        }

                        // Publish the finished archive only after every APK and metadata entry
                        // has been written successfully.
                        withContext(Dispatchers.IO) {
                            val output = context.contentResolver.openOutputStream(uri, "w")
                                ?: error("Android could not open the selected export destination.")
                            val copied = output.use { destination ->
                                tempZip.inputStream().buffered().use { source -> source.copyTo(destination) }
                            }
                            check(copied == tempZip.length()) {
                                "The export destination did not receive the complete archive."
                            }
                            // Reopen and verify the destination size before
                            // claiming success.
                            val destinationSize = runCatching {
                                context.contentResolver.query(
                                    uri,
                                    arrayOf(android.provider.OpenableColumns.SIZE),
                                    null, null, null
                                )?.use { cursor ->
                                    val sizeIndex = cursor.getColumnIndex(
                                        android.provider.OpenableColumns.SIZE
                                    )
                                    if (cursor.moveToFirst() && sizeIndex >= 0 &&
                                        !cursor.isNull(sizeIndex)
                                    ) cursor.getLong(sizeIndex) else null
                                }
                            }.getOrNull()
                            check(destinationSize != null && destinationSize == tempZip.length()) {
                                "The exported archive could not be verified at the destination."
                            }
                        }
                    } finally {
                        withContext(Dispatchers.IO) { tempZip.delete() }
                    }
                }
                exporting = false
                if (result.exceptionOrNull() is kotlinx.coroutines.CancellationException) {
                    InstalledExportActiveTokens.unmark(token)
                    // Keep the executing record for orphan reconciliation.
                    throw result.exceptionOrNull() as kotlinx.coroutines.CancellationException
                }
                val outcome = result.fold(
                    onSuccess = { "App APKs and metadata exported and verified. Add this ZIP to the Vault Apps folder." },
                    onFailure = {
                        if (it is kotlinx.coroutines.CancellationException) {
                            "App export was interrupted. The selected destination may contain an empty or incomplete ZIP; check it before relying on it."
                        } else {
                            "${it.message ?: "App export failed."} The selected destination may contain an empty or incomplete ZIP; check it before relying on it."
                        }
                    }
                )
                // Claim before clear/report and stay "active" until
                // done: entry reconciliation must not duplicate the
                // report or clear the record under this writer.
                if (pendingStore.tryClaimReconcile(token)) {
                    try {
                        // Notice saved BEFORE the record clears; a
                        // failed save keeps the record for reconcile.
                        val already = PendingExpiredNoticeStore(context)
                            .hasReportedToken(
                                PendingExpiredNoticeStore.KEY_INSTALLED_EXPORT,
                                callbackToken
                            )
                        val noticeSaved = PendingExpiredNoticeStore(context)
                            .appendNoticeOnce(
                                PendingExpiredNoticeStore.KEY_INSTALLED_EXPORT,
                                callbackToken, outcome
                            )
                        val clearNote = if (noticeSaved) {
                            clearPendingNote(token)
                        } else {
                            "This outcome could not be saved, so the saved app-export record was kept and will be reported again when this screen is reopened."
                        }
                        persistAndShowInstalledNotice(
                            listOfNotNull(
                                outcome.takeIf { noticeSaved && !already },
                                clearNote
                            ),
                            joinGalleryMessages(
                                if (already) null else outcome, clearNote
                            ),
                            callbackToken?.let { it + ":clear" }
                        )
                    } finally {
                        pendingStore.releaseReconcileClaim(token)
                        InstalledExportActiveTokens.unmark(token)
                    }
                } else {
                    InstalledExportActiveTokens.unmark(token)
                }
            }
        }
    }

    Column(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxWidth().padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                androidx.compose.material3.Icon(Icons.Default.Apps, null, tint = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.size(8.dp))
                Text("Installed App Backup", color = Color(0xFF17243A), fontSize = 20.sp, fontWeight = FontWeight.Bold)
            }
            Text(
                "Select installed apps to export their APK package(s) and version metadata. Save the ZIP, then import it into the Vault Apps folder.",
                color = Color(0xFF5B6B82),
                fontSize = 12.sp
            )
            Spacer(Modifier.size(8.dp))
            Card(colors = CardDefaults.cardColors(containerColor = Color(0xFFFFF5E8))) {
                Text(
                    "Android blocks ordinary apps from reading another app's private database, credentials, or sandbox. This export does not include private app data. Use each app's own Export/Backup feature and add those exported files to the Vault Apps folder separately.",
                    modifier = Modifier.padding(12.dp),
                    color = Color(0xFF76502B),
                    fontSize = 11.sp
                )
            }
            Row(
                Modifier.fillMaxWidth().padding(top = 8.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("${selectedPackages.size} of ${apps.size} selected", color = Color(0xFF17243A), fontWeight = FontWeight.SemiBold)
                TextButton(onClick = {
                    updateSelection(if (selectedPackages.size == apps.size) emptySet() else apps.map { it.packageName }.toSet())
                }, enabled = !exporting) {
                    Text(if (selectedPackages.size == apps.size) "Clear all" else "Select all")
                }
            }
            Button(
                onClick = {
                    if (pendingStore.hasCorruptRecord()) {
                        reportCorruptInstalledRecord()
                        return@Button
                    }
                    if (pendingStore.readAnyPending() != null) {
                        status = "A previous app export is still pending. Wait for its result before starting another export."
                        return@Button
                    }
                    val activity = context as? MainActivity
                    val startedAt = android.os.SystemClock.elapsedRealtime()
                    val screenOffGeneration = activity?.vaultScreenOffSignal ?: 0
                    val selectedAtLaunch = selectedPackages.toSet()
                    var launchedToken: String? = null
                    val failure = if (activity != null) {
                        activity.launchExternalPickerSafelyWithToken("installed-app-export") { token ->
                            launchedToken = token
                            pendingStore.savePending(InstalledAppExportPendingOperation(
                                token = token,
                                startedAtElapsedRealtime = startedAt,
                                screenOffGeneration = screenOffGeneration,
                                selectedPackages = selectedAtLaunch
                            ))
                            exportPickerToken = token
                            exportLauncher.launch("Habib_Storage_Apps_Backup.zip")
                        }
                    } else {
                        IllegalStateException("The app-export picker needs the main app screen. Nothing was opened.")
                    }
                    if (failure != null) {
                        val report = "Could not open the app-export location picker: ${failure.message ?: "Unknown error"}"
                        val token = launchedToken
                        // Same tombstone as the record token: launch
                        // failure and orphan reconcile show once.
                        val already = PendingExpiredNoticeStore(context)
                            .hasReportedNotice(
                                PendingExpiredNoticeStore.KEY_INSTALLED_EXPORT,
                                token, report
                            )
                        val noticeSaved = PendingExpiredNoticeStore(context)
                            .appendNoticeOnce(
                                PendingExpiredNoticeStore.KEY_INSTALLED_EXPORT,
                                token, report
                            )
                        val clearNote = when {
                            token == null -> null
                            !noticeSaved ->
                                "This outcome could not be saved, so the saved app-export record was kept and will be reported again when this screen is reopened."
                            else -> clearPendingNote(token)
                        }
                        val segmentsSaved = persistAndShowInstalledNotice(
                            listOfNotNull(
                                report.takeIf { noticeSaved && !already },
                                clearNote
                            ),
                            joinGalleryMessages(
                                if (already) null else report, clearNote
                            ),
                            token?.let { it + ":clear" }
                        )
                        if (token != null && noticeSaved && segmentsSaved) {
                            activity?.commitFinishExternalPicker(
                                "installed-app-export", token
                            )
                            PendingPickerLaunchEvidenceStore(context)
                                .clearIfToken("installed-app-export", token)
                            if (exportPickerToken == token) exportPickerToken = null
                        }
                    }
                },
                enabled = selectedPackages.isNotEmpty() && !exporting,
                modifier = Modifier.fillMaxWidth()
            ) {
                if (exporting) CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                else Text("Export Selected Apps")
            }
            status?.let { Text(it, color = Color(0xFF5B6B82), fontSize = 11.sp, modifier = Modifier.padding(top = 6.dp)) }
        }
        LazyColumn(modifier = Modifier.weight(1f).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            items(apps, key = { it.packageName }) { app ->
                Row(
                    Modifier.fillMaxWidth().clickable(enabled = !exporting) {
                        updateSelection(if (app.packageName in selectedPackages) selectedPackages - app.packageName
                        else selectedPackages + app.packageName)
                    }.padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Checkbox(
                        checked = app.packageName in selectedPackages,
                        onCheckedChange = { checked ->
                            updateSelection(if (checked) selectedPackages + app.packageName else selectedPackages - app.packageName)
                        },
                        enabled = !exporting
                    )
                    Column(Modifier.weight(1f)) {
                        Text(app.label, color = Color(0xFF17243A), fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(app.packageName, color = Color(0xFF5B6B82), fontSize = 10.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text("Version ${app.packageInfo.versionName ?: "Unknown"}", color = Color(0xFF5B6B82), fontSize = 10.sp)
                    }
                }
            }
        }
    }
}

@Composable
internal fun VaultInstalledAppsImportPickerContent(
    targetFolder: String,
    onSelected: (List<Uri>) -> Unit
) {
    val context = LocalContext.current
    val packageManager = context.packageManager
    val scope = rememberCoroutineScope()
    val apps = remember(context) {
        val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        packageManager.queryIntentActivities(launcherIntent, PackageManager.MATCH_ALL)
            .mapNotNull { it.activityInfo?.applicationInfo }
            .distinctBy { it.packageName }
            .mapNotNull { info ->
                runCatching {
                    val packageInfo = if (Build.VERSION.SDK_INT >= 33) {
                        packageManager.getPackageInfo(info.packageName, PackageManager.PackageInfoFlags.of(0))
                    } else {
                        @Suppress("DEPRECATION")
                        packageManager.getPackageInfo(info.packageName, 0)
                    }
                    ExportableInstalledApp(info.packageName, packageManager.getApplicationLabel(info).toString(), info, packageInfo)
                }.getOrNull()
            }.sortedBy { it.label.lowercase() }
    }
    var selectedPackages by remember { mutableStateOf<Set<String>>(emptySet()) }
    var exporting by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf<String?>(null) }
    Column(Modifier.fillMaxSize().padding(12.dp)) {
        Text("Select installed apps to add directly to Vault $targetFolder.", fontWeight = FontWeight.SemiBold, color = Color(0xFF17243A))
        Text("Only apps visible through Android launcher queries are listed. APKs, split APKs and version metadata are included; private app data, accounts and credentials are not accessible.", fontSize = 12.sp, color = Color(0xFF667085), modifier = Modifier.padding(top = 4.dp, bottom = 8.dp))
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("${selectedPackages.size} of ${apps.size} selected", modifier = Modifier.weight(1f), color = Color(0xFF667085))
            TextButton(enabled = !exporting, onClick = { selectedPackages = if (selectedPackages.size == apps.size) emptySet() else apps.map { it.packageName }.toSet() }) { Text(if (selectedPackages.size == apps.size) "Clear all" else "Select all") }
        }
        if (apps.isEmpty()) {
            Text("No launcher-visible installed apps were found.", color = Color(0xFF667085), modifier = Modifier.padding(vertical = 16.dp))
        } else {
            LazyColumn(Modifier.weight(1f)) {
                items(apps, key = { it.packageName }) { app ->
                    Row(Modifier.fillMaxWidth().clickable(enabled = !exporting) { selectedPackages = if (app.packageName in selectedPackages) selectedPackages - app.packageName else selectedPackages + app.packageName }.padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = app.packageName in selectedPackages, enabled = !exporting, onCheckedChange = { checked -> selectedPackages = if (checked) selectedPackages + app.packageName else selectedPackages - app.packageName })
                        Column(Modifier.weight(1f)) {
                            Text(app.label, color = Color(0xFF17243A), maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(app.packageName, color = Color(0xFF667085), fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        }
        status?.let { Text(it, color = Color(0xFFB42318), fontSize = 12.sp, modifier = Modifier.padding(vertical = 6.dp)) }
        Button(
            enabled = selectedPackages.isNotEmpty() && !exporting,
            modifier = Modifier.fillMaxWidth(),
            onClick = {
                val selected = apps.filter { it.packageName in selectedPackages }
                exporting = true
                status = null
                scope.launch {
                    val result = runCatching {
                        withContext(Dispatchers.IO) {
                            val archive = File.createTempFile("habib-vault-apps-", ".zip", context.cacheDir)
                            try {
                                ZipOutputStream(archive.outputStream().buffered()).use { zip ->
                                    val metadata = JSONArray()
                                    selected.forEach { app ->
                                        val versionCode = if (Build.VERSION.SDK_INT >= 28) app.packageInfo.longVersionCode else { @Suppress("DEPRECATION") app.packageInfo.versionCode.toLong() }
                                        metadata.put(JSONObject().apply { put("label", app.label); put("packageName", app.packageName); put("versionName", app.packageInfo.versionName ?: ""); put("versionCode", versionCode) })
                                        val baseApk = File(app.applicationInfo.sourceDir)
                                        check(baseApk.isFile && baseApk.canRead()) { "The base APK for ${app.label} is not readable." }
                                        zip.putNextEntry(ZipEntry("apps/${app.packageName}/base.apk"))
                                        baseApk.inputStream().use { it.copyTo(zip) }
                                        zip.closeEntry()
                                        app.applicationInfo.splitSourceDirs.orEmpty().forEachIndexed { index, splitPath ->
                                            val splitApk = File(splitPath)
                                            check(splitApk.isFile && splitApk.canRead()) { "Split APK ${splitApk.name} for ${app.label} is missing or unreadable." }
                                            zip.putNextEntry(ZipEntry("apps/${app.packageName}/split-$index.apk"))
                                            splitApk.inputStream().use { it.copyTo(zip) }
                                            zip.closeEntry()
                                        }
                                    }
                                    zip.putNextEntry(ZipEntry("metadata.json"))
                                    zip.write(metadata.toString(2).toByteArray(Charsets.UTF_8))
                                    zip.closeEntry()
                                }
                                check(archive.isFile && archive.length() > 0L) { "The app backup archive is empty." }
                                archive
                            } catch (failure: Exception) {
                                archive.delete()
                                throw failure
                            }
                        }
                    }
                    exporting = false
                    result.onSuccess { archive -> onSelected(listOf(Uri.fromFile(archive))) }
                        .onFailure { status = it.message ?: "Could not prepare the selected app backup." }
                }
            }
        ) {
            if (exporting) CircularProgressIndicator(Modifier.size(18.dp)) else Text("Encrypt and add ${selectedPackages.size} app(s) to Vault")
        }
    }
}
