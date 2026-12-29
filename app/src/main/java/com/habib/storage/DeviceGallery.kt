package com.habib.storage

import android.Manifest
import android.app.Activity
import android.content.ContentValues
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.ActivityNotFoundException
import android.provider.DocumentsContract
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.os.Bundle
import android.provider.MediaStore
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.items as gridItems
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Collections
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.VideoLibrary
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import coil.ImageLoader
import coil.decode.VideoFrameDecoder
import coil.request.ImageRequest
import coil.request.videoFrameMillis
import androidx.core.content.ContextCompat
import android.widget.MediaController
import android.widget.VideoView
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class DeviceMediaItem(
    val id: Long,
    val uri: Uri,
    val name: String,
    val album: String,
    val sizeBytes: Long,
    val dateAdded: Long,
    val isVideo: Boolean,
    val isAudio: Boolean = false,
    val isTrashed: Boolean = false,
    val durationMs: Long? = null
) {
    val mediaKey: String get() = "${if (isVideo) "video" else if (isAudio) "audio" else "image"}-$id"
}

internal object VaultFolderImportPolicy {
    private val imageExtensions = setOf("jpg", "jpeg", "png", "gif", "webp", "bmp", "heic", "heif", "avif")
    private val videoExtensions = setOf("mp4", "mkv", "mov", "webm", "3gp", "m4v", "avi")
    private val audioExtensions = setOf("mp3", "m4a", "aac", "wav", "ogg", "flac", "opus", "amr")
    private fun extension(name: String): String = name.substringAfterLast('.', "").lowercase(java.util.Locale.ROOT)
    fun root(folder: String?): String = folder?.substringBefore('/')?.takeIf { it.isNotBlank() }.orEmpty()
    fun initialTab(folder: String?): String = when (root(folder)) {
        "Pictures" -> "Photos"
        "Videos" -> "Videos"
        "Audio" -> "Audio"
        "Files" -> "Files"
        "Apps" -> "Apps"
        else -> "Photos"
    }
    fun availableTabs(folder: String?): List<String> = when (root(folder)) {
        "Pictures" -> listOf("Photos", "Albums")
        "Videos" -> listOf("Videos", "Albums")
        "Audio" -> listOf("Audio", "Albums")
        "Files" -> listOf("Files")
        "Apps" -> listOf("Apps")
        else -> listOf("Photos", "Videos", "Audio", "Albums")
    }
    fun allowsGalleryItem(isVideo: Boolean, isAudio: Boolean, folder: String?): Boolean =
        when (root(folder)) {
            "Pictures" -> !isVideo && !isAudio
            "Videos" -> isVideo && !isAudio
            "Audio" -> isAudio
            "Files", "Apps" -> false
            else -> true
        }
    fun validate(folder: String, displayName: String, mimeType: String?): String? {
        val root = root(folder)
        val mime = mimeType?.substringBefore(';')?.trim()?.lowercase(java.util.Locale.ROOT).orEmpty()
        val ext = extension(displayName)
        val genericMime = mime.isBlank() || mime == "application/octet-stream" || mime == "binary/octet-stream"
        val valid = when (root) {
            "Pictures" -> mime.startsWith("image/") || (genericMime && ext in imageExtensions)
            "Videos" -> mime.startsWith("video/") || (genericMime && ext in videoExtensions)
            "Audio" -> mime.startsWith("audio/") || (genericMime && ext in audioExtensions)
            "Apps" -> mime == "application/vnd.android.package-archive" || mime == "application/zip" || mime == "application/x-zip-compressed" || (genericMime && (ext == "apk" || ext == "zip"))
            "Files" -> true
            else -> true
        }
        if (valid) return null
        return when (root) {
            "Pictures" -> "Only image files can be added to this Pictures folder."
            "Videos" -> "Only video files can be added to this Videos folder."
            "Audio" -> "Only audio files can be added to this Audio folder."
            "Apps" -> "Only APK files or app-backup ZIP files can be added to this Apps folder."
            "Files" -> "This file type is not supported in the Vault Files folder."
            else -> "This file cannot be added to the selected Vault folder."
        }
    }
}

internal fun shouldIncludeInGalleryAlbum(isVideo: Boolean, isAudio: Boolean, targetFolder: String?): Boolean =
    if (targetFolder == null) !isAudio else VaultFolderImportPolicy.allowsGalleryItem(isVideo, isAudio, targetFolder)

internal fun galleryAlbumDisplayName(albumName: String, targetFolder: String?): String =
    if (targetFolder?.substringBefore('/') == "Audio") "Audio · $albumName" else albumName

internal fun filterVaultGalleryMedia(
    items: List<DeviceMediaItem>,
    targetFolder: String?
): List<DeviceMediaItem> = items.filter {
    VaultFolderImportPolicy.allowsGalleryItem(it.isVideo, it.isAudio, targetFolder)
}

internal fun vaultImportRequiresMediaPermission(
    vaultImportMode: Boolean,
    targetFolder: String?
): Boolean = !(vaultImportMode &&
    VaultFolderImportPolicy.root(targetFolder) in setOf("Files", "Apps"))

internal fun gallerySelectAllCandidates(
    selectionCandidates: List<DeviceMediaItem>,
    vaultImportSelectionCandidates: List<DeviceMediaItem>,
    vaultImportMode: Boolean,
    targetFolder: String?
): List<DeviceMediaItem> = if (vaultImportMode) {
    filterVaultGalleryMedia(vaultImportSelectionCandidates, targetFolder)
} else {
    filterVaultGalleryMedia(selectionCandidates, targetFolder)
}

internal fun galleryAlbumMediaForTarget(
    items: List<DeviceMediaItem>,
    targetFolder: String?
): List<DeviceMediaItem> = if (targetFolder == null) items.filter { !it.isAudio }
    else filterVaultGalleryMedia(items, targetFolder)
private fun GalleryPendingOperation.toDeviceMediaItem(): DeviceMediaItem = DeviceMediaItem(
    id = mediaId,
    uri = mediaUri,
    name = mediaName,
    album = album,
    sizeBytes = sizeBytes,
    dateAdded = dateAdded,
    isVideo = isVideo,
    isAudio = isAudio,
    isTrashed = isTrashed,
    durationMs = durationMs
)

private fun DeviceMediaItem.toPendingOperation(
    operation: String,
    token: String,
    startedAt: Long,
    screenOffGeneration: Int,
    action: String? = null,
    newName: String? = null
): GalleryPendingOperation = GalleryPendingOperation(
    operation = operation,
    token = token,
    startedAtElapsedRealtime = startedAt,
    screenOffGeneration = screenOffGeneration,
    mediaUri = uri,
    mediaId = id,
    mediaName = name,
    album = album,
    sizeBytes = sizeBytes,
    dateAdded = dateAdded,
    isVideo = isVideo,
    isAudio = isAudio,
    isTrashed = isTrashed,
    durationMs = durationMs,
    action = action,
    newName = newName
)


internal data class GalleryConsentRequest(val uris: List<Uri>, val action: String, val token: String? = null)

internal class GalleryPendingConsentStore(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences(
        "device_gallery_pending_consent_v1", Context.MODE_PRIVATE
    )

    fun save(uris: List<Uri>, action: String, token: String): Unit = synchronized(LOCK) {
        require(action in setOf("trash", "folder_move", "restore", "permanent", "vault_move"))
        require(token.isNotBlank())
        // Backstop: the single consent slot must never silently overwrite a
        // previous (valid or corrupt) request. Launch guards report and
        // clear it first; anything reaching here unguarded fails closed.
        val existing = read()
        check(
            (existing == null && !hasCorruptRecord()) ||
                (existing?.token == token && existing.action == action)
        ) {
            "A previous Gallery permission request is still pending and was not overwritten."
        }
        val payload = org.json.JSONObject().apply {
            put("action", action)
            put("token", token)
            put("uris", org.json.JSONArray().apply { uris.map(Uri::toString).distinct().forEach { put(it) } })
        }
        check(preferences.edit().putString("pending_consent", payload.toString()).commit()) {
            "Could not preserve the pending Android Gallery consent result."
        }
    }

    fun read(): GalleryConsentRequest? {
        val encoded = preferences.getString("pending_consent", null) ?: return null
        val payload = runCatching { org.json.JSONObject(encoded) }.getOrNull() ?: return null
        val action = payload.optString("action")
        if (action !in setOf("trash", "folder_move", "restore", "permanent", "vault_move")) return null
        val values = payload.optJSONArray("uris") ?: return null
        val uris = runCatching {
            buildList {
                for (index in 0 until values.length()) add(Uri.parse(values.getString(index)))
            }
        }.getOrNull() ?: return null
        if (uris.isEmpty()) return null
        // Legacy consent records predate token: migrate with a stable
        // legacy token so they are verified/reported, not discarded
        // as corrupt with their action/URIs lost.
        val token = payload.optString("token").takeIf { it.isNotBlank() }
            ?: LEGACY_CONSENT_TOKEN
        return GalleryConsentRequest(uris, action, token)
    }

    fun tryClaimReconcile(token: String): Boolean =
        PendingReconcileClaims.tryClaim("gallery-consent", token)

    fun releaseReconcileClaim(token: String) =
        PendingReconcileClaims.release("gallery-consent", token)

    fun hasCorruptRecord(): Boolean =
        preferences.getString("pending_consent", null) != null && read() == null

    fun clearCorruptRecord(): Boolean = synchronized(LOCK) {
        if (!hasCorruptRecord()) false
        else preferences.edit().remove("pending_consent").commit()
    }

    /** Clear only the request that owns [expectedToken]; never another operation's. */
    fun clear(expectedToken: String?): Boolean = synchronized(LOCK) {
        if (expectedToken.isNullOrBlank()) {
            false
        } else if (read()?.token != expectedToken) {
            false
        } else {
            // A failed clear must not crash the callback; callers check the
            // result, report it, and orphan reconciliation retries on entry.
            preferences.edit().remove("pending_consent").commit()
        }
    }

    companion object {
        // Process-wide: instances are created per call site.
        private val LOCK = Any()
        internal const val LEGACY_CONSENT_TOKEN = "legacy-gallery-consent"
    }
}

private const val GALLERY_PENDING_CONSENT_PREFS = "device_gallery_pending_consent_v1"
private const val GALLERY_DIALOG_STARTED_AT = "dialog_started_at"
private const val GALLERY_DIALOG_SCREEN_OFF = "dialog_screen_off"

internal enum class GalleryConsentFileState { MISSING, ACTIVE, TRASHED, UNKNOWN }

internal fun galleryConsentFileState(cursor: android.database.Cursor?): GalleryConsentFileState {
    if (cursor == null) return GalleryConsentFileState.UNKNOWN
    return cursor.use {
        if (!it.moveToFirst()) {
            GalleryConsentFileState.MISSING
        } else {
            val trashedColumn = it.getColumnIndex(MediaStore.MediaColumns.IS_TRASHED)
            if (trashedColumn < 0) GalleryConsentFileState.UNKNOWN
            else if (it.getInt(trashedColumn) != 0) GalleryConsentFileState.TRASHED
            else GalleryConsentFileState.ACTIVE
        }
    }
}

internal fun galleryConsentActionConfirmed(
    action: String,
    state: GalleryConsentFileState
): Boolean? = when (action) {
    "trash" -> state == GalleryConsentFileState.TRASHED
    // folder_move succeeds when the original left Gallery either way:
    // trashed by the consent dialog or already gone entirely.
    "folder_move" -> state == GalleryConsentFileState.TRASHED ||
        state == GalleryConsentFileState.MISSING
    "restore" -> state == GalleryConsentFileState.ACTIVE
    "permanent", "vault_move" -> state == GalleryConsentFileState.MISSING
    else -> null
}

/** Query every uri, keeping uri/state pairing (never parallel lists). */
internal fun queryGalleryConsentStates(
    context: Context,
    uris: List<Uri>
): Map<Uri, GalleryConsentFileState> = uris.distinct().associateWith { uri ->
    runCatching {
        val queryArgs = Bundle().apply {
            putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_INCLUDE)
        }
        galleryConsentFileState(
            context.contentResolver.query(
                uri,
                arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.IS_TRASHED),
                queryArgs,
                null
            )
        )
    }.getOrDefault(GalleryConsentFileState.UNKNOWN)
}

/**
 * Truthful per-state counts. UNKNOWN is always "could not be checked",
 * never "remain" and never confirmed; folder_move counts MISSING as a
 * successful removal, permanent/vault_move confirm only MISSING.
 */
internal fun galleryConsentOutcomeMessage(
    action: String?,
    states: Collection<GalleryConsentFileState>
): String {
    val active = states.count { it == GalleryConsentFileState.ACTIVE }
    val trashed = states.count { it == GalleryConsentFileState.TRASHED }
    val missing = states.count { it == GalleryConsentFileState.MISSING }
    val unknown = states.count { it == GalleryConsentFileState.UNKNOWN }
    val confirmed = states.count { galleryConsentActionConfirmed(action.orEmpty(), it) == true }
    val breakdown = "$active still present outside Recycle Bin, $trashed in Recycle Bin, " +
        "$missing no longer exist, and $unknown could not be checked"
    return when (action) {
        "restore" -> "$confirmed file(s) confirmed restored; $breakdown."
        "trash" -> "$confirmed file(s) confirmed in Recycle Bin; $breakdown."
        "folder_move" -> "$confirmed original file(s) confirmed removed after the destination " +
            "copy (in Recycle Bin or no longer existing); $breakdown. " +
            "Any completed destination copy was retained."
        "permanent" -> "$confirmed file(s) confirmed permanently removed; $breakdown. " +
            "Files that could not be checked are not confirmed removed."
        "vault_move" -> "$confirmed original file(s) confirmed removed after the Vault copy; " +
            "$breakdown. Files that could not be checked are not confirmed removed."
        else -> "File states were checked: $breakdown. No further action was taken."
    }
}

internal enum class GalleryConsentLaunchDecision {
    PROCEED, BLOCK_CORRUPT, BLOCK_PENDING, BLOCK_ORPHAN_REPORT
}

/**
 * After any async guard, a picker/consent launch may proceed only if
 * the app is still live-unlocked at launch time; a lock that engaged
 * during the guard cancels the launch (records stay untouched).
 */
internal fun galleryLaunchAllowedAfterAsyncGuard(isLiveAppLocked: Boolean): Boolean =
    !isLiveAppLocked

/** A launch may proceed only with an empty consent slot. */
internal fun galleryConsentLaunchDecision(
    hasCorruptRecord: Boolean,
    hasValidRecord: Boolean,
    slotAlive: Boolean
): GalleryConsentLaunchDecision = when {
    hasCorruptRecord -> GalleryConsentLaunchDecision.BLOCK_CORRUPT
    hasValidRecord && slotAlive -> GalleryConsentLaunchDecision.BLOCK_PENDING
    hasValidRecord -> GalleryConsentLaunchDecision.BLOCK_ORPHAN_REPORT
    else -> GalleryConsentLaunchDecision.PROCEED
}

/** Note for a corrupt record found after the stale check; null when absent. */
internal fun galleryCorruptRecordNote(
    label: String,
    hasCorruptRecord: Boolean,
    cleared: Boolean
): String? = if (!hasCorruptRecord) null else corruptRecordReport(
    "A previous $label could not be verified; check the file(s) before retrying.",
    cleared,
    clearedTail = "It was discarded. Gallery was refreshed.",
    unclearedTail = "It could not be discarded. Restart the app, then try again."
)

internal fun joinGalleryMessages(vararg messages: String?): String =
    messages.mapNotNull { it?.takeIf(String::isNotBlank) }.distinct().joinToString(" ")

internal enum class GalleryExpiryCause { SCREEN_OFF, TIMEOUT, PROCESS_DEATH, UNKNOWN }

/** Full orphan report plus the exact notice segments persisted for it. */
internal data class GalleryOrphanReport(
    val full: String,
    val segments: List<String>,
    val noticeSaved: Boolean = true
)

/** Process-lifetime knowledge: distinguishes rotation from process death. */
internal object GalleryDeleteConfirmationProcessKnowledge {
    @Volatile var knownToken: String? = null
}

internal fun galleryExpiryCauseText(cause: GalleryExpiryCause): String = when (cause) {
    GalleryExpiryCause.SCREEN_OFF -> " after the phone screen was turned off"
    GalleryExpiryCause.TIMEOUT -> " after the ten-minute limit expired"
    GalleryExpiryCause.PROCESS_DEATH -> " because the app was restarted"
    // Neutral: "request expired or was interrupted" — never a guessed
    // screen-off/ten-minute cause without bound evidence.
    GalleryExpiryCause.UNKNOWN -> " or was interrupted"
}

internal enum class GalleryExecutingEntryDecision {
    WAIT_FOR_TOKEN, RECONCILE, SKIP_LIVE_PICKER
}

/**
 * Entry reconciliation for a pending operation: a live picker owns its
 * outcome; an executing operation in this process is waited for (never
 * skipped forever). Lease expiry while the writer is still alive is only
 * reported: the record is never freed or unmarked under a live writer,
 * which would open a duplicate-operation race. Release happens when the
 * writer finishes (record cleared / token inactive / copy-done phase).
 */
internal fun galleryExecutingEntryDecision(
    phase: String,
    tokenActive: Boolean,
    slotCurrent: Boolean,
    expired: Boolean
): GalleryExecutingEntryDecision = when {
    phase == GalleryPendingOperation.PHASE_EXECUTING && tokenActive ->
        GalleryExecutingEntryDecision.WAIT_FOR_TOKEN
    slotCurrent && !expired &&
        phase == GalleryPendingOperation.PHASE_AWAITING_CALLBACK ->
        GalleryExecutingEntryDecision.SKIP_LIVE_PICKER
    else -> GalleryExecutingEntryDecision.RECONCILE
}

internal enum class GalleryCopyTargetOutcome { COMPLETE, PARTIAL, UNKNOWN, OVERSIZED }

/**
 * Size-verified destination state for an interrupted copy/move. Only a
 * confirmed non-empty target smaller than the expected size is PARTIAL
 * (safe to delete): a zero/unknown target size, an unknown expected size,
 * or a larger-than-expected target is never deleted on a guess, because
 * the provider may not have flushed/reported the real size yet.
 */
internal fun galleryCopyTargetOutcome(
    expectedSizeBytes: Long,
    targetSizeBytes: Long?
): GalleryCopyTargetOutcome {
    if (targetSizeBytes == null || expectedSizeBytes <= 0L || targetSizeBytes <= 0L) {
        return GalleryCopyTargetOutcome.UNKNOWN
    }
    return when {
        targetSizeBytes == expectedSizeBytes -> GalleryCopyTargetOutcome.COMPLETE
        targetSizeBytes < expectedSizeBytes -> GalleryCopyTargetOutcome.PARTIAL
        else -> GalleryCopyTargetOutcome.OVERSIZED
    }
}

/**
 * Executing lease is measured from when execution started, not from when
 * the picker opened. Legacy records without an execution timestamp fall
 * back to the picker start for reporting only; a live writer is still
 * never freed at expiry.
 */
internal fun galleryExecutingLeaseExpired(
    executingStartedAtElapsedRealtime: Long,
    pickerStartedAtElapsedRealtime: Long,
    nowElapsedRealtime: Long
): Boolean = VaultSessionSecurityPolicy.hasPickerTimedOut(
    executingStartedAtElapsedRealtime.takeIf { it > 0L }
        ?: pickerStartedAtElapsedRealtime,
    nowElapsedRealtime
)

internal fun galleryRenameCallbackMayApply(
    pendingOperation: GalleryPendingOperation?,
    callbackToken: String?,
    resultCode: Int,
    expired: Boolean
): Boolean = !expired &&
    resultCode == Activity.RESULT_OK &&
    pendingOperation?.let {
        it.operation == "rename" &&
            !callbackToken.isNullOrBlank() &&
            it.token == callbackToken &&
            !it.newName.isNullOrBlank()
    } == true

internal fun galleryMediaPermissionResultMessage(
    expired: Boolean,
    screenOff: Boolean,
    hasAnyMediaAccess: Boolean,
    hasFullMediaAccess: Boolean,
    processDeath: Boolean = false
): String = when {
    expired && hasFullMediaAccess ->
        "Android granted full Device Gallery media access after the request expired${if (processDeath) " because the app was restarted" else if (screenOff) " and the phone screen was turned off" else ""}. The expired action was not resumed; Gallery was refreshed. You can continue with the granted access."
    expired && hasAnyMediaAccess ->
        "Android granted limited Device Gallery media access after the request expired${if (processDeath) " because the app was restarted" else if (screenOff) " and the phone screen was turned off" else ""}. The expired action was not resumed; Gallery was refreshed. You can continue with the available media."
    expired ->
        "The Device Gallery media-permission request expired${if (processDeath) " because the app was restarted" else if (screenOff) " after the phone screen was turned off" else ""}, and Android has not granted media access. Gallery was refreshed; request access again before continuing."
    hasFullMediaAccess ->
        "Android granted full Device Gallery media access. Gallery was refreshed."
    hasAnyMediaAccess ->
        "Android granted limited Device Gallery media access. Gallery was refreshed."
    else ->
        "Android did not grant Device Gallery media access. Your local media was not changed."
}

private fun formatGalleryDuration(durationMs: Long): String {
    val totalSeconds = (durationMs / 1000L).coerceAtLeast(0L)
    val minutes = totalSeconds / 60L
    val seconds = totalSeconds % 60L
    return "%d:%02d".format(java.util.Locale.ROOT, minutes, seconds)
}

@Composable
internal fun DeviceGalleryScreen(
    startInAlbums: Boolean = false,
    initialTab: String = "Photos",
    startInSelectionMode: Boolean = false,
    onBrowseStorage: (() -> Unit)? = null,
    isAppLocked: Boolean = false,
    onUploadSelected: ((List<Uri>) -> Unit)? = null,
    vaultImportTargetFolder: String? = null,
    vaultImportStartedAtElapsedRealtime: Long? = null,
    vaultImportScreenOffGenerationAtStart: Int? = null,
    onVaultImportSelected: ((List<Uri>, String) -> Unit)? = null,
    onCancelVaultImport: (() -> Unit)? = null,
    onCancelUploadSelection: (() -> Unit)? = null
) {
    val context = LocalContext.current
    val videoImageLoader = remember(context) {
        ImageLoader.Builder(context)
            .components { add(VideoFrameDecoder.Factory()) }
            .build()
    }
    var selectedTab by remember(startInAlbums, initialTab) { mutableStateOf(resolveGalleryInitialTab(startInAlbums, initialTab)) }
    var selectedAlbum by remember { mutableStateOf<String?>(null) }

    var previewItem by remember { mutableStateOf<DeviceMediaItem?>(null) }
    var previewItems by remember { mutableStateOf<List<DeviceMediaItem>>(emptyList()) }
    val vaultImportMode = vaultImportTargetFolder != null && onVaultImportSelected != null
    var selectionMode by remember(vaultImportMode, startInSelectionMode) {
        mutableStateOf(vaultImportMode || startInSelectionMode)
    }
    var selectedMediaKeys by remember { mutableStateOf<Set<String>>(emptySet()) }

    var showDeleteUnavailable by remember { mutableStateOf(false) }
    var pendingDeleteConfirmationTargets by remember { mutableStateOf<List<DeviceMediaItem>>(emptyList()) }
    var pendingDeleteConfirmationAction by remember { mutableStateOf<String?>(null) }
    var pendingRenameItem by remember { mutableStateOf<DeviceMediaItem?>(null) }
    var renameInput by remember { mutableStateOf("") }
    var renameError by remember { mutableStateOf<String?>(null) }
    var showRenameDialog by remember { mutableStateOf(false) }
    var pendingFolderItem by remember { mutableStateOf<DeviceMediaItem?>(null) }
    var pendingFolderAction by remember { mutableStateOf<String?>(null) }
    var galleryActionMessage by remember { mutableStateOf<String?>(null) }
    var hideInProgressUris by remember { mutableStateOf<Set<String>>(emptySet()) }
    val scope = rememberCoroutineScope()
    val vaultImportFactory = remember(context) { com.habib.storage.cloud.AndroidVaultImportServiceFactory(context) }

    // Gallery browsing time is part of the same Vault import deadline; do not wait
    // for the user to tap Add/Cancel before enforcing expiry.
    LaunchedEffect(vaultImportMode, vaultImportStartedAtElapsedRealtime, vaultImportScreenOffGenerationAtStart) {
        val startedAt = vaultImportStartedAtElapsedRealtime ?: 0L
        if (!vaultImportMode || startedAt <= 0L) return@LaunchedEffect
        val remaining = (
            startedAt + VaultSessionSecurityPolicy.PICKER_TIMEOUT_MILLIS -
                android.os.SystemClock.elapsedRealtime()
            ).coerceAtLeast(0L)
        kotlinx.coroutines.delay(remaining)
        val startGeneration = vaultImportScreenOffGenerationAtStart ?: 0
        val currentGeneration = (context as? MainActivity)?.vaultScreenOffSignal ?: startGeneration
        if (VaultSessionSecurityPolicy.shouldRejectPickerResult(
                startedAt,
                android.os.SystemClock.elapsedRealtime(),
                startGeneration,
                currentGeneration
            )
        ) {
            onCancelVaultImport?.invoke()
        }
    }
    var sortOrder by remember { mutableStateOf("Newest") }
    var searchQuery by remember { mutableStateOf("") }

    // A selection belongs only to the current Gallery location and search result.
    LaunchedEffect(selectedTab, searchQuery) {
        selectedMediaKeys = emptySet()
    }

    var searchExpanded by remember { mutableStateOf(false) }

    // Back follows the same layered navigation as Cloud Gallery: selection,
    // search, album, then the containing screen. Vault import keeps its
    // existing cancel behavior after leaving any open album.
    BackHandler(
        enabled = vaultImportMode ||
            (!vaultImportMode && (selectionMode || searchExpanded || searchQuery.isNotBlank() || selectedAlbum != null))
    ) {
        when {
            vaultImportMode && selectedAlbum != null -> {
                selectedAlbum = null
                selectionMode = true
            }
            vaultImportMode -> onCancelVaultImport?.invoke()
            selectionMode && onCancelUploadSelection != null -> onCancelUploadSelection.invoke()
            selectionMode -> {
                selectionMode = false
                selectedMediaKeys = emptySet()
            }
            searchExpanded || searchQuery.isNotBlank() -> {
                searchExpanded = false
                searchQuery = ""
                selectedMediaKeys = emptySet()
            }
            selectedAlbum != null -> {
                selectedAlbum = null
                selectedMediaKeys = emptySet()
            }
        }
    }

    var showGalleryMore by remember { mutableStateOf(false) }
    var dateFilter by remember { mutableStateOf("All time") }
    var refreshKey by remember { mutableIntStateOf(0) }
    val favoriteUris = remember(context, refreshKey) {
        context.getSharedPreferences("gallery_favorites", Context.MODE_PRIVATE)
            .all.filterValues { it == true }.keys
    }
    var pendingTrashTargets by remember { mutableStateOf<List<DeviceMediaItem>>(emptyList()) }
    var pendingTrashAction by remember { mutableStateOf<String?>(null) }
    var folderPickerStartedAt by remember { mutableStateOf(0L) }
    var folderPickerToken by rememberSaveable { mutableStateOf<String?>(null) }
    var galleryPermissionPickerToken by rememberSaveable { mutableStateOf<String?>(null) }
    var galleryTrashPickerToken by rememberSaveable { mutableStateOf<String?>(null) }
    var galleryRenamePickerToken by rememberSaveable { mutableStateOf<String?>(null) }
    var galleryVaultMovePickerToken by rememberSaveable { mutableStateOf<String?>(null) }
    var galleryConsentCallbackStale by remember { mutableStateOf(false) }
    var galleryLastExpiryCause by remember {
        mutableStateOf(GalleryExpiryCause.UNKNOWN)
    }
    var galleryDeleteConfirmationStartedAt by remember { mutableStateOf(0L) }
    var galleryDeleteConfirmationScreenOffAtStart by remember { mutableIntStateOf(0) }
    var galleryDeleteConfirmationToken by rememberSaveable { mutableStateOf<String?>(null) }
    // Async verification outlives this screen's disposal (App Lock).
    val galleryActivityTaskScope =
        (context as? MainActivity)?.lifecycleScope ?: scope
    var folderPickerScreenOffAtStart by remember {
        mutableIntStateOf((context as? MainActivity)?.vaultScreenOffSignal ?: 0)
    }
    val galleryConsentPrefs = remember(context) {
        context.getSharedPreferences(GALLERY_PENDING_CONSENT_PREFS, Context.MODE_PRIVATE)
    }
    var gallerySystemDialogStartedAt by remember(galleryConsentPrefs) {
        mutableStateOf(galleryConsentPrefs.getLong(GALLERY_DIALOG_STARTED_AT, 0L))
    }
    var gallerySystemDialogScreenOffAtStart by remember(galleryConsentPrefs) {
        mutableIntStateOf(galleryConsentPrefs.getInt(
            GALLERY_DIALOG_SCREEN_OFF,
            (context as? MainActivity)?.vaultScreenOffSignal ?: 0
        ))
    }
    /**
     * Begin one named Gallery system dialog. Returns its launch token, or null
     * when the dialog must not open (no MainActivity, or a previous picker
     * still owns the slot). A failed begin touches no pending state, token
     * variable or deadline evidence belonging to the previous operation.
     */
    fun beginGallerySystemDialog(pickerKind: String): String? {
        val activity = context as? MainActivity ?: return null
        val token = runCatching { activity.beginExternalPicker(pickerKind) }.getOrNull()
            ?: return null
        gallerySystemDialogStartedAt = if (vaultImportMode) {
            vaultImportStartedAtElapsedRealtime?.takeIf { it > 0L }
                ?: android.os.SystemClock.elapsedRealtime()
        } else android.os.SystemClock.elapsedRealtime()
        gallerySystemDialogScreenOffAtStart = if (vaultImportMode) {
            vaultImportScreenOffGenerationAtStart
                ?: activity.vaultScreenOffSignal
        } else activity.vaultScreenOffSignal
        galleryConsentPrefs.edit()
            .putLong("${GALLERY_DIALOG_STARTED_AT}_$pickerKind", gallerySystemDialogStartedAt)
            .putInt("${GALLERY_DIALOG_SCREEN_OFF}_$pickerKind", gallerySystemDialogScreenOffAtStart)
            .commit()
        when (pickerKind) {
            "device-gallery-permission" -> galleryPermissionPickerToken = token
            "device-gallery-trash" -> galleryTrashPickerToken = token
            "device-gallery-rename" -> galleryRenamePickerToken = token
            "device-gallery-vault-move" -> galleryVaultMovePickerToken = token
        }
        return token
    }

    /**
     * Peek a Gallery system dialog WITHOUT clearing its session or
     * deadline evidence: the caller persists its outcome notice first,
     * then [commitGallerySystemDialog]. Cause is proof-based: TIMEOUT
     * only from token-bound startedAt evidence past the limit.
     */
    fun peekGallerySystemDialog(pickerKind: String, pickerToken: String?): Boolean {
        val activity = context as? MainActivity
        if (activity == null ||
            !activity.isExternalPickerTokenCurrent(pickerKind, pickerToken)
        ) {
            galleryConsentCallbackStale = true
            return true
        }
        val startedAt = galleryConsentPrefs.getLong(
            "${GALLERY_DIALOG_STARTED_AT}_$pickerKind", 0L
        ).takeIf { it > 0L } ?: gallerySystemDialogStartedAt
        val screenOffAtStart = galleryConsentPrefs.getInt(
            "${GALLERY_DIALOG_SCREEN_OFF}_$pickerKind",
            gallerySystemDialogScreenOffAtStart
        )
        val peek = activity.peekExternalPickerExpiry(pickerKind, pickerToken)
        val processDeath = activity.externalPickerRestoredAfterProcessDeath(
            pickerKind, pickerToken
        )
        val screenOff = screenOffAtStart != activity.vaultScreenOffSignal
        galleryLastExpiryCause = when {
            processDeath -> GalleryExpiryCause.PROCESS_DEATH
            screenOff -> GalleryExpiryCause.SCREEN_OFF
            VaultSessionSecurityPolicy.hasPickerTimedOut(
                startedAt, android.os.SystemClock.elapsedRealtime()
            ) || peek.cause == PickerExpiryCause.TIMEOUT ->
                GalleryExpiryCause.TIMEOUT
            peek.expired -> GalleryExpiryCause.UNKNOWN
            else -> GalleryExpiryCause.UNKNOWN
        }
        return peek.expired || VaultSessionSecurityPolicy.shouldRejectPickerResult(
            startedAt,
            android.os.SystemClock.elapsedRealtime(),
            screenOffAtStart,
            activity.vaultScreenOffSignal
        )
    }

    /**
     * Commit ONLY after the outcome notice is persisted: when
     * [noticeSaved] is false the session, evidence and token are all
     * kept so orphan reconciliation can report the outcome again.
     */
    fun commitGallerySystemDialog(
        pickerKind: String,
        pickerToken: String?,
        noticeSaved: Boolean
    ) {
        if (!noticeSaved) return
        val activity = context as? MainActivity ?: return
        if (!activity.commitFinishExternalPicker(pickerKind, pickerToken)) return
        gallerySystemDialogStartedAt = 0L
        galleryConsentPrefs.edit()
            .remove("${GALLERY_DIALOG_STARTED_AT}_$pickerKind")
            .remove("${GALLERY_DIALOG_SCREEN_OFF}_$pickerKind")
            .commit()
        PendingPickerLaunchEvidenceStore(context).clearIfToken(pickerKind, pickerToken)
        when (pickerKind) {
            "device-gallery-permission" -> galleryPermissionPickerToken = null
            "device-gallery-trash" -> galleryTrashPickerToken = null
            "device-gallery-rename" -> galleryRenamePickerToken = null
            "device-gallery-vault-move" -> galleryVaultMovePickerToken = null
            "device-gallery-folder" -> folderPickerToken = null
        }
    }

    /** Cleanup-only wrapper (notice already persisted by caller). */
    fun finishGallerySystemDialog(
        pickerKind: String,
        pickerToken: String?,
        noticeSaved: Boolean
    ): Boolean {
        val expired = peekGallerySystemDialog(pickerKind, pickerToken)
        if (!galleryConsentCallbackStale) {
            commitGallerySystemDialog(pickerKind, pickerToken, noticeSaved)
        }
        return expired
    }

    /** Live App Lock state at completion time, never a captured flag. */
    fun isLiveAppLocked(): Boolean =
        (context as? MainActivity)?.isAppUnlockedLive != true

    /** Append an expired/orphan Gallery report before its record clears. */
    fun appendGalleryExpiredNotice(report: String): Boolean =
        PendingExpiredNoticeStore(context).appendNotice(
            PendingExpiredNoticeStore.KEY_GALLERY, report
        )

    fun appendGalleryExpiredNoticeOnce(report: String, token: String?): Boolean =
        PendingExpiredNoticeStore(context).appendNoticeOnce(
            PendingExpiredNoticeStore.KEY_GALLERY, token, report
        )

    fun galleryNoticeAlreadyReported(
        token: String?,
        report: String? = null
    ): Boolean = if (report != null) {
        PendingExpiredNoticeStore(context).hasReportedNotice(
            PendingExpiredNoticeStore.KEY_GALLERY, token, report
        )
    } else {
        PendingExpiredNoticeStore(context).hasReportedToken(
            PendingExpiredNoticeStore.KEY_GALLERY, token
        )
    }

    /**
     * Persist extra (clear/corrupt/mismatch) segments BEFORE any
     * record/session/UI-state clear that depends on them. Returns
     * (allSaved, displayReport with already-reported extras removed,
     * alreadyReportedSegments). Callers that pre-persist pass the
     * already set to [showGalleryExpiredNotice], so a segment saved
     * by the pre-persist itself is still displayed once, while a
     * genuinely already-reported segment is never shown twice.
     * Token-less extras use their content tombstone.
     */
    fun persistGalleryExtraSegments(
        displayReport: String,
        segments: List<String>,
        extraToken: String?,
        alreadyReported: Boolean
    ): Triple<Boolean, String, Set<String>> {
        val store = PendingExpiredNoticeStore(context)
        var display = displayReport
        val alreadySegments = mutableSetOf<String>()
        val allSaved = segments.all { segment ->
            val segmentToken = extraToken?.let {
                noticeSegmentToken(it, segment)
            }
            when {
                store.hasReportedNotice(
                    PendingExpiredNoticeStore.KEY_GALLERY,
                    segmentToken, segment
                ) -> {
                    alreadySegments += segment
                    display = removeNoticeSegmentText(display, segment)
                        ?: display
                    true
                }
                alreadyReported && extraToken == null -> {
                    alreadySegments += segment
                    display = removeNoticeSegmentText(display, segment)
                        ?: display
                    true
                }
                else -> appendGalleryExpiredNoticeOnce(segment, segmentToken)
            }
        }
        return Triple(allSaved, display, alreadySegments)
    }

    /**
     * Show a persisted Gallery report exactly once: while App Lock is
     * engaged it stays saved for entry after unlock; otherwise it is
     * consumed atomically and joined into the current message.
     */
    fun showGalleryExpiredNotice(
        report: String,
        noticeSaved: Boolean,
        appendedSegment: String = report,
        extraSegment: String? = null,
        alreadyReported: Boolean = false,
        extraSegments: List<String> = emptyList(),
        extraToken: String? = null,
        preReportedExtraSegments: Set<String>? = null
    ) {
        // Extra (clear-failure/corrupt) segments are persisted too, so a
        // locked completion keeps the whole report for entry. Each is a
        // separate segment — never embedded in the report text. With a
        // token each extra gets its own tombstone, so an already-
        // reported extra is never plain re-appended (resurrected after
        // it was consumed) and never displayed twice; without a token
        // an already-reported outcome's extras are not re-appended.
        val allExtra = listOfNotNull(extraSegment) + extraSegments
        val store = PendingExpiredNoticeStore(context)
        val (extraSaved, displayReport, alreadyExtraSegments) =
            if (preReportedExtraSegments == null) {
                persistGalleryExtraSegments(
                    report, allExtra, extraToken, alreadyReported
                )
            } else {
                // Segments were pre-persisted before record clear:
                // strip only those already reported BEFORE that
                // pre-persist, display the newly saved ones once.
                var display = report
                preReportedExtraSegments.forEach { segment ->
                    display = removeNoticeSegmentText(display, segment)
                        ?: display
                }
                val saved = allExtra.all { segment ->
                    segment in preReportedExtraSegments ||
                        appendGalleryExpiredNoticeOnce(
                            segment,
                            extraToken?.let { noticeSegmentToken(it, segment) }
                        )
                }
                Triple(saved, display, preReportedExtraSegments)
            }
        if (isLiveAppLocked() && noticeSaved && extraSaved) return
        // Assign (show) first; only then remove exactly the segments
        // that were appended. Locked/disposed keeps the saved notice.
        galleryActionMessage = joinGalleryMessages(
            galleryActionMessage, displayReport,
            if (!noticeSaved || !extraSaved) {
                "This outcome could not be saved to show again after unlock."
            } else null
        )
        if (!isLiveAppLocked()) {
            // Display-remove keeps the shown notice durable until
            // acknowledged (normal leave) or re-appended (lock/dispose).
            if (noticeSaved && !alreadyReported) {
                store.removeNoticeForDisplay(
                    PendingExpiredNoticeStore.KEY_GALLERY, appendedSegment
                )
            }
            if (extraSaved) {
                // Absent segments are not inserted into shown, so an
                // already-consumed extra cannot be resurrected here;
                // already-reported extras are not display-removed
                // unseen either.
                allExtra.filterNot { it in alreadyExtraSegments }
                    .forEach { segment ->
                    store.removeNoticeForDisplay(
                        PendingExpiredNoticeStore.KEY_GALLERY, segment
                    )
                }
            }
        }
    }

    /**
     * Corrupt record: save the report BEFORE clearing; a failed save
     * keeps the record. The final segment replaces the neutral one in
     * the store, is shown, and only then removed.
     */
    /** Returns true only when the corrupt record was actually cleared. */
    fun reportCorruptGalleryRecord(label: String, clear: () -> Boolean): Boolean {
        val base = "A previous $label could not be verified; check the file(s) before retrying."
        if (!appendGalleryExpiredNotice(base)) {
            galleryActionMessage = joinGalleryMessages(
                galleryActionMessage, base,
                "This outcome could not be saved, so the saved record was kept and will be reported again."
            )
            return false
        }
        val cleared = clear()
        if (cleared) refreshKey++
        val report = corruptRecordReport(
            base, cleared,
            clearedTail = "It was discarded. Gallery was refreshed.",
            unclearedTail = "It could not be discarded. Restart the app, then try again."
        )
        // Label-scoped atomic replace: any earlier corrupt segment for
        // this label (whatever its tail) is removed, never duplicated.
        val finalSaved = PendingExpiredNoticeStore(context).replaceCorruptNotice(
            PendingExpiredNoticeStore.KEY_GALLERY, label, base, report
        )
        if (finalSaved) {
            showGalleryExpiredNotice(report, true, report)
        } else {
            // Base is saved but the final form is not: the warning is
            // persisted as its own segment beside the base, so while
            // App-locked both stay saved and show together after
            // unlock; unlocked, both display-remove together.
            showGalleryExpiredNotice(
                joinGalleryMessages(base, CORRUPT_FINAL_UNSAVED_WARNING),
                true, base, CORRUPT_FINAL_UNSAVED_WARNING
            )
        }
        return cleared
    }

    /** Callback corrupt note: report saved before clear; save failure keeps record. */
    fun corruptGalleryNote(label: String, hasCorrupt: Boolean, clear: () -> Boolean): String? {
        if (!hasCorrupt) return null
        val base = "A previous $label could not be verified; check the file(s) before retrying."
        if (!appendGalleryExpiredNotice(base)) {
            return joinGalleryMessages(
                base,
                "This outcome could not be saved, so the saved record was kept and will be reported again."
            )
        }
        val cleared = clear()
        val note = galleryCorruptRecordNote(label, true, cleared)
        if (note != null) {
            // Label-scoped replace; the note stays a separate saved
            // segment. Callers must NOT embed it in their report text —
            // they pass it as the extra segment so it shows once.
            val replaced = PendingExpiredNoticeStore(context).replaceCorruptNotice(
                PendingExpiredNoticeStore.KEY_GALLERY, label, base, note
            )
            if (!replaced) {
                // Persist the warning beside the saved base now; the
                // caller also passes the note as an extra segment,
                // whose content tombstone de-duplicates it.
                appendGalleryExpiredNotice(CORRUPT_FINAL_UNSAVED_WARNING)
                return joinGalleryMessages(base, CORRUPT_FINAL_UNSAVED_WARNING)
            }
        }
        return note
    }

    fun reportGalleryExpiredNotice(report: String, token: String? = null): Boolean {
        val already = galleryNoticeAlreadyReported(token, report)
        val noticeSaved = appendGalleryExpiredNoticeOnce(report, token)
        showGalleryExpiredNotice(
            if (already) "" else report,
            noticeSaved,
            report, alreadyReported = already
        )
        return noticeSaved
    }

    /**
     * Live-lock recheck immediately before a picker/consent launch.
     * An async guard (orphan verify, copy-done reconcile, Hide import)
     * can finish after App Lock engaged; launching then would open a
     * system dialog over the lock screen. When locked, the launch is
     * cancelled with a truthful persisted notice and every pending
     * record/confirmation/proof is left exactly as it was. Returns
     * true when the launch must not proceed.
     */
    fun galleryLaunchBlockedByLock(report: String): Boolean {
        if (galleryLaunchAllowedAfterAsyncGuard(isLiveAppLocked())) return false
        reportGalleryExpiredNotice(report)
        return true
    }

    /**
     * Notice save BEFORE record clear, on every path: a failed append
     * keeps the record/evidence and shows a neutral warning; a failed
     * clear adds its segment. Shown+removed only while live-unlocked.
     */
    fun reportGalleryOutcomeClearingRecord(
        report: String,
        clearFailNote: String,
        token: String? = null,
        clear: () -> Boolean
    ): Boolean {
        val already = galleryNoticeAlreadyReported(token, report)
        val noticeSaved = appendGalleryExpiredNoticeOnce(report, token)
        val clearNote = if (!noticeSaved) {
            "This outcome could not be saved, so the saved record was kept and will be reported again when Gallery is reopened."
        } else if (!clear()) {
            clearFailNote
        } else null
        val clearNoteSaved = clearNote == null ||
            appendGalleryExpiredNoticeOnce(
                clearNote, token?.let { it + ":clear" }
            )
        showGalleryExpiredNotice(
            joinGalleryMessages(if (already) null else report, clearNote),
            noticeSaved, report, clearNote, alreadyReported = already,
            extraToken = token?.let { it + ":clear" }
        )
        // Callers commit session/UI state on this result: every
        // segment (report + clear note) must have persisted first.
        return noticeSaved && clearNoteSaved
    }

    /**
     * Launch failure: persist the outcome BEFORE clearing the record,
     * committing the picker session or clearing evidence. A failed
     * append keeps the record for orphan reconciliation.
     */
    fun persistGalleryLaunchFailure(
        report: String,
        token: String?,
        clearFailNote: String,
        clearRecord: () -> Boolean,
        commitSession: () -> Unit
    ) {
        // Same tombstone as the record token itself: launch failure
        // and any later orphan reconcile are one outcome, shown once.
        val already = galleryNoticeAlreadyReported(token, report)
        val noticeSaved = appendGalleryExpiredNoticeOnce(report, token)
        val clearNote = when {
            token == null -> null
            !noticeSaved ->
                "This outcome could not be saved, so the saved record was kept and will be reported again when Gallery is reopened."
            !clearRecord() -> clearFailNote
            else -> null
        }
        val clearNoteSaved = clearNote == null ||
            appendGalleryExpiredNoticeOnce(
                clearNote, token?.let { it + ":clear" }
            )
        // Session/evidence clear only when every segment persisted;
        // a failed append keeps them for orphan reconciliation.
        if (noticeSaved && clearNoteSaved) commitSession()
        showGalleryExpiredNotice(
            joinGalleryMessages(if (already) null else report, clearNote),
            noticeSaved, report, clearNote, alreadyReported = already,
            extraToken = token?.let { it + ":clear" }
        )
    }

    /**
     * Same rule for rename/folder operation slots after a corrupt
     * operation record is cleared: release only a provably expired
     * slot (process-death/screen-off/ten-minute evidence).
     */
    fun releaseExpiredGalleryOperationSlotAfterCorruptClear(cleared: Boolean) {
        if (!cleared) return
        val activity = context as? MainActivity ?: return
        listOf("device-gallery-rename", "device-gallery-folder").forEach { kind ->
            val token = activity.currentExternalPickerToken(kind) ?: return@forEach
            val startedAt = if (kind == "device-gallery-folder") {
                folderPickerStartedAt
            } else {
                galleryConsentPrefs.getLong("${GALLERY_DIALOG_STARTED_AT}_$kind", 0L)
            }
            val screenOffAtStart = if (kind == "device-gallery-folder") {
                folderPickerScreenOffAtStart
            } else {
                galleryConsentPrefs.getInt(
                    "${GALLERY_DIALOG_SCREEN_OFF}_$kind", activity.vaultScreenOffSignal
                )
            }
            val expired = activity.externalPickerRestoredAfterProcessDeath(kind, token) ||
                VaultSessionSecurityPolicy.shouldRejectPickerResult(
                    startedAt, android.os.SystemClock.elapsedRealtime(),
                    screenOffAtStart, activity.vaultScreenOffSignal
                )
            if (expired) {
                activity.commitFinishExternalPicker(kind, token)
                PendingPickerLaunchEvidenceStore(context).clearIfToken(kind, token)
                when (kind) {
                    "device-gallery-rename" -> galleryRenamePickerToken = null
                    "device-gallery-folder" -> folderPickerToken = null
                }
            }
        }
    }

    /**
     * After a corrupt consent record is cleared, release its slot only
     * when the slot is provably expired (process-death / screen-off /
     * ten-minute evidence); a live slot keeps its callback ownership.
     */
    fun releaseExpiredGalleryConsentSlotAfterCorruptClear(cleared: Boolean) {
        if (!cleared) return
        val activity = context as? MainActivity ?: return
        listOf("device-gallery-trash", "device-gallery-vault-move").forEach { kind ->
            val token = activity.currentExternalPickerToken(kind) ?: return@forEach
            val startedAt = galleryConsentPrefs.getLong(
                "${GALLERY_DIALOG_STARTED_AT}_$kind", 0L
            )
            val screenOffAtStart = galleryConsentPrefs.getInt(
                "${GALLERY_DIALOG_SCREEN_OFF}_$kind", activity.vaultScreenOffSignal
            )
            val expired = activity.externalPickerRestoredAfterProcessDeath(kind, token) ||
                VaultSessionSecurityPolicy.shouldRejectPickerResult(
                    startedAt, android.os.SystemClock.elapsedRealtime(),
                    screenOffAtStart, activity.vaultScreenOffSignal
                )
            if (expired) {
                activity.commitFinishExternalPicker(kind, token)
                PendingPickerLaunchEvidenceStore(context).clearIfToken(kind, token)
                when (kind) {
                    "device-gallery-trash" -> galleryTrashPickerToken = null
                    "device-gallery-vault-move" -> galleryVaultMovePickerToken = null
                }
            }
        }
    }

    // Saved expired/orphan reports show once on entry / after App unlock.
    LaunchedEffect(isAppLocked) {
        if (!isLiveAppLocked()) {
            val noticeStore = PendingExpiredNoticeStore(context)
            noticeStore.consumeNoticeForDisplay(PendingExpiredNoticeStore.KEY_GALLERY)
                ?.let { saved ->
                    galleryActionMessage = joinGalleryMessages(
                        galleryActionMessage, saved,
                        if (noticeStore.read(
                                PendingExpiredNoticeStore.KEY_GALLERY
                            ) != null
                        ) {
                            "This outcome could not be removed from the saved notices and may be shown again."
                        } else null
                    )
                }
        }
    }

    // Shown-unacknowledged lifecycle: App Lock disposal re-appends the
    // displayed notice; normal leave acknowledges it.
    val galleryActivity = context as? MainActivity
    DisposableEffect(Unit) {
        onDispose {
            val store = PendingExpiredNoticeStore(context)
            when {
                galleryActivity?.isChangingConfigurations == true -> Unit
                isLiveAppLocked() -> store.reappendShownOrWarn(
                    PendingExpiredNoticeStore.KEY_GALLERY
                )
                else -> store.acknowledgeShownOrWarn(
                    PendingExpiredNoticeStore.KEY_GALLERY
                )
            }
        }
    }
    val permissions = remember { galleryPermissions() }
    val hasAccess = remember(refreshKey) { hasGalleryAccess(context) }
    val hasFullAccess = remember(refreshKey) { hasFullGalleryAccess(context) }
    val mediaPermissionRequired = vaultImportRequiresMediaPermission(
        vaultImportMode, vaultImportTargetFolder
    )
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        val screenOffAtStart = galleryConsentPrefs.getInt(
            "${GALLERY_DIALOG_SCREEN_OFF}_device-gallery-permission",
            gallerySystemDialogScreenOffAtStart
        )
        val screenOff = (context as? MainActivity)?.vaultScreenOffSignal != screenOffAtStart
        val permissionToken = galleryPermissionPickerToken
            ?: (context as? MainActivity)
                ?.currentExternalPickerToken("device-gallery-permission")
        val expired = peekGallerySystemDialog(
            "device-gallery-permission", permissionToken
        )
        if (galleryConsentCallbackStale) {
            galleryConsentCallbackStale = false
            // Stale callback: joined + persisted, never silent; newer
            // state untouched.
            reportGalleryExpiredNotice(
                "An expired Gallery media-permission result was discarded because it no longer matched the current request. Your local media was not changed; request access again if needed.",
                permissionToken
            )
            return@rememberLauncherForActivityResult
        }
        // Android's actual permission state wins over a late ActivityResult.
        val hasAnyMediaAccess = hasGalleryAccess(context)
        val hasFullMediaAccess = hasFullGalleryAccess(context)
        refreshKey++
        selectedMediaKeys = emptySet()
        val permissionReport = galleryMediaPermissionResultMessage(
            expired, screenOff, hasAnyMediaAccess, hasFullMediaAccess,
            processDeath = galleryLastExpiryCause == GalleryExpiryCause.PROCESS_DEATH
        )
        val permissionNoticeSaved = if (expired) {
            reportGalleryExpiredNotice(permissionReport, permissionToken)
        } else {
            val saved = appendGalleryExpiredNoticeOnce(
                permissionReport, permissionToken
            )
            galleryActionMessage = permissionReport
            if (saved && !isLiveAppLocked()) {
                PendingExpiredNoticeStore(context).removeNoticeForDisplay(
                    PendingExpiredNoticeStore.KEY_GALLERY, permissionReport
                )
            }
            saved
        }
        commitGallerySystemDialog(
            "device-gallery-permission", permissionToken, permissionNoticeSaved
        )
    }
    val trashActionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult()
    ) { result ->
        val restoredPending = GalleryPendingConsentStore(context).read()
        // Probe BOTH consent slot kinds: with a corrupt record the
        // action/token memory may be lost, and guessing "trash" for a
        // vault-move slot used to wedge it forever behind a stale check.
        val slotProbe = listOf("device-gallery-trash", "device-gallery-vault-move")
            .firstNotNullOfOrNull { kind ->
                (context as? MainActivity)?.currentExternalPickerToken(kind)
                    ?.let { kind to it }
            }
        val action = restoredPending?.action ?: pendingTrashAction
            ?: if (slotProbe?.first == "device-gallery-vault-move") {
                "vault_move"
            } else {
                null
            }
        val consentKind = when {
            restoredPending != null ->
                if (restoredPending.action == "vault_move") {
                    "device-gallery-vault-move"
                } else {
                    "device-gallery-trash"
                }
            slotProbe != null -> slotProbe.first
            action == "vault_move" -> "device-gallery-vault-move"
            else -> "device-gallery-trash"
        }
        val consentToken = restoredPending?.token
            ?: slotProbe?.takeIf { it.first == consentKind }?.second
            ?: if (consentKind == "device-gallery-vault-move") {
                galleryVaultMovePickerToken
            } else {
                galleryTrashPickerToken
            }
        val expired = peekGallerySystemDialog(consentKind, consentToken)
        if (galleryConsentCallbackStale) {
            galleryConsentCallbackStale = false
            // Stale callback: joined + persisted, never silent; the
            // newer slot/record/state are not touched. A corrupt
            // record is kept for the guard/entry path, not cleared
            // on a guess.
            reportGalleryExpiredNotice(
                joinGalleryMessages(
                    "An expired Gallery permission result was discarded because it no longer matched the current request. No further action was taken by this callback; check the file(s) before retrying.",
                    if (restoredPending == null &&
                        GalleryPendingConsentStore(context).hasCorruptRecord()
                    ) {
                        "A previous Gallery permission request could not be verified and was kept; reopen Gallery so it can be reported."
                    } else null
                ),
                consentToken
            )
            return@rememberLauncherForActivityResult
        }
        // Stale check passed: a corrupt record is cleared and reported in
        // the same message as the callback outcome, never silently.
        val corruptNote = if (restoredPending == null) {
            val hasCorrupt = GalleryPendingConsentStore(context).hasCorruptRecord()
            corruptGalleryNote("Gallery permission request", hasCorrupt) { GalleryPendingConsentStore(context).clearCorruptRecord() }
        } else null
        val targets = restoredPending?.uris?.map { uri ->
            DeviceMediaItem(-1L, uri, uri.lastPathSegment.orEmpty(), "", 0L, 0L, false)
        }?.takeIf { it.isNotEmpty() } ?: pendingTrashTargets
        // Records clear only after verification and (when expired)
        // after the report notice is saved, so process death during
        // verification is reconciled instead of losing the outcome.
        fun clearConsentRecords(): String? {
            var note: String? = null
            if (restoredPending != null &&
                !GalleryPendingConsentStore(context).clear(consentToken)
            ) {
                note = "The saved Gallery permission request could not be discarded; " +
                    "it will be verified and reported again when Gallery is reopened."
            }
            if (action == "folder_move") {
                val moveRecord = GalleryPendingOperationStore(context).readAny()
                if (moveRecord != null && moveRecord.operation == "folder" &&
                    moveRecord.phase == GalleryPendingOperation.PHASE_COPY_DONE_AWAITING_REMOVAL &&
                    targets.any { it.uri == moveRecord.mediaUri }
                ) {
                    if (!GalleryPendingOperationStore(context).clear("folder", moveRecord.token)) {
                        note = joinGalleryMessages(
                            note,
                            "The saved Move record could not be discarded; it will be reported again when Gallery is reopened."
                        )
                    }
                    GalleryActivePendingTokens.unmark(moveRecord.token)
                }
            }
            return note
        }
        val expiryCause = galleryLastExpiryCause
        pendingTrashTargets = emptyList()
        pendingTrashAction = null
        // Interim outcome persisted BEFORE the long verification, so
        // process death during verify cannot lose/duplicate the report;
        // the final report replaces it once (token tombstone).
        val interimReport =
            "A previous Gallery permission outcome is being verified. Check the file(s) before retrying."
        val alreadyReported = galleryNoticeAlreadyReported(consentToken)
        if (!alreadyReported) appendGalleryExpiredNotice(interimReport)
        fun finalNoticeSaved(report: String): Boolean =
            PendingExpiredNoticeStore(context).replaceNoticeSegmentOnce(
                PendingExpiredNoticeStore.KEY_GALLERY, consentToken,
                interimReport, report
            )
        if (expired) {
            galleryActivityTaskScope.launch {
                val observedStates = withContext(Dispatchers.IO) {
                    queryGalleryConsentStates(context, targets.map { it.uri })
                }
                val confirmed = targets.filter {
                    galleryConsentActionConfirmed(
                        action.orEmpty(),
                        observedStates[it.uri] ?: GalleryConsentFileState.UNKNOWN
                    ) == true
                }
                val missingUris = observedStates.filterValues {
                    it == GalleryConsentFileState.MISSING
                }.keys
                var proofClearFailed = 0
                if (action == "vault_move") {
                    // Only confirmed-removed (MISSING) originals clear proof.
                    proofClearFailed = confirmed.count { item ->
                        runCatching { vaultImportFactory.markGallerySourceRemoved(item.uri) }.isFailure
                    }
                }
                refreshKey++
                selectedMediaKeys = emptySet()
                previewItems = previewItems.mapNotNull { preview ->
                    when (observedStates[preview.uri]) {
                        GalleryConsentFileState.MISSING -> null
                        GalleryConsentFileState.ACTIVE -> preview.copy(isTrashed = false)
                        GalleryConsentFileState.TRASHED -> preview.copy(isTrashed = true)
                        else -> preview
                    }
                }
                if (previewItem?.uri?.let { it in missingUris } == true) {
                    previewItem = null
                } else {
                    previewItem = previewItem?.let { preview ->
                        when (observedStates[preview.uri]) {
                            GalleryConsentFileState.ACTIVE -> preview.copy(isTrashed = false)
                            GalleryConsentFileState.TRASHED -> preview.copy(isTrashed = true)
                            else -> preview
                        }
                    }
                }
                val report = joinGalleryMessages(
                    "The Gallery request expired" +
                        galleryExpiryCauseText(expiryCause) + ". " +
                        galleryConsentOutcomeMessage(action, observedStates.values) +
                        " Gallery was refreshed.",
                    if (proofClearFailed > 0) {
                        "Gallery proof for $proofClearFailed removed file(s) could not be cleared; re-import before deleting anything at those locations."
                    } else null
                )
                val noticeSaved = finalNoticeSaved(report)
                // Extra/corrupt segment persists BEFORE records clear;
                // its append failure keeps the records for reconcile.
                val (extraSaved, _, extraAlreadySegments) =
                persistGalleryExtraSegments(
                    corruptNote.orEmpty(), listOfNotNull(corruptNote),
                    consentToken, alreadyReported
                )
                val clearNote = if (noticeSaved && extraSaved) {
                    clearConsentRecords()
                } else {
                    "This outcome could not be saved, so the saved Gallery permission request was kept and will be verified again when Gallery is reopened."
                }
                val clearNoteSaved = clearNote == null ||
                    appendGalleryExpiredNoticeOnce(
                        clearNote, consentToken?.let { it + ":clear" }
                    )
                commitGallerySystemDialog(
                    consentKind, consentToken,
                    noticeSaved && extraSaved && clearNoteSaved
                )
                showGalleryExpiredNotice(
                    joinGalleryMessages(
                        if (alreadyReported) null else report, clearNote, corruptNote
                    ), noticeSaved,
                    report, clearNote, alreadyReported = alreadyReported,
                    extraSegments = listOfNotNull(corruptNote),
                    extraToken = consentToken,
                    preReportedExtraSegments = extraAlreadySegments
                )
            }
        } else if (targets.isNotEmpty() && action != null) {
            // Verify the provider state for every item; a system dialog
            // result alone is not enough. Counts split every state, so
            // UNKNOWN is never claimed as remaining or removed. Provider
            // queries run on IO, not the main thread.
            galleryActivityTaskScope.launch {
            val observedStates = withContext(Dispatchers.IO) {
                queryGalleryConsentStates(context, targets.map { it.uri })
            }
            val succeededTargets = targets.filter { item ->
                galleryConsentActionConfirmed(
                    action.orEmpty(), observedStates[item.uri] ?: GalleryConsentFileState.UNKNOWN
                ) == true
            }
            val failed = targets.filterNot { it in succeededTargets }
            refreshKey++
            selectedMediaKeys = emptySet()
            val proofClearFailed = if (action == "vault_move") {
                withContext(Dispatchers.IO) {
                    succeededTargets.count { item ->
                        runCatching { vaultImportFactory.markGallerySourceRemoved(item.uri) }.isFailure
                    }
                }
            } else 0
            val activePreview = previewItem
            val activePreviewWasRemoved = activePreview != null && succeededTargets.any {
                it.uri == activePreview.uri
            }
            if (activePreviewWasRemoved) {
                val currentIndex = previewItems.indexOfFirst {
                    it.uri == activePreview!!.uri
                }.coerceAtLeast(0)
                val remainingPreviewItems = previewItems.filterNot { candidate ->
                    succeededTargets.any { it.uri == candidate.uri }
                }
                previewItems = remainingPreviewItems
                previewItem = remainingPreviewItems.getOrNull(currentIndex.coerceAtMost(remainingPreviewItems.lastIndex))
                    ?: remainingPreviewItems.lastOrNull()
            }
            val outcome = galleryConsentOutcomeMessage(action, observedStates.values)
            // Outcome notice saved BEFORE records clear, so completion
            // during App Lock / process death cannot lose it.
            val outcomeReport = joinGalleryMessages(
                when {
                    failed.isEmpty() && action == "trash" ->
                        "${targets.size} file(s) deleted successfully. $outcome"
                    failed.isEmpty() && action == "folder_move" ->
                        "${targets.size} file(s) copied to the selected folder and the original(s) were removed. $outcome"
                    failed.isEmpty() && action == "restore" ->
                        "${targets.size} file(s) restored to their original locations. $outcome"
                    failed.isEmpty() && action == "vault_move" ->
                        "${targets.size} file(s) moved to encrypted Vault storage. Unlock Private Vault to view them. $outcome"
                    failed.isEmpty() ->
                        "${targets.size} file(s) permanently deleted. $outcome"
                    action == "folder_move" ->
                        "The destination copy was completed, but removal of ${failed.size} original file(s) was not confirmed. The copies remain in the selected folder. $outcome"
                    action == "vault_move" ->
                        "Removal of ${failed.size} original file(s) was not confirmed. The encrypted Vault copy is retained; no further deletion was attempted. $outcome"
                    else -> "The requested change was not confirmed for ${failed.size} of ${targets.size} file(s). Gallery was refreshed. $outcome"
                },
                if (proofClearFailed > 0) {
                    "Gallery proof for $proofClearFailed removed file(s) could not be cleared; re-import before deleting anything at those locations."
                } else null
            )
            val noticeSaved = finalNoticeSaved(outcomeReport)
            // Extra/corrupt segment persists BEFORE records clear;
            // its append failure keeps the records for reconcile.
            val (extraSaved, _, extraAlreadySegments) =
                persistGalleryExtraSegments(
                corruptNote.orEmpty(), listOfNotNull(corruptNote),
                consentToken, alreadyReported
            )
            val clearNote = if (noticeSaved && extraSaved) {
                clearConsentRecords()
            } else {
                "This outcome could not be saved, so the saved Gallery permission request was kept and will be verified again when Gallery is reopened."
            }
            val clearNoteSaved = clearNote == null ||
                appendGalleryExpiredNoticeOnce(
                    clearNote, consentToken?.let { it + ":clear" }
                )
            // Keep the preview open on the next item after a successful
            // single-item action; only stay silent when nothing else
            // (corrupt/clear/proof) needs reporting.
            val needsReport = !activePreviewWasRemoved || failed.isNotEmpty() ||
                proofClearFailed > 0 || corruptNote != null || clearNote != null
            commitGallerySystemDialog(
                    consentKind, consentToken,
                    noticeSaved && extraSaved && clearNoteSaved
                )
            if (needsReport || !noticeSaved || clearNote != null) {
                showGalleryExpiredNotice(
                    joinGalleryMessages(
                        if (alreadyReported) null else outcomeReport,
                        clearNote, corruptNote
                    ),
                    noticeSaved,
                    outcomeReport,
                    clearNote, alreadyReported = alreadyReported,
                    extraSegments = listOfNotNull(corruptNote),
                    extraToken = consentToken,
                    preReportedExtraSegments = extraAlreadySegments
                )
            } else if (!isLiveAppLocked() && !alreadyReported) {
                // Silent-success preview path: shown-unacknowledged, so
                // lock/disposal re-appends instead of losing it.
                PendingExpiredNoticeStore(context).removeNoticeForDisplay(
                    PendingExpiredNoticeStore.KEY_GALLERY, outcomeReport
                )
            }
            }
        } else if (targets.isNotEmpty()) {
            galleryActivityTaskScope.launch {
                val observedStates = withContext(Dispatchers.IO) {
                    queryGalleryConsentStates(context, targets.map { it.uri })
                }
                val report = joinGalleryMessages(
                    "The Gallery result had no saved action, so no further action was taken. " +
                        galleryConsentOutcomeMessage(action, observedStates.values)
                )
                val noticeSaved = finalNoticeSaved(report)
                // Extra/corrupt segment persists BEFORE records clear;
                // its append failure keeps the records for reconcile.
                val (extraSaved, _, extraAlreadySegments) =
                persistGalleryExtraSegments(
                    corruptNote.orEmpty(), listOfNotNull(corruptNote),
                    consentToken, alreadyReported
                )
                val clearNote = if (noticeSaved && extraSaved) {
                    clearConsentRecords()
                } else {
                    "This outcome could not be saved, so the saved Gallery permission request was kept and will be verified again when Gallery is reopened."
                }
                val clearNoteSaved = clearNote == null ||
                    appendGalleryExpiredNoticeOnce(
                        clearNote, consentToken?.let { it + ":clear" }
                    )
                commitGallerySystemDialog(
                    consentKind, consentToken,
                    noticeSaved && extraSaved && clearNoteSaved
                )
                showGalleryExpiredNotice(
                    joinGalleryMessages(
                        if (alreadyReported) null else report, clearNote, corruptNote
                    ), noticeSaved,
                    report, clearNote, alreadyReported = alreadyReported,
                    extraSegments = listOfNotNull(corruptNote),
                    extraToken = consentToken,
                    preReportedExtraSegments = extraAlreadySegments
                )
            }
        } else {
            // Empty targets: still report, never a silent callback.
            refreshKey++
            val emptyReport =
                "Android returned a Gallery result, but no saved files were attached to it, " +
                    "so nothing was verified or changed by this callback. Gallery was refreshed; check the files before retrying."
            val noticeSaved = finalNoticeSaved(emptyReport)
            val (extraSaved, _, extraAlreadySegments) =
                persistGalleryExtraSegments(
                corruptNote.orEmpty(), listOfNotNull(corruptNote),
                consentToken, alreadyReported
            )
            val clearNote = if (noticeSaved && extraSaved) {
                clearConsentRecords()
            } else "This outcome could not be saved, so the saved Gallery permission request was kept and will be verified again when Gallery is reopened."
            val clearNoteSaved = clearNote == null ||
                appendGalleryExpiredNoticeOnce(
                    clearNote, consentToken?.let { it + ":clear" }
                )
            commitGallerySystemDialog(
                    consentKind, consentToken,
                    noticeSaved && extraSaved && clearNoteSaved
                )
            showGalleryExpiredNotice(
                joinGalleryMessages(
                    if (alreadyReported) null else emptyReport, clearNote, corruptNote
                ), noticeSaved,
                emptyReport, clearNote, alreadyReported = alreadyReported,
                extraSegments = listOfNotNull(corruptNote),
                extraToken = consentToken,
                    preReportedExtraSegments = extraAlreadySegments
            )
        }
    }
    /** Clear a copy-done Move record when removal will not be requested. */
    fun clearCopyDoneMoveRecord(): Boolean {
        val record = GalleryPendingOperationStore(context).readAny()
        if (record != null && record.operation == "folder" &&
            record.phase == GalleryPendingOperation.PHASE_COPY_DONE_AWAITING_REMOVAL
        ) {
            val cleared = GalleryPendingOperationStore(context).clear("folder", record.token)
            GalleryActivePendingTokens.unmark(record.token)
            return cleared
        }
        return true
    }

    fun galleryConsentSlotAlive(consent: GalleryConsentRequest): Boolean {
        val activity = context as? MainActivity ?: return false
        val kind = if (consent.action == "vault_move") {
            "device-gallery-vault-move"
        } else {
            "device-gallery-trash"
        }
        if (!activity.isExternalPickerTokenCurrent(kind, consent.token)) return false
        if (activity.externalPickerRestoredAfterProcessDeath(kind, consent.token)) return false
        val startedAt = galleryConsentPrefs.getLong("${GALLERY_DIALOG_STARTED_AT}_$kind", 0L)
        val screenOffAtStart = galleryConsentPrefs.getInt(
            "${GALLERY_DIALOG_SCREEN_OFF}_$kind", activity.vaultScreenOffSignal
        )
        return startedAt > 0L && !VaultSessionSecurityPolicy.shouldRejectPickerResult(
            startedAt,
            android.os.SystemClock.elapsedRealtime(),
            screenOffAtStart,
            activity.vaultScreenOffSignal
        )
    }

    /**
     * Verify an orphaned consent request and clear it, returning the
     * report. Vault proof is cleared (only for confirmed-removed MISSING
     * originals) before the consent record; a blocked new folder_move
     * keeps its copy-done Move record ([clearCopyDone] false).
     */
    suspend fun verifyAndClearGalleryConsentOrphan(
        consent: GalleryConsentRequest,
        clearCopyDone: Boolean,
        refresh: Boolean = true
    ): GalleryOrphanReport {
        val consentToken = consent.token.orEmpty()
        // Process-wide claim + re-read: entry and a launch guard must
        // not both verify/report the same orphan.
        if (!GalleryPendingConsentStore(context).tryClaimReconcile(consentToken)) {
            return GalleryOrphanReport(
                "A previous Gallery ${consent.action.replace('_', ' ')} request is already being verified; its outcome will be reported once. Try again in a moment.",
                emptyList(),
                noticeSaved = false
            )
        }
        try {
            val current = GalleryPendingConsentStore(context).read()
            if (current == null || current.token != consent.token ||
                current.action != consent.action
            ) {
                return GalleryOrphanReport(
                    "A previous Gallery permission record changed before it could be reported, so it was not cleared or reported twice. Reopen Gallery so the current record can be verified.",
                    emptyList(),
                    noticeSaved = false
                )
            }
            if (galleryNoticeAlreadyReported(current.token)) {
                val cleared = GalleryPendingConsentStore(context).clear(current.token)
                if (current.action == "folder_move" && clearCopyDone) {
                    clearCopyDoneMoveRecord()
                }
                if (refresh) refreshKey++
                return GalleryOrphanReport(
                    if (cleared) "" else
                        "A previous Gallery permission request whose outcome was already reported could not be discarded; restart the app, then try again.",
                    emptyList()
                )
            }
            val interimReport =
                "A previous Gallery permission outcome is being verified. Check the file(s) before retrying."
            appendGalleryExpiredNotice(interimReport)
            // Provider verification on IO, never the main thread.
            val (states, proofClearFailed) = withContext(Dispatchers.IO) {
                val queried = queryGalleryConsentStates(context, current.uris)
                val failed = if (current.action == "vault_move") {
                    queried.filterValues {
                        it == GalleryConsentFileState.MISSING
                    }.keys.count { uri ->
                        runCatching {
                            vaultImportFactory.markGallerySourceRemoved(uri)
                        }.isFailure
                    }
                } else 0
                queried to failed
            }
            val report = joinGalleryMessages(
                "A previous Gallery ${current.action.replace('_', ' ')} request was interrupted. " +
                    galleryConsentOutcomeMessage(current.action, states.values) +
                    " Gallery was refreshed; no further action was taken.",
                if (proofClearFailed > 0) {
                    "Gallery proof for $proofClearFailed removed file(s) could not be cleared; re-import before deleting anything at those locations."
                } else null
            )
            // Notice saved BEFORE either record clears; a failed save
            // keeps both records for the next reconciliation.
            val noticeSaved = PendingExpiredNoticeStore(context)
                .replaceNoticeSegmentOnce(
                    PendingExpiredNoticeStore.KEY_GALLERY, current.token,
                    interimReport, report
                )
            if (!noticeSaved) {
                if (refresh) refreshKey++
                return GalleryOrphanReport(
                    joinGalleryMessages(
                        report,
                        "This outcome could not be saved, so the saved Gallery permission request was kept and will be verified again when Gallery is reopened."
                    ),
                    emptyList(),
                    noticeSaved = false
                )
            }
            val consentCleared = GalleryPendingConsentStore(context).clear(current.token)
            var copyDoneCleared = true
            if (current.action == "folder_move" && clearCopyDone) {
                copyDoneCleared = clearCopyDoneMoveRecord()
            }
            if (refresh) refreshKey++
            val fullReport = joinGalleryMessages(
                report,
                if (!consentCleared) {
                    "The previous Gallery permission request could not be discarded; restart the app, then try again."
                } else null,
                if (!copyDoneCleared) {
                    "The saved Move record could not be discarded; it will be reported again when Gallery is reopened."
                } else null
            )
            val segments = mutableListOf(report)
            var extraSaved = true
            if (fullReport != report) {
                // Persist only the extra clear-failure segment, never
                // fullReport (which would duplicate the report segment
                // already appended above). Append failure is reported
                // via noticeSaved=false, never silent; the uncleared
                // record remains for reconciliation.
                val extra = fullReport.removePrefix(report).trim()
                if (extra.isNotBlank()) {
                    extraSaved = appendGalleryExpiredNoticeOnce(
                        extra, current.token?.let { it + ":clear" }
                    )
                    if (extraSaved) segments += extra
                }
            }
            return GalleryOrphanReport(fullReport, segments, extraSaved)
        } finally {
            GalleryPendingConsentStore(context).releaseReconcileClaim(consentToken)
        }
    }

    /**
     * Shared launch guard for every consent dialog (restore, trash,
     * folder_move, permanent, vault_move). The single consent slot is
     * never silently overwritten, cross-kind included: corrupt records
     * are cleared and reported, a live request stays pending, and an
     * orphan is verified/reported first. Any block returns false with a
     * message; the caller must not begin, save, clear a copy-done Move
     * record, or touch Vault proof for the new action.
     */
    suspend fun guardGalleryConsentLaunch(newAction: String): Boolean {
        val store = GalleryPendingConsentStore(context)
        val existing = store.read()
        return when (
            galleryConsentLaunchDecision(
                hasCorruptRecord = store.hasCorruptRecord(),
                hasValidRecord = existing != null,
                slotAlive = existing?.let { galleryConsentSlotAlive(it) } ?: false
            )
        ) {
            GalleryConsentLaunchDecision.PROCEED -> true
            GalleryConsentLaunchDecision.BLOCK_CORRUPT -> {
                val cleared = reportCorruptGalleryRecord("Gallery permission request") {
                    store.clearCorruptRecord()
                }
                releaseExpiredGalleryConsentSlotAfterCorruptClear(cleared)
                false
            }
            GalleryConsentLaunchDecision.BLOCK_PENDING -> {
                galleryActionMessage =
                    "A previous Gallery ${existing!!.action.replace('_', ' ')} request is still pending. Finish it before starting another Gallery permission request; nothing was overwritten."
                false
            }
            GalleryConsentLaunchDecision.BLOCK_ORPHAN_REPORT -> {
                val orphanReport = verifyAndClearGalleryConsentOrphan(
                    existing!!,
                    clearCopyDone = newAction != "folder_move"
                )
                // Already persisted by the orphan verify; show once and
                // remove exactly its segments while live-unlocked, or
                // keep them saved while App Lock is engaged.
                if (!isLiveAppLocked()) {
                    galleryActionMessage = joinGalleryMessages(
                        galleryActionMessage, orphanReport.full, "Try the action again."
                    )
                    orphanReport.segments.forEach { segment ->
                        PendingExpiredNoticeStore(context).removeNoticeForDisplay(
                            PendingExpiredNoticeStore.KEY_GALLERY, segment
                        )
                    }
                }
                false
            }
        }
    }

    LaunchedEffect(
        pendingDeleteConfirmationAction,
        pendingDeleteConfirmationTargets.map { it.uri.toString() }
    ) {
        val action = pendingDeleteConfirmationAction
        if (action != null) {
            val identity = action + "|" +
                pendingDeleteConfirmationTargets.joinToString(",") { it.uri.toString() }
            val evidence = PendingPickerLaunchEvidenceStore(context)
            if (galleryDeleteConfirmationToken == identity &&
                evidence.token("gallery-delete-confirmation") == identity
            ) {
                // Same confirmation after rotation: original deadline.
                galleryDeleteConfirmationStartedAt =
                    evidence.startedAtElapsedRealtime("gallery-delete-confirmation")
                galleryDeleteConfirmationScreenOffAtStart =
                    evidence.screenOffGeneration("gallery-delete-confirmation")
                        ?: galleryDeleteConfirmationScreenOffAtStart
            } else {
                galleryDeleteConfirmationToken = identity
                GalleryDeleteConfirmationProcessKnowledge.knownToken = identity
                galleryDeleteConfirmationStartedAt =
                    android.os.SystemClock.elapsedRealtime()
                galleryDeleteConfirmationScreenOffAtStart =
                    (context as? MainActivity)?.vaultScreenOffSignal ?: 0
                evidence.save(
                    "gallery-delete-confirmation",
                    galleryDeleteConfirmationScreenOffAtStart,
                    galleryDeleteConfirmationStartedAt,
                    token = identity
                )
            }
        } else {
            galleryDeleteConfirmationStartedAt = 0L
            galleryDeleteConfirmationToken = null
            PendingPickerLaunchEvidenceStore(context)
                .clear("gallery-delete-confirmation")
        }
    }

    /**
     * Delete confirmation has the same ten-minute/screen-off deadline
     * as every other dialog: expired means no consent launch, the
     * confirmation is discarded, and the outcome is persisted+shown.
     */
    fun galleryDeleteConfirmationExpired(): Boolean {
        if (pendingDeleteConfirmationAction == null) return false
        val evidence = PendingPickerLaunchEvidenceStore(context)
        val evidenceBound = galleryDeleteConfirmationToken != null &&
            evidence.token("gallery-delete-confirmation") ==
                galleryDeleteConfirmationToken
        val startedAt = galleryDeleteConfirmationStartedAt.takeIf { it > 0L }
            ?: evidence.startedAtElapsedRealtime("gallery-delete-confirmation")
        val currentScreenOff = (context as? MainActivity)?.vaultScreenOffSignal
            ?: galleryDeleteConfirmationScreenOffAtStart
        // Missing/mismatched evidence fails closed.
        if (evidenceBound && !VaultSessionSecurityPolicy.shouldRejectPickerResult(
                startedAt,
                android.os.SystemClock.elapsedRealtime(),
                galleryDeleteConfirmationScreenOffAtStart,
                currentScreenOff
            )
        ) return false
        val action = pendingDeleteConfirmationAction
        // Cause only from bound evidence; unknown evidence gets
        // neutral wording, never a guessed screen-off/timeout.
        val screenOffAtStart = if (evidenceBound) {
            evidence.screenOffGeneration(
                "gallery-delete-confirmation", galleryDeleteConfirmationToken
            ) ?: galleryDeleteConfirmationScreenOffAtStart
        } else {
            galleryDeleteConfirmationScreenOffAtStart
        }
        val causeText = if (!evidenceBound) {
            galleryExpiryCauseText(GalleryExpiryCause.UNKNOWN)
        } else if (GalleryDeleteConfirmationProcessKnowledge.knownToken !=
            galleryDeleteConfirmationToken
        ) {
            galleryExpiryCauseText(GalleryExpiryCause.PROCESS_DEATH)
        } else if (currentScreenOff != screenOffAtStart) {
            galleryExpiryCauseText(GalleryExpiryCause.SCREEN_OFF)
        } else if (VaultSessionSecurityPolicy.hasPickerTimedOut(
                startedAt, android.os.SystemClock.elapsedRealtime()
            )
        ) {
            galleryExpiryCauseText(GalleryExpiryCause.TIMEOUT)
        } else {
            galleryExpiryCauseText(GalleryExpiryCause.UNKNOWN)
        }
        val report = "The Gallery delete confirmation expired" + causeText +
            ". No removal was requested" +
            if (action == "folder_move") {
                "; the destination copy is retained and the original was not removed."
            } else {
                "; your files were not changed by this confirmation."
            }
        // Notice append BEFORE any record/evidence/state clear; a
        // failed append keeps everything for a later report.
        val already = galleryNoticeAlreadyReported(galleryDeleteConfirmationToken)
        val noticeSaved = appendGalleryExpiredNoticeOnce(
            report, galleryDeleteConfirmationToken
        )
        if (!noticeSaved) {
            galleryActionMessage = joinGalleryMessages(
                galleryActionMessage, report,
                "This outcome could not be saved, so the saved confirmation was kept and will be reported again."
            )
            return true
        }
        val copyDoneCleared = if (action == "folder_move") {
            clearCopyDoneMoveRecord()
        } else true
        val clearNote = if (!copyDoneCleared) {
            "The saved Move record could not be discarded; it will be reported again when Gallery is reopened."
        } else null
        // Clear-note segment persists before evidence/state clear;
        // its append failure keeps them for a later report.
        val clearNoteSaved = clearNote == null ||
            appendGalleryExpiredNoticeOnce(
                clearNote,
                galleryDeleteConfirmationToken?.let { it + ":clear" }
            )
        if (clearNoteSaved) {
            PendingPickerLaunchEvidenceStore(context).clearIfToken(
                "gallery-delete-confirmation", galleryDeleteConfirmationToken
            )
            pendingDeleteConfirmationTargets = emptyList()
            pendingDeleteConfirmationAction = null
            galleryDeleteConfirmationStartedAt = 0L
        }
        showGalleryExpiredNotice(
            joinGalleryMessages(if (already) null else report, clearNote),
            true, report, clearNote, alreadyReported = already,
            extraToken = galleryDeleteConfirmationToken
        )
        return true
    }

    /** Cancel persists its message BEFORE evidence/record/state clear. */
    fun cancelGalleryDeleteConfirmation() {
        if (galleryDeleteConfirmationExpired()) return
        val wasFolderMove = pendingDeleteConfirmationAction == "folder_move"
        val token = galleryDeleteConfirmationToken
        val report = if (wasFolderMove) {
            "Removal cancelled, so no removal was requested. The destination copy is retained; check Gallery for the original's current state."
        } else {
            "Cancelled. No removal was requested by this attempt."
        }
        val already = galleryNoticeAlreadyReported(token?.let { it + ":cancel" })
        val noticeSaved = appendGalleryExpiredNoticeOnce(
            report, token?.let { it + ":cancel" }
        )
        if (!noticeSaved) {
            galleryActionMessage = joinGalleryMessages(
                galleryActionMessage, report,
                "This outcome could not be saved, so the confirmation was kept open; try cancelling again."
            )
            return
        }
        val cleared = if (wasFolderMove) clearCopyDoneMoveRecord() else true
        val clearNote = if (!cleared) {
            "The saved Move record could not be discarded; it will be reported again when Gallery is reopened."
        } else null
        val clearNoteSaved = clearNote == null ||
            appendGalleryExpiredNoticeOnce(
                clearNote, token?.let { it + ":clear" }
            )
        if (clearNoteSaved) {
            PendingPickerLaunchEvidenceStore(context)
                .clearIfToken("gallery-delete-confirmation", token)
            pendingDeleteConfirmationTargets = emptyList()
            pendingDeleteConfirmationAction = null
        }
        showGalleryExpiredNotice(
            joinGalleryMessages(if (already) null else report, clearNote),
            true, report, clearNote, alreadyReported = already,
            extraToken = token
        )
    }

    suspend fun requestTrashAfterCopy(targets: List<DeviceMediaItem>) {
        val copyDoneToken = GalleryPendingOperationStore(context).readAny()
            ?.takeIf {
                it.operation == "folder" &&
                    it.phase ==
                    GalleryPendingOperation.PHASE_COPY_DONE_AWAITING_REMOVAL
            }?.token
        run {
            // Eligibility and the message come from the queried provider
            // state (IO, never main), not the stale snapshot. UNKNOWN is
            // never treated as remaining or removable.
            val states = withContext(Dispatchers.IO) {
                queryGalleryConsentStates(context, targets.map { it.uri })
            }
            val unknownCount = states.values.count { it == GalleryConsentFileState.UNKNOWN }
            if (unknownCount > 0) {
                refreshKey++
                reportGalleryOutcomeClearingRecord(
                    "Copy completed and retained. $unknownCount original file(s) could not be checked; " +
                        "removal not requested. " +
                        galleryConsentOutcomeMessage("folder_move", states.values) +
                        " Check Gallery before deleting anything manually.",
                    "The saved Move record could not be discarded; it will be reported again when Gallery is reopened.",
                    copyDoneToken
                ) { clearCopyDoneMoveRecord() }
                return
            }
            val eligible = targets.filter {
                states[it.uri] == GalleryConsentFileState.ACTIVE
            }
            if (eligible.isEmpty()) {
                refreshKey++
                reportGalleryOutcomeClearingRecord(
                    "Copy completed and retained. Removal was not requested again. " +
                        galleryConsentOutcomeMessage("folder_move", states.values),
                    "The saved Move record could not be discarded; it will be reported again when Gallery is reopened.",
                    copyDoneToken
                ) { clearCopyDoneMoveRecord() }
                return
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                pendingDeleteConfirmationTargets = eligible
                pendingDeleteConfirmationAction = "folder_move"
            } else {
                reportGalleryOutcomeClearingRecord(
                    "The destination copy was completed, but Android 11 or newer is required to request removal of the original, so removal was not requested. Check Gallery for the original's current state.",
                    "The saved Move record could not be discarded; it will be reported again when Gallery is reopened.",
                    copyDoneToken
                ) { clearCopyDoneMoveRecord() }
            }
            return
        }
    }

    fun requestTrash(targets: List<DeviceMediaItem>, afterCopy: Boolean = false) {
        if (afterCopy) {
            galleryActivityTaskScope.launch { requestTrashAfterCopy(targets) }
            return
        }
        val eligible = targets.filterNot { it.isTrashed }
        if (eligible.isNotEmpty()) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                pendingDeleteConfirmationTargets = eligible
                pendingDeleteConfirmationAction = "trash"
            } else {
                galleryActionMessage =
                    "Recycle Bin requires Android 11 or newer. No files were deleted."
            }
        } else {
            showDeleteUnavailable = true
        }
    }
    val requestRestore: (List<DeviceMediaItem>) -> Unit = { targets ->
        // SDK check first and separate: a guard block keeps the guard's
        // own message instead of being overwritten by the SDK message.
        if (targets.isEmpty()) {
            // Nothing to restore.
        } else if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            galleryActionMessage = "Restore requires Android 11 or newer. Your files remain unchanged."
        } else scope.launch {
            if (guardGalleryConsentLaunch("restore") &&
                !galleryLaunchBlockedByLock(
                    "The app locked before the restore request could open, so no restore was requested. Your files remain unchanged; unlock and try again."
                )
            ) {
            var attemptedToken: String? = null
            val previousTargets = pendingTrashTargets
            val previousAction = pendingTrashAction
            runCatching {
                pendingTrashTargets = targets.filter { it.isTrashed }
                pendingTrashAction = "restore"
                val pending = MediaStore.createTrashRequest(
                    context.contentResolver,
                    pendingTrashTargets.map { it.uri }.distinct(),
                    false
                )
                val consentToken = beginGallerySystemDialog("device-gallery-trash")
                    ?: error("The previous Android picker is still active. Finish it before restoring.")
                attemptedToken = consentToken
                GalleryPendingConsentStore(context).save(
                    pendingTrashTargets.map { it.uri }, "restore", consentToken
                )
                trashActionLauncher.launch(IntentSenderRequest.Builder(pending.intentSender).build())
            }.onFailure {
                val consentToken = attemptedToken
                if (attemptedToken == null) {
                    pendingTrashTargets = previousTargets
                    pendingTrashAction = previousAction
                } else {
                    pendingTrashTargets = emptyList()
                    pendingTrashAction = null
                }
                persistGalleryLaunchFailure(
                    "Could not restore selected file(s): ${it.message ?: "Unknown error"}. No restore was requested by this attempt; check Gallery for the files' current state.",
                    consentToken,
                    "The saved restore request could not be discarded; it will be verified and reported when Gallery is reopened.",
                    clearRecord = {
                        consentToken == null ||
                            GalleryPendingConsentStore(context).clear(consentToken)
                    },
                    commitSession = {
                        if (consentToken != null) {
                            commitGallerySystemDialog(
                                "device-gallery-trash", consentToken, true
                            )
                            galleryConsentCallbackStale = false
                        }
                    }
                )
            }
            }
        }
        // Guard-blocked: guardGalleryConsentLaunch already set the message.
    }
    val requestPermanentDelete: (List<DeviceMediaItem>) -> Unit = { targets ->
        val eligible = targets.filter { it.isTrashed }
        if (eligible.isNotEmpty() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            pendingDeleteConfirmationTargets = eligible
            pendingDeleteConfirmationAction = "permanent"
        } else if (targets.isNotEmpty()) {
            galleryActionMessage = "Permanent deletion is not available for these items on this Android version."
        }
    }
    val confirmDeleteAction: () -> Unit = {
        // Expired confirmation never launches consent.
        if (!galleryDeleteConfirmationExpired()) scope.launch {
        val targets = pendingDeleteConfirmationTargets
        val action = pendingDeleteConfirmationAction
        // Guard first: a block keeps the confirmation state for retry and
        // must not clear a copy-done Move record.
        val guardPassed = targets.isEmpty() || action == null ||
            guardGalleryConsentLaunch(action)
        // Live-lock recheck after the async guard, before clearing the
        // confirmation or launching consent: locked keeps the
        // confirmation (and any copy-done Move record) untouched.
        val launchBlockedByLock = guardPassed && targets.isNotEmpty() &&
            action != null && galleryLaunchBlockedByLock(
                "The app locked before the Gallery permission request could open, so it was not started. Your files remain unchanged; unlock and try again."
            )
        if (guardPassed && !launchBlockedByLock) {
            pendingDeleteConfirmationTargets = emptyList()
            pendingDeleteConfirmationAction = null
        }
        if (guardPassed && !launchBlockedByLock &&
            targets.isNotEmpty() && action != null
        ) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                var attemptedToken: String? = null
                val previousTargets = pendingTrashTargets
                val previousAction = pendingTrashAction
                runCatching {
                    pendingTrashTargets = targets
                    pendingTrashAction = action
                    val pending = if (action == "trash" || action == "folder_move") {
                        MediaStore.createTrashRequest(
                            context.contentResolver,
                            targets.map { it.uri }.distinct(),
                            true
                        )
                    } else {
                        MediaStore.createDeleteRequest(
                            context.contentResolver,
                            targets.map { it.uri }.distinct()
                        )
                    }
                    val consentToken = beginGallerySystemDialog("device-gallery-trash")
                        ?: error("The previous Android picker is still active. Finish it before deleting.")
                    attemptedToken = consentToken
                    GalleryPendingConsentStore(context).save(targets.map { it.uri }, action, consentToken)
                    trashActionLauncher.launch(IntentSenderRequest.Builder(pending.intentSender).build())
                }.onFailure {
                    val consentToken = attemptedToken
                    if (attemptedToken == null) {
                        pendingTrashTargets = previousTargets
                        pendingTrashAction = previousAction
                    } else {
                        pendingTrashTargets = emptyList()
                        pendingTrashAction = null
                    }
                    // Copy-done record clears only inside clearRecord,
                    // after the notice append succeeds.
                    persistGalleryLaunchFailure(
                        when (action) {
                            "trash" -> "Could not move files to Recycle Bin: ${it.message ?: "Unknown error"}. Removal was not requested by this attempt; check Gallery for the files' current state."
                            "folder_move" -> "The destination copy is retained, but removal of the original could not be requested: ${it.message ?: "Unknown error"}. Check Gallery for the original's current state before deleting anything manually."
                            else -> "Could not request permanent deletion: ${it.message ?: "Unknown error"}. No permanent deletion was requested by this attempt; check Gallery for the files' current state."
                        },
                        consentToken,
                        "The saved Gallery permission/Move record could not be discarded; it will be verified and reported when Gallery is reopened.",
                        clearRecord = {
                            val consentCleared = consentToken == null ||
                                GalleryPendingConsentStore(context)
                                    .clear(consentToken)
                            val copyDoneCleared = if (action == "folder_move") {
                                clearCopyDoneMoveRecord()
                            } else true
                            consentCleared && copyDoneCleared
                        },
                        commitSession = {
                            if (consentToken != null) {
                                commitGallerySystemDialog(
                                    "device-gallery-trash", consentToken, true
                                )
                                galleryConsentCallbackStale = false
                            }
                        }
                    )
                }
            } else {
                galleryActionMessage = "This Gallery action requires Android 11 or newer. Your files remain unchanged."
            }
        }
        }
    }

    val renamePermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult()
    ) { result ->
        // Saved-state may be lost while the persisted slot token survives;
        // fall back to it so the callback can still finish truthfully.
        val callbackToken = galleryRenamePickerToken
            ?: (context as? MainActivity)?.currentExternalPickerToken("device-gallery-rename")
        val expired = peekGallerySystemDialog("device-gallery-rename", callbackToken)
        if (galleryConsentCallbackStale) {
            galleryConsentCallbackStale = false
            reportGalleryExpiredNotice(
                "An expired rename result was discarded because it no longer matched the current request. The original file name is unchanged.",
                callbackToken
            )
            return@rememberLauncherForActivityResult
        }
        val pendingOperation = GalleryPendingOperationStore(context).read(
            "rename", callbackToken
        )
        // Corrupt record (checked before clearing, so a clear failure is
        // reported differently) is handled on both expired and live paths.
        val corruptNote = if (pendingOperation == null) {
            val hasCorrupt = GalleryPendingOperationStore(context).hasCorruptRecord()
            corruptGalleryNote("Gallery operation", hasCorrupt) { GalleryPendingOperationStore(context).clearCorruptRecord() }
        } else null
        if (expired) {
            val report =
                "The rename permission request expired" +
                    galleryExpiryCauseText(galleryLastExpiryCause) +
                    ". The original file name is unchanged."
            val already = galleryNoticeAlreadyReported(callbackToken, report)
            val noticeSaved = appendGalleryExpiredNoticeOnce(report, callbackToken)
            val (extraSaved, _, extraAlreadySegments) =
                persistGalleryExtraSegments(
                corruptNote.orEmpty(), listOfNotNull(corruptNote),
                callbackToken, already
            )
            val clearNote = when {
                pendingOperation == null -> null
                !noticeSaved || !extraSaved ->
                    "This outcome could not be saved, so the saved rename record was kept and will be reported again when Gallery is reopened."
                !GalleryPendingOperationStore(context)
                    .clear("rename", pendingOperation.token) ->
                    "The saved rename record could not be discarded; it will be reported again when Gallery is reopened."
                else -> null
            }
            val clearNoteSaved = clearNote == null ||
                appendGalleryExpiredNoticeOnce(
                    clearNote, callbackToken?.let { it + ":clear" }
                )
            commitGallerySystemDialog(
                "device-gallery-rename", callbackToken,
                noticeSaved && extraSaved && clearNoteSaved
            )
            showGalleryExpiredNotice(
                joinGalleryMessages(
                    if (already) null else report, clearNote, corruptNote
                ), noticeSaved,
                report, clearNote, alreadyReported = already,
                extraSegments = listOfNotNull(corruptNote),
                extraToken = callbackToken,
                    preReportedExtraSegments = extraAlreadySegments
            )
        } else if (galleryRenameCallbackMayApply(
                pendingOperation, callbackToken, result.resultCode, expired
            )
        ) {
            // Execution handoff: the pending record is kept through
            // the rename, so its outcome is still reported truthfully.
            commitGallerySystemDialog("device-gallery-rename", callbackToken, true)
            val item = pendingOperation!!.toDeviceMediaItem()
            val newName = pendingOperation.newName.orEmpty()
            // Keep the record until the verified outcome is reported, so a
            // process death mid-rename is reconciled instead of silent.
            if (!GalleryPendingOperationStore(context).updatePhase(
                    "rename", pendingOperation.token,
                    GalleryPendingOperation.PHASE_EXECUTING
                )
            ) {
                reportGalleryOutcomeClearingRecord(
                    "The rename could not be preserved safely, so it was not started. The original file name is unchanged.",
                    "The saved rename record could not be discarded; it will be reported again when Gallery is reopened.",
                    pendingOperation.token
                ) {
                    GalleryPendingOperationStore(context)
                        .clear("rename", pendingOperation.token)
                }
                return@rememberLauncherForActivityResult
            }
            GalleryActivePendingTokens.mark(pendingOperation.token)
            galleryActivityTaskScope.launch {
                val renamed = withContext(Dispatchers.IO) {
                    runCatching { renameGalleryMediaItem(context, item, newName) }
                }
                if (renamed.exceptionOrNull() is kotlinx.coroutines.CancellationException) {
                    // Keep the record: orphan reconciliation reports the truth.
                    GalleryActivePendingTokens.unmark(pendingOperation.token)
                    throw renamed.exceptionOrNull() as kotlinx.coroutines.CancellationException
                }
                renamed.onSuccess { actualName ->
                    refreshKey++
                    previewItems = previewItems.map { if (it.uri == item.uri) it.copy(name = actualName) else it }
                    previewItem = previewItem?.let { if (it.uri == item.uri) it.copy(name = actualName) else it }
                    reportGalleryOutcomeClearingRecord(
                        if (actualName == newName) {
                            "Renamed successfully to $actualName."
                        } else {
                            "The storage provider saved the file as $actualName."
                        },
                        "The saved rename record could not be discarded; it will be reported again when Gallery is reopened.",
                    pendingOperation.token
                    ) {
                        GalleryPendingOperationStore(context)
                            .clear("rename", pendingOperation.token)
                    }
                    GalleryActivePendingTokens.unmark(pendingOperation.token)
                }.onFailure {
                    refreshKey++
                    reportGalleryOutcomeClearingRecord(
                        "Could not verify or complete the rename: ${it.message ?: "Unknown error"}. The Gallery has been refreshed.",
                        "The saved rename record could not be discarded; it will be reported again when Gallery is reopened.",
                    pendingOperation.token
                    ) {
                        GalleryPendingOperationStore(context)
                            .clear("rename", pendingOperation.token)
                    }
                    GalleryActivePendingTokens.unmark(pendingOperation.token)
                }
            }
        } else if (pendingOperation != null) {
            val renameNoticeSaved = reportGalleryOutcomeClearingRecord(
                "Rename was not approved. The original file name is unchanged.",
                "The saved rename record could not be discarded; it will be reported again when Gallery is reopened.",
            pendingOperation.token
            ) {
                GalleryPendingOperationStore(context)
                    .clear("rename", pendingOperation.token)
            }
            commitGallerySystemDialog(
                "device-gallery-rename", callbackToken, renameNoticeSaved
            )
        } else {
            val mismatchNote = if (corruptNote == null &&
                GalleryPendingOperationStore(context).readAny() != null
            ) {
                "A different previous Gallery operation is still saved and was not overwritten; reopen Gallery so it can be verified and reported."
            } else null
            val mismatchReport =
                "The rename result had no matching saved operation. The original file name is unchanged."
            val mismatchAlready =
                galleryNoticeAlreadyReported(callbackToken, mismatchReport)
            val mismatchSaved = appendGalleryExpiredNoticeOnce(
                mismatchReport, callbackToken
            )
            val (extraSaved, _, extraAlreadySegments) =
                persistGalleryExtraSegments(
                joinGalleryMessages(corruptNote, mismatchNote),
                listOfNotNull(corruptNote, mismatchNote),
                callbackToken, mismatchAlready
            )
            commitGallerySystemDialog(
                "device-gallery-rename", callbackToken,
                mismatchSaved && extraSaved
            )
            showGalleryExpiredNotice(
                joinGalleryMessages(
                    if (mismatchAlready) null else mismatchReport,
                    corruptNote, mismatchNote
                ),
                mismatchSaved, mismatchReport,
                alreadyReported = mismatchAlready,
                extraSegments = listOfNotNull(corruptNote, mismatchNote),
                extraToken = callbackToken,
                    preReportedExtraSegments = extraAlreadySegments
            )
        }
    }
    val requestRename: (DeviceMediaItem) -> Unit = { item ->
        if (item.isTrashed) {
            galleryActionMessage = "Restore this item before renaming it."
        } else if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            galleryActionMessage = "Renaming media requires Android 11 or newer on this device. No changes were made."
        } else {
            pendingRenameItem = item
            renameInput = item.name
            renameError = null
            showRenameDialog = true
        }
    }

    val folderPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { treeUri ->
        val activity = context as? MainActivity
        if (folderPickerToken == null && activity != null) {
            folderPickerToken = activity.currentExternalPickerToken("device-gallery-folder")
        }
        if (activity == null ||
            !activity.isExternalPickerTokenCurrent("device-gallery-folder", folderPickerToken)
        ) {
            // Stale callback: joined + persisted, never silent; newer
            // operation state is not touched.
            reportGalleryExpiredNotice(
                "An expired destination-folder result was discarded because it no longer matched the current request. No copy or move was performed by this callback.",
                folderPickerToken
            )
            return@rememberLauncherForActivityResult
        }
        val pendingOperation = GalleryPendingOperationStore(context).read(
            "folder", folderPickerToken
        )
        if (pendingOperation == null) {
            val hasCorrupt = GalleryPendingOperationStore(context).hasCorruptRecord()
            val corruptNote = corruptGalleryNote("Gallery operation", hasCorrupt) { GalleryPendingOperationStore(context).clearCorruptRecord() }
            val mismatchNote = if (!hasCorrupt &&
                GalleryPendingOperationStore(context).readAny() != null
            ) {
                "A different previous Gallery operation is still saved and was not overwritten; reopen Gallery so it can be verified and reported."
            } else null
            val mismatchReport =
                "The destination-folder result had no matching saved operation. No copy or move was performed."
            val mismatchAlready =
                galleryNoticeAlreadyReported(folderPickerToken, mismatchReport)
            val mismatchSaved = appendGalleryExpiredNoticeOnce(
                mismatchReport, folderPickerToken
            )
            val (extraSaved, _, extraAlreadySegments) =
                persistGalleryExtraSegments(
                joinGalleryMessages(corruptNote, mismatchNote),
                listOfNotNull(corruptNote, mismatchNote),
                folderPickerToken, mismatchAlready
            )
            if (mismatchSaved && extraSaved) {
                activity.commitFinishExternalPicker(
                    "device-gallery-folder", folderPickerToken
                )
                PendingPickerLaunchEvidenceStore(context)
                    .clearIfToken("device-gallery-folder", folderPickerToken)
                folderPickerToken = null
            }
            showGalleryExpiredNotice(
                joinGalleryMessages(
                    if (mismatchAlready) null else mismatchReport,
                    corruptNote, mismatchNote
                ),
                mismatchSaved, mismatchReport,
                alreadyReported = mismatchAlready,
                extraSegments = listOfNotNull(corruptNote, mismatchNote),
                extraToken = folderPickerToken,
                    preReportedExtraSegments = extraAlreadySegments
            )
            return@rememberLauncherForActivityResult
        }
        val processDeath = activity.externalPickerRestoredAfterProcessDeath(
            "device-gallery-folder", folderPickerToken
        )
        val pickerPeek = activity.peekExternalPickerExpiry(
            "device-gallery-folder", folderPickerToken
        )
        val pickerExpired = pickerPeek.expired ||
            VaultSessionSecurityPolicy.hasPickerTimedOut(
                pendingOperation.startedAtElapsedRealtime,
                android.os.SystemClock.elapsedRealtime()
            )
        val screenOff = activity?.vaultScreenOffSignal != pendingOperation.screenOffGeneration
        val folderToken = folderPickerToken
        val item = pendingOperation.toDeviceMediaItem()
        val action = pendingOperation.action
        if (pickerExpired) {
            val report = if (processDeath) {
                "The app was restarted while the destination-folder picker was open, so the selection was discarded. The copy/move did not start; choose the folder again."
            } else {
                externalPickerExpiryMessage(
                    itemDescription = "destination folder",
                    screenOff = screenOff,
                    hasSelection = treeUri != null
                ) + " The copy/move did not start."
            }
            val already =
                galleryNoticeAlreadyReported(pendingOperation.token, report)
            val noticeSaved = appendGalleryExpiredNoticeOnce(
                report, pendingOperation.token
            )
            val clearNote = when {
                !noticeSaved ->
                    "This outcome could not be saved, so the saved copy/move record was kept and will be reported again when Gallery is reopened."
                !GalleryPendingOperationStore(context)
                    .clear("folder", pendingOperation.token) ->
                    "The saved copy/move record could not be discarded; it will be reported again when Gallery is reopened."
                else -> null
            }
            val clearNoteSaved = clearNote == null ||
                appendGalleryExpiredNoticeOnce(
                    clearNote, pendingOperation.token?.let { it + ":clear" }
                )
            if (noticeSaved && clearNoteSaved) {
                activity.commitFinishExternalPicker(
                    "device-gallery-folder", folderToken
                )
                PendingPickerLaunchEvidenceStore(context)
                    .clearIfToken("device-gallery-folder", folderToken)
                folderPickerToken = null
                folderPickerStartedAt = 0L
                pendingFolderItem = null
                pendingFolderAction = null
            }
            showGalleryExpiredNotice(
                joinGalleryMessages(if (already) null else report, clearNote),
                noticeSaved, report, clearNote, alreadyReported = already,
                extraToken = pendingOperation.token
            )
        } else if (treeUri == null) {
            val cancelNoticeSaved = reportGalleryOutcomeClearingRecord(
                "Destination folder selection cancelled. No copy or move was performed.",
                "The saved copy/move record could not be discarded; it will be reported again when Gallery is reopened.",
                pendingOperation.token
            ) {
                GalleryPendingOperationStore(context)
                    .clear("folder", pendingOperation.token)
            }
            if (cancelNoticeSaved) {
                activity.commitFinishExternalPicker(
                    "device-gallery-folder", folderToken
                )
                PendingPickerLaunchEvidenceStore(context)
                    .clearIfToken("device-gallery-folder", folderToken)
                folderPickerToken = null
                folderPickerStartedAt = 0L
                pendingFolderItem = null
                pendingFolderAction = null
            }
        } else if (action != null) {
            // Execution handoff: record kept through the copy/move.
            activity.commitFinishExternalPicker(
                "device-gallery-folder", folderToken
            )
            folderPickerToken = null
            folderPickerStartedAt = 0L
            pendingFolderItem = null
            pendingFolderAction = null
            // Keep the record through execution (and, for Move, through the
            // removal confirmation) so process death is reconciled truthfully.
            if (!GalleryPendingOperationStore(context).updatePhase(
                    "folder", pendingOperation.token,
                    GalleryPendingOperation.PHASE_EXECUTING,
                    treeUri = treeUri.toString()
                )
            ) {
                reportGalleryOutcomeClearingRecord(
                    "The copy/move could not be preserved safely, so it was not started. The original is unchanged.",
                    "The saved copy/move record could not be discarded; it will be reported again when Gallery is reopened.",
                pendingOperation.token
                ) {
                    GalleryPendingOperationStore(context)
                        .clear("folder", pendingOperation.token)
                }
                return@rememberLauncherForActivityResult
            }
            GalleryActivePendingTokens.mark(pendingOperation.token)
            galleryActivityTaskScope.launch {
                val result = withContext(Dispatchers.IO) {
                    runCatching {
                        copyGalleryItemToFolder(context, item, treeUri) { createdTarget ->
                            // Persist the destination immediately, so an
                            // interrupted copy can be size-verified instead
                            // of silently duplicating on retry.
                            GalleryPendingOperationStore(context).updatePhase(
                                "folder", pendingOperation.token,
                                GalleryPendingOperation.PHASE_EXECUTING,
                                targetUri = createdTarget.toString()
                            )
                        }
                    }
                }
                if (result.exceptionOrNull() is kotlinx.coroutines.CancellationException) {
                    GalleryActivePendingTokens.unmark(pendingOperation.token)
                    throw result.exceptionOrNull() as kotlinx.coroutines.CancellationException
                }
                result.onSuccess { targetUri ->
                    refreshKey++
                    if (action == "Move") {
                        val phaseSaved = GalleryPendingOperationStore(context).updatePhase(
                            "folder", pendingOperation.token,
                            GalleryPendingOperation.PHASE_COPY_DONE_AWAITING_REMOVAL,
                            targetUri = targetUri.toString()
                        )
                        if (!phaseSaved) {
                            reportGalleryOutcomeClearingRecord(
                                "Copy completed and retained. Removal was not requested because the pending move could not be preserved; check Gallery for the original's current state before deleting anything manually.",
                                "The saved Move record could not be discarded; it will be reported again when Gallery is reopened.",
                                pendingOperation.token
                            ) {
                                GalleryPendingOperationStore(context)
                                    .clear("folder", pendingOperation.token)
                            }
                            GalleryActivePendingTokens.unmark(pendingOperation.token)
                        } else {
                            galleryActionMessage = "Copy completed. Android will now ask permission to remove the original."
                            requestTrash(listOf(item), afterCopy = true)
                        }
                    } else {
                        reportGalleryOutcomeClearingRecord(
                            "File copied successfully.",
                            "The saved copy record could not be discarded; it will be reported again when Gallery is reopened.",
                            pendingOperation.token
                        ) {
                            GalleryPendingOperationStore(context)
                                .clear("folder", pendingOperation.token)
                        }
                        GalleryActivePendingTokens.unmark(pendingOperation.token)
                    }
                }.onFailure {
                    reportGalleryOutcomeClearingRecord(
                        "Could not ${action.lowercase()} this file: ${it.message ?: "Unknown error"}",
                        "The saved copy/move record could not be discarded; it will be reported again when Gallery is reopened.",
                    pendingOperation.token
                    ) {
                        GalleryPendingOperationStore(context)
                            .clear("folder", pendingOperation.token)
                    }
                    GalleryActivePendingTokens.unmark(pendingOperation.token)
                }
            }
        } else {
            val invalidNoticeSaved = reportGalleryOutcomeClearingRecord(
                "The saved copy/move operation was invalid. No copy or move was performed.",
                "The saved copy/move record could not be discarded; it will be reported again when Gallery is reopened.",
                pendingOperation.token
            ) {
                GalleryPendingOperationStore(context)
                    .clear("folder", pendingOperation.token)
            }
            if (invalidNoticeSaved) {
                activity.commitFinishExternalPicker(
                    "device-gallery-folder", folderToken
                )
                PendingPickerLaunchEvidenceStore(context)
                    .clearIfToken("device-gallery-folder", folderToken)
                folderPickerToken = null
                folderPickerStartedAt = 0L
                pendingFolderItem = null
                pendingFolderAction = null
            }
        }
    }
    fun launchGalleryFolderPicker(item: DeviceMediaItem, action: String) {
        // Async guard: a copy-done Move left in this same screen (no
        // live consent/confirmation) is reconciled in place; only a
        // cleared record lets this same tap open the picker.
        galleryActivityTaskScope.launch {
        if (GalleryPendingOperationStore(context).hasCorruptRecord()) {
            val cleared = reportCorruptGalleryRecord("Gallery operation") {
                GalleryPendingOperationStore(context).clearCorruptRecord()
            }
            releaseExpiredGalleryOperationSlotAfterCorruptClear(cleared)
            return@launch
        }
        val existingRecord = GalleryPendingOperationStore(context).readAny()
        if (existingRecord != null) {
            val copyDone = existingRecord.operation == "folder" &&
                existingRecord.phase ==
                GalleryPendingOperation.PHASE_COPY_DONE_AWAITING_REMOVAL
            val liveConsent = GalleryPendingConsentStore(context).read()
                ?.let { galleryConsentSlotAlive(it) } == true
            val liveConfirmation = pendingDeleteConfirmationAction != null
            if (!copyDone || liveConsent || liveConfirmation ||
                GalleryActivePendingTokens.isActive(existingRecord.token)
            ) {
                galleryActionMessage = "A previous Gallery operation is still pending. Wait for its result before starting another copy or move."
                return@launch
            }
            if (!GalleryPendingOperationStore(context)
                    .tryClaimReconcile(existingRecord.token)
            ) {
                galleryActionMessage = "A previous Move is already being verified; its outcome will be reported once. Try again in a moment."
                return@launch
            }
            try {
                val current = GalleryPendingOperationStore(context).readAny()
                if (current == null || current.token != existingRecord.token) {
                    galleryActionMessage = "A previous Move record changed before it could be verified, so the new $action was not started. Reopen Gallery so the current record can be verified."
                    return@launch
                }
                val state = withContext(Dispatchers.IO) {
                    queryGalleryConsentStates(context, listOf(current.mediaUri))[current.mediaUri]
                        ?: GalleryConsentFileState.UNKNOWN
                }
                when (state) {
                    GalleryConsentFileState.MISSING,
                    GalleryConsentFileState.TRASHED -> {
                        // Removal already happened: notice first, clear,
                        // then fall through to the picker on this tap.
                        val report = "A previous Move copy was completed and the original was " +
                            if (state == GalleryConsentFileState.MISSING) {
                                "confirmed removed."
                            } else {
                                "found in Recycle Bin."
                            }
                        val already = galleryNoticeAlreadyReported(current.token)
                        val noticeSaved = appendGalleryExpiredNoticeOnce(
                            report, current.token
                        )
                        val cleared = noticeSaved && GalleryPendingOperationStore(context)
                            .clear("folder", current.token)
                        GalleryActivePendingTokens.unmark(current.token)
                        if (!cleared) {
                            showGalleryExpiredNotice(
                                joinGalleryMessages(
                                    report,
                                    if (!noticeSaved) {
                                        "This outcome could not be saved, so the saved Move record was kept and the new $action was not started."
                                    } else {
                                        "The saved Move record could not be discarded, so the new $action was not started; it will be reported again when Gallery is reopened."
                                    }
                                ),
                                noticeSaved, report
                            )
                            return@launch
                        }
                        showGalleryExpiredNotice(report, true, report)
                        refreshKey++
                    }
                    GalleryConsentFileState.ACTIVE -> {
                        // Original still there: resume its removal
                        // confirmation instead of starting a duplicate.
                        galleryActionMessage = "A previous Move copy was completed but the original is still in Gallery, so removal will be requested again before a new $action can start."
                        requestTrashAfterCopy(listOf(current.toDeviceMediaItem()))
                        return@launch
                    }
                    GalleryConsentFileState.UNKNOWN -> {
                        galleryActionMessage = "A previous Move copy was completed but the original could not be checked, so the new $action was not started. Check Gallery before deleting anything manually."
                        return@launch
                    }
                }
            } finally {
                GalleryPendingOperationStore(context)
                    .releaseReconcileClaim(existingRecord.token)
            }
        }
        // Async guard finished: recheck live lock immediately before
        // launch. Locked cancels here; no new pending record is saved
        // and any existing record was already reconciled/reported.
        if (galleryLaunchBlockedByLock(
                "The app locked before the destination folder picker could open, so the $action was not started. No files were changed; unlock and try again."
            )
        ) {
            return@launch
        }
        val activity = context as? MainActivity
        if (activity == null) {
            galleryActionMessage = "Could not open the destination folder picker: the main app screen is unavailable. No copy or move was performed."
            return@launch
        }
        val startedAt = android.os.SystemClock.elapsedRealtime()
        val screenOffAtStart = activity.vaultScreenOffSignal
        var launchedToken: String? = null
        val failure = activity.launchExternalPickerSafelyWithToken("device-gallery-folder") { token ->
            launchedToken = token
            pendingFolderItem = item
            pendingFolderAction = action
            folderPickerStartedAt = startedAt
            folderPickerScreenOffAtStart = screenOffAtStart
            folderPickerToken = token
            GalleryPendingOperationStore(context).save(
                item.toPendingOperation(
                    operation = "folder",
                    token = token,
                    startedAt = startedAt,
                    screenOffGeneration = screenOffAtStart,
                    action = action
                )
            )
            folderPicker.launch(null)
        }
        if (failure != null) {
            val token = launchedToken
            if (token != null) {
                pendingFolderItem = null
                pendingFolderAction = null
            }
            persistGalleryLaunchFailure(
                "Could not open the destination folder picker: ${failure.message ?: "Unknown error"}. No copy or move was performed.",
                token,
                "The saved copy/move record could not be discarded; it will be reported again when Gallery is reopened.",
                clearRecord = {
                    token == null || GalleryPendingOperationStore(context)
                        .clear("folder", token)
                },
                commitSession = {
                    if (token != null) {
                        activity.commitFinishExternalPicker(
                            "device-gallery-folder", token
                        )
                        PendingPickerLaunchEvidenceStore(context)
                            .clearIfToken("device-gallery-folder", token)
                        if (folderPickerToken == token) folderPickerToken = null
                    }
                }
            )
        }
        }
    }

    // Reconcile a pending Gallery operation whose callback/execution was
    // interrupted (process death, lost saved-state, screen-off expiry, or
    // leaving during the removal confirmation). A live, unexpired picker
    // slot still owns its outcome; an executing operation is waited for
    // in this same composition (never skipped into a wedge). Lease expiry
    // under a live writer is reported only, never freed/unmarked. Every notice is
    // accumulated and joined, never overwritten by the next one.
    LaunchedEffect(Unit) {
        val activity = context as? MainActivity
        val notices = mutableListOf<String>()
        var publishedNotices = 0
        fun publishNotices() {
            val fresh = notices.drop(publishedNotices)
            if (fresh.isEmpty()) return
            publishedNotices = notices.size
            galleryActionMessage = joinGalleryMessages(
                galleryActionMessage, *fresh.toTypedArray()
            )
        }
        fun addNotice(text: String?) {
            if (!text.isNullOrBlank()) notices.add(text)
            publishNotices()
        }
        // Persist first, then show+consume once (kept saved while
        // live-locked). Segments are exact: a joined display is never
        // appended as one segment on top of its own parts.
        fun addPersistedSegments(
            display: String,
            segments: List<String>,
            token: String? = null
        ) {
            // Per-segment accounting: an already-reported segment is
            // saved (not a false "could not be saved") and is neither
            // re-appended nor displayed again. Content-derived tokens
            // stay stable when the segment list shifts; the legacy
            // index token is still honoured as already-reported.
            var displayText = display
            val savedSegments = mutableListOf<String>()
            var allSaved = true
            segments.forEachIndexed { index, segment ->
                val segmentToken = token?.let { noticeSegmentToken(it, segment) }
                val legacyToken = token?.let { it + ":seg" + index }
                val already = galleryNoticeAlreadyReported(segmentToken) ||
                    galleryNoticeAlreadyReported(legacyToken)
                if (already) {
                    displayText = removeNoticeSegmentText(displayText, segment)
                        ?: displayText
                } else if (appendGalleryExpiredNoticeOnce(segment, segmentToken)) {
                    savedSegments += segment
                } else {
                    allSaved = false
                }
            }
            if (isLiveAppLocked() && allSaved) return
            addNotice(
                joinGalleryMessages(
                    displayText,
                    if (!allSaved) {
                        "This outcome could not be saved to show again after unlock."
                    } else null
                )
            )
            if (!isLiveAppLocked()) {
                savedSegments.forEach { segment ->
                    PendingExpiredNoticeStore(context).removeNoticeForDisplay(
                        PendingExpiredNoticeStore.KEY_GALLERY, segment
                    )
                }
            }
        }
        fun addPersistedNotice(text: String?, token: String? = null) {
            if (text.isNullOrBlank()) return
            addPersistedSegments(text, listOf(text), token)
        }
        if (GalleryPendingOperationStore(context).hasCorruptRecord()) {
            val cleared = reportCorruptGalleryRecord("Gallery operation") {
                GalleryPendingOperationStore(context).clearCorruptRecord()
            }
            releaseExpiredGalleryOperationSlotAfterCorruptClear(cleared)
        }
        if (GalleryPendingConsentStore(context).hasCorruptRecord()) {
            val cleared = reportCorruptGalleryRecord("Gallery permission request") {
                GalleryPendingConsentStore(context).clearCorruptRecord()
            }
            releaseExpiredGalleryConsentSlotAfterCorruptClear(cleared)
        }

        fun operationExpired(orphan: GalleryPendingOperation): Boolean {
            val kind = if (orphan.operation == "rename") {
                "device-gallery-rename"
            } else {
                "device-gallery-folder"
            }
            val processDeath = activity?.externalPickerRestoredAfterProcessDeath(
                kind, orphan.token
            ) == true
            return processDeath || VaultSessionSecurityPolicy.shouldRejectPickerResult(
                orphan.startedAtElapsedRealtime,
                android.os.SystemClock.elapsedRealtime(),
                orphan.screenOffGeneration,
                activity?.vaultScreenOffSignal ?: orphan.screenOffGeneration
            )
        }

        fun liveFolderMoveConsentFor(orphan: GalleryPendingOperation): Boolean {
            val consent = GalleryPendingConsentStore(context).read()
                ?: return false
            return consent.action == "folder_move" &&
                galleryConsentSlotAlive(consent) &&
                consent.uris.any { it == orphan.mediaUri }
        }

        suspend fun reconcileOperationClaimed(
            orphan: GalleryPendingOperation,
            resumeCopyDone: Boolean = false
        ) {
            val currentRecord = GalleryPendingOperationStore(context).readAny()
            if (currentRecord == null || currentRecord.token != orphan.token ||
                currentRecord.operation != orphan.operation
            ) {
                addPersistedNotice(
                    "A previous Gallery operation record changed before it could be reported, so it was not cleared or reported twice. Reopen Gallery so the current record can be verified."
                )
                return
            }
            val kind = if (orphan.operation == "rename") {
                "device-gallery-rename"
            } else {
                "device-gallery-folder"
            }
            if (galleryNoticeAlreadyReported(orphan.token)) {
                GalleryPendingOperationStore(context)
                    .clear(orphan.operation, orphan.token)
                GalleryActivePendingTokens.unmark(orphan.token)
                activity?.commitFinishExternalPicker(kind, orphan.token)
                return
            }
            val interimReport =
                "A previous Gallery operation outcome is being verified. Check the file before retrying."
            appendGalleryExpiredNotice(interimReport)
            val outcome = withContext(Dispatchers.IO) {
                runCatching {
                    reconcileGalleryPendingOperation(context, orphan, resumeCopyDone)
                }
            }.getOrElse {
                GalleryReconcileOutcome(
                    "A previous Gallery ${orphan.operation} was interrupted and could not be verified. Gallery was refreshed; check the file before retrying."
                )
            }
            refreshKey++
            if (outcome.resumeMoveRemoval) {
                // Keep the record as copy-done and resume the removal
                // confirmation instead of clearing it into a duplicate.
                val phaseSaved = GalleryPendingOperationStore(context).updatePhase(
                    "folder", orphan.token,
                    GalleryPendingOperation.PHASE_COPY_DONE_AWAITING_REMOVAL,
                    targetUri = orphan.targetUri
                )
                if (phaseSaved) {
                    addPersistedNotice(outcome.message)
                    val before = galleryActionMessage
                    requestTrashAfterCopy(listOf(orphan.toDeviceMediaItem()))
                    if (galleryActionMessage != before && before != null) {
                        galleryActionMessage = joinGalleryMessages(
                            before, galleryActionMessage
                        )
                    }
                    return
                }
                val phaseReport = joinGalleryMessages(
                    outcome.message,
                    "Removal could not resume because the pending move could not be preserved; check Gallery for the original's current state before deleting anything manually."
                )
                val phaseNoticeSaved = PendingExpiredNoticeStore(context)
                    .replaceNoticeSegmentOnce(
                        PendingExpiredNoticeStore.KEY_GALLERY, orphan.token,
                        interimReport, phaseReport
                    )
                val cleared = phaseNoticeSaved && GalleryPendingOperationStore(context)
                    .clear(orphan.operation, orphan.token)
                GalleryActivePendingTokens.unmark(orphan.token)
                val phaseClearNote = when {
                    !phaseNoticeSaved ->
                        "This outcome could not be saved, so the saved Move record was kept and will be reported again when Gallery is reopened."
                    !cleared ->
                        "The saved Move record could not be discarded; it will be reported again when Gallery is reopened."
                    else -> null
                }
                addPersistedSegments(
                    joinGalleryMessages(phaseReport, phaseClearNote),
                    listOfNotNull(
                        phaseReport.takeIf { phaseNoticeSaved }, phaseClearNote
                    ),
                    orphan.token + ":segments"
                )
                return
            }
            // Notice saved BEFORE the record clears / session commits.
            val noticeSaved = PendingExpiredNoticeStore(context)
                .replaceNoticeSegmentOnce(
                    PendingExpiredNoticeStore.KEY_GALLERY, orphan.token,
                    interimReport, outcome.message
                )
            if (noticeSaved) {
                activity?.commitFinishExternalPicker(kind, orphan.token)
            }
            val cleared = noticeSaved && GalleryPendingOperationStore(context)
                .clear(orphan.operation, orphan.token)
            GalleryActivePendingTokens.unmark(orphan.token)
            val clearNote = when {
                !noticeSaved ->
                    "This outcome could not be saved, so the saved Gallery operation record was kept and will be reported again when Gallery is reopened."
                !cleared ->
                    "The saved Gallery operation record could not be discarded; it will be reported again when Gallery is reopened."
                else -> null
            }
            addPersistedSegments(
                joinGalleryMessages(outcome.message, clearNote),
                listOfNotNull(outcome.message.takeIf { noticeSaved }, clearNote),
                orphan.token + ":segments"
            )
        }

        suspend fun reconcileOperation(
            orphan: GalleryPendingOperation,
            resumeCopyDone: Boolean = false
        ) {
            // Rotation/re-entry with a live folder_move consent: the
            // consent callback owns removal; defer instead of resuming
            // a duplicate removal confirmation or clearing its record.
            if (orphan.phase ==
                GalleryPendingOperation.PHASE_COPY_DONE_AWAITING_REMOVAL &&
                liveFolderMoveConsentFor(orphan)
            ) return
            if (!GalleryPendingOperationStore(context)
                    .tryClaimReconcile(orphan.token)
            ) {
                addNotice(
                    "A previous Gallery ${orphan.operation} is already being verified; its outcome will be reported once."
                )
                return
            }
            try {
                reconcileOperationClaimed(orphan, resumeCopyDone)
            } finally {
                GalleryPendingOperationStore(context)
                    .releaseReconcileClaim(orphan.token)
            }
        }

        val orphan = GalleryPendingOperationStore(context).readAny()
        if (orphan != null) {
            val kind = if (orphan.operation == "rename") {
                "device-gallery-rename"
            } else {
                "device-gallery-folder"
            }
            val slotCurrent = activity != null &&
                activity.isExternalPickerTokenCurrent(kind, orphan.token)
            when (
                galleryExecutingEntryDecision(
                    phase = orphan.phase,
                    tokenActive = GalleryActivePendingTokens.isActive(orphan.token),
                    slotCurrent = slotCurrent,
                    expired = operationExpired(orphan)
                )
            ) {
                GalleryExecutingEntryDecision.SKIP_LIVE_PICKER -> Unit
                GalleryExecutingEntryDecision.RECONCILE ->
                    reconcileOperation(orphan)
                GalleryExecutingEntryDecision.WAIT_FOR_TOKEN -> {
                    // Leaving and quickly returning must not wedge rename/
                    // copy/move behind an executing record nobody reports.
                    // Wait in this composition: copy-done resumes removal
                    // at once, a cleared record is reported (never a silent
                    // break), an inactive token reconciles here, and lease
                    // expiry under a live writer is reported once without
                    // freeing/unmarking the record (no duplicate race);
                    // release happens only when the writer finishes.
                    galleryActivityTaskScope.launch {
                        var leaseReported = false
                        while (true) {
                            val current = GalleryPendingOperationStore(context).readAny()
                            if (current == null || current.token != orphan.token) {
                                refreshKey++
                                // A corrupt record is NOT a finished/cleared
                                // operation: report it truthfully.
                                if (current == null &&
                                    GalleryPendingOperationStore(context).hasCorruptRecord()
                                ) {
                                    reportCorruptGalleryRecord("Gallery operation") {
                                        GalleryPendingOperationStore(context)
                                            .clearCorruptRecord()
                                    }
                                } else {
                                    addPersistedNotice(
                                        "A previous Gallery ${orphan.operation} finished and its saved record was cleared. Gallery was refreshed; check the file before retrying anything."
                                    )
                                }
                                break
                            }
                            if (current.phase ==
                                GalleryPendingOperation.PHASE_COPY_DONE_AWAITING_REMOVAL &&
                                liveFolderMoveConsentFor(current)
                            ) {
                                // Live consent owns removal; defer.
                                break
                            }
                            val stillActive =
                                GalleryActivePendingTokens.isActive(current.token)
                            when {
                                current.phase ==
                                    GalleryPendingOperation.PHASE_COPY_DONE_AWAITING_REMOVAL -> {
                                    reconcileOperation(current, resumeCopyDone = true)
                                    break
                                }
                                !stillActive -> {
                                    reconcileOperation(current)
                                    break
                                }
                                !leaseReported && galleryExecutingLeaseExpired(
                                    current.executingStartedAtElapsedRealtime,
                                    current.startedAtElapsedRealtime,
                                    android.os.SystemClock.elapsedRealtime()
                                ) -> {
                                    leaseReported = true
                                    addPersistedNotice(
                                        "A previous Gallery ${current.operation} is still running after its time limit, so its outcome could not be verified yet. Its saved record was kept and no duplicate operation was started; it will be reported when it finishes. No file was deleted by this check."
                                    )
                                }
                            }
                            kotlinx.coroutines.delay(500L)
                        }
                    }
                }
            }
        }
        // Consent orphan: callback lost (screen-off/process death) must be
        // verified and reported, never silently overwritten by the next one.
        val consent = GalleryPendingConsentStore(context).read()
        if (consent != null && !galleryConsentSlotAlive(consent)) {
            val consentKind = if (consent.action == "vault_move") {
                "device-gallery-vault-move"
            } else {
                "device-gallery-trash"
            }
            val orphanReport = verifyAndClearGalleryConsentOrphan(
                consent, clearCopyDone = true, refresh = false
            )
            refreshKey++
            if (orphanReport.noticeSaved) {
                activity?.commitFinishExternalPicker(consentKind, consent.token)
            }
            // Already persisted by the verify; show+consume its exact
            // segments once while live-unlocked.
            if (!isLiveAppLocked() && orphanReport.full.isNotBlank()) {
                addNotice(orphanReport.full)
                orphanReport.segments.forEach { segment ->
                    PendingExpiredNoticeStore(context).removeNoticeForDisplay(
                        PendingExpiredNoticeStore.KEY_GALLERY, segment
                    )
                }
            }
        }
    }

    var mediaLoaded by remember(refreshKey, hasAccess) { mutableStateOf(false) }
    var trashMediaLoaded by remember(refreshKey, hasAccess) { mutableStateOf(false) }
    val media by produceState(
        initialValue = emptyList<DeviceMediaItem>(),
        key1 = refreshKey,
        key2 = hasAccess && mediaPermissionRequired
    ) {
        mediaLoaded = false
        value = if (hasAccess && mediaPermissionRequired) withContext(Dispatchers.IO) {
            queryDeviceMedia(context)
        } else emptyList()
        mediaLoaded = true
    }
    val trashMedia by produceState(
        initialValue = emptyList<DeviceMediaItem>(),
        key1 = refreshKey,
        key2 = hasAccess && mediaPermissionRequired
    ) {
        trashMediaLoaded = false
        value = if (hasAccess && mediaPermissionRequired && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            withContext(Dispatchers.IO) { queryDeviceMedia(context, onlyTrashed = true) }
        } else emptyList()
        trashMediaLoaded = true
    }

    Column(Modifier.fillMaxSize().background(Color(0xFFF5F7FC))) {
        Row(
            Modifier.fillMaxWidth().background(Color.White).padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (vaultImportMode) {
                TextButton(onClick = { onCancelVaultImport?.invoke() }) { Text("Cancel", color = MaterialTheme.colorScheme.primary) }
            }
            Text(
                if (vaultImportMode) when (VaultFolderImportPolicy.root(vaultImportTargetFolder)) { "Files" -> "Add from Files"; "Apps" -> "Add Apps"; else -> "Add from Gallery" } else if (startInAlbums) "Folders" else "Gallery",
                modifier = Modifier.weight(1f),
                fontSize = 20.sp,
                fontWeight = FontWeight.Bold,
                color = Color(0xFF17243A),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            if (vaultImportMode) {
                if (VaultFolderImportPolicy.root(vaultImportTargetFolder) !in setOf("Files", "Apps")) {
                    IconButton(onClick = { searchExpanded = !searchExpanded; if (!searchExpanded) searchQuery = "" }) {
                        Icon(Icons.Default.Search, contentDescription = "Search", tint = Color(0xFF17243A))
                    }
                }
                if (onBrowseStorage != null) TextButton(onClick = onBrowseStorage) {
                    Text("Browse", color = MaterialTheme.colorScheme.primary, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
                }
            } else {
                if (startInAlbums && selectionMode) {
                    TextButton(onClick = {
                        selectionMode = false
                        selectedMediaKeys = emptySet()
                    }) { Text("Done", color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.SemiBold) }
                } else if (!startInAlbums) TextButton(onClick = {
                    selectionMode = !selectionMode
                    if (!selectionMode) selectedMediaKeys = emptySet()
                }) { Text(if (selectionMode) "Done" else "Select", color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.SemiBold) }
                IconButton(onClick = { searchExpanded = !searchExpanded; if (!searchExpanded) searchQuery = "" }) {
                    Icon(Icons.Default.Search, contentDescription = "Search", tint = Color(0xFF17243A))
                }
                IconButton(onClick = { showGalleryMore = !showGalleryMore }) {
                    Icon(Icons.Default.MoreVert, contentDescription = "More options", tint = Color(0xFF17243A))
                }
            }
        }
        if (showGalleryMore && !vaultImportMode) {
            Row(Modifier.fillMaxWidth().background(Color.White).padding(horizontal = 12.dp, vertical = 2.dp),
                horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = { refreshKey++; showGalleryMore = false }) { Text("Refresh") }
                if (selectedAlbum != "__recycle_bin__") TextButton(onClick = {
                    sortOrder = when (sortOrder) { "Newest" -> "Oldest"; "Oldest" -> "Name"; else -> "Newest" }
                    showGalleryMore = false
                }) {
                    Text(
                        "Sort: " + when (sortOrder) {
                            "Newest" -> "Newest first"
                            "Oldest" -> "Oldest first"
                            else -> "Name A-Z"
                        }
                    )
                }
            }
        }
        if (startInAlbums) {
            Row(Modifier.fillMaxWidth().background(Color.White).padding(start = 15.dp, end = 10.dp, top = 2.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Text("Folders on this device", color = Color(0xFF536176), fontSize = 12.sp, modifier = Modifier.weight(1f))
                if (onBrowseStorage != null) TextButton(onClick = onBrowseStorage) {
                    Text("Browse storage", color = MaterialTheme.colorScheme.primary, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        }
        if (!startInAlbums) {
            Row(Modifier.fillMaxWidth().background(Color.White).padding(horizontal = 10.dp),
                horizontalArrangement = Arrangement.SpaceEvenly) {
                val availableTabs = VaultFolderImportPolicy.availableTabs(vaultImportTargetFolder)
                availableTabs.forEach { tab ->
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        TextButton(onClick = { selectedTab = tab; selectedAlbum = null; selectedMediaKeys = emptySet() }) {
                            Text(tab, fontSize = 14.sp,
                                color = if (selectedTab == tab) MaterialTheme.colorScheme.primary else Color(0xFF667085),
                                fontWeight = if (selectedTab == tab) FontWeight.Bold else FontWeight.Medium)
                        }
                        Box(Modifier.width(72.dp).height(2.dp).background(
                            if (selectedTab == tab) MaterialTheme.colorScheme.primary else Color.Transparent))
                    }
                }
            }
        }
        if (searchExpanded) {
            OutlinedTextField(value = searchQuery, onValueChange = { searchQuery = it; selectedMediaKeys = emptySet() },
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp).height(52.dp),
                singleLine = true, textStyle = androidx.compose.ui.text.TextStyle(fontSize = 14.sp, color = Color(0xFF17243A)),
                placeholder = { Text(if (startInAlbums) "Search folders" else "Search media and albums") })
        }

        if (mediaPermissionRequired && !hasAccess) {
            Column(
                Modifier.fillMaxSize().padding(28.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                Icon(Icons.Default.Image, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.height(54.dp))
                Text("Allow access to device media", color = Color(0xFF17243A), fontWeight = FontWeight.SemiBold)
                Text(
                    "Habib Storage needs photo and video permission to show your local Gallery. Your files are not uploaded.",
                    color = Color(0xFF5B6B82), fontSize = 12.sp
                )
                Spacer(Modifier.height(12.dp))
                Button(onClick = {
                    val consentToken = beginGallerySystemDialog("device-gallery-permission")
                    if (consentToken == null) {
                        galleryActionMessage = "The previous Android picker is still active. Finish it before requesting media access."
                    } else {
                        runCatching { permissionLauncher.launch(permissions) }.onFailure {
                            persistGalleryLaunchFailure(
                                "Could not request media access: ${it.message ?: "Unknown error"}",
                                consentToken,
                                "The saved media-permission request could not be discarded; it will be reported again when Gallery is reopened.",
                                clearRecord = { true },
                                commitSession = {
                                    commitGallerySystemDialog(
                                        "device-gallery-permission", consentToken, true
                                    )
                                    galleryConsentCallbackStale = false
                                }
                            )
                        }
                    }
                }) {
                    Text("Grant Media Access")
                }
            }
        } else {
            if (mediaPermissionRequired && !hasFullAccess) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "Limited media access: some photos, videos or audio files may be hidden.",
                        modifier = Modifier.weight(1f),
                        color = Color(0xFF8A5A00),
                        fontSize = 11.sp
                    )
                    TextButton(onClick = {
                        val consentToken = beginGallerySystemDialog("device-gallery-permission")
                        if (consentToken == null) {
                            galleryActionMessage = "The previous Android picker is still active. Finish it before requesting media access."
                        } else {
                            runCatching { permissionLauncher.launch(permissions) }.onFailure {
                                persistGalleryLaunchFailure(
                                    "Could not request full media access: ${it.message ?: "Unknown error"}",
                                    consentToken,
                                    "The saved media-permission request could not be discarded; it will be reported again when Gallery is reopened.",
                                    clearRecord = { true },
                                    commitSession = {
                                        commitGallerySystemDialog(
                                            "device-gallery-permission", consentToken, true
                                        )
                                        galleryConsentCallbackStale = false
                                    }
                                )
                            }
                        }
                    }) {
                        Text("Allow all", color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
            val cutoffSeconds = when (dateFilter) {
                "24 hours" -> System.currentTimeMillis() / 1000L - 24L * 60L * 60L
                "7 days" -> System.currentTimeMillis() / 1000L - 7L * 24L * 60L * 60L
                "30 days" -> System.currentTimeMillis() / 1000L - 30L * 24L * 60L * 60L
                else -> 0L
            }
            val filteredMedia = media.filter { item ->
                (dateFilter == "All time" || item.dateAdded >= cutoffSeconds) &&
                    (item.name.contains(searchQuery.trim(), ignoreCase = true) || item.album.contains(searchQuery.trim(), ignoreCase = true))
            }
            val favoriteMedia = filteredMedia.filter { it.uri.toString() in favoriteUris }
            val filteredTrashMedia = trashMedia.filter {
                it.name.contains(searchQuery.trim(), ignoreCase = true) ||
                    it.album.contains(searchQuery.trim(), ignoreCase = true)
            }
            val visibleMedia = when (selectedTab) {
                "Photos" -> filteredMedia.filter { !it.isVideo && !it.isAudio }
                "Videos" -> filteredMedia.filter { it.isVideo }
                "Audio" -> filteredMedia.filter { it.isAudio }
                else -> emptyList()
            }
            val sortedVisibleMedia = when (sortOrder) {
                "Oldest" -> visibleMedia.sortedBy { it.dateAdded }
                "Name" -> visibleMedia.sortedBy { it.name.lowercase() }
                else -> visibleMedia.sortedByDescending { it.dateAdded }
            }
            val selectionCandidates = when {
                vaultImportMode && selectedTab == "Albums" && selectedAlbum == "__recycle_bin__" -> emptyList()
                selectedTab == "Albums" && selectedAlbum == "__recycle_bin__" -> filteredTrashMedia
                selectedTab == "Albums" && selectedAlbum == "__favorites__" -> if (vaultImportMode) {
                    galleryAlbumMediaForTarget(favoriteMedia, vaultImportTargetFolder)
                } else favoriteMedia
                selectedTab == "Albums" && selectedAlbum != null -> galleryAlbumMediaForTarget(
                    filteredMedia.filter { it.album == selectedAlbum },
                    vaultImportTargetFolder
                )
                else -> sortedVisibleMedia
            }
            val folderFilteredSelectionCandidates = filterVaultGalleryMedia(selectionCandidates, vaultImportTargetFolder)
            // Vault import selections span every visited album. The normal Gallery
            // selection remains scoped to the currently visible album/location.
            val vaultImportSelectionSource = when {
                vaultImportMode && selectedTab == "Albums" && selectedAlbum == "__recycle_bin__" -> emptyList()
                selectedTab == "Albums" -> filteredMedia
                else -> selectionCandidates
            }
            val vaultImportSelectionCandidates = filterVaultGalleryMedia(
                vaultImportSelectionSource,
                vaultImportTargetFolder
            )
            if (selectionMode && selectedTab !in setOf("Files", "Apps") && (
                    selectedTab != "Albums" || selectedAlbum != null ||
                        (vaultImportMode && selectedMediaKeys.isNotEmpty())
                )) {
                val filteredSelectionCandidates = gallerySelectAllCandidates(
                    selectionCandidates,
                    vaultImportSelectionCandidates,
                    vaultImportMode,
                    vaultImportTargetFolder
                )
                val selectedFilteredItems = VaultGallerySelectionPolicy.selectByKey(
                    filteredSelectionCandidates,
                    selectedMediaKeys
                ) { it.mediaKey }
                val selectedImportUris = selectedFilteredItems.map { it.uri }.distinct()
                val selectedCount = selectedFilteredItems.size
                Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
                    Text(
                        if (selectedCount == 0 && vaultImportMode) "Tap one or more items to select" else "$selectedCount selected",
                        color = Color(0xFF17243A),
                        fontWeight = FontWeight.SemiBold
                    )
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            TextButton(onClick = {
                                val keys = filteredSelectionCandidates.map { it.mediaKey }.toSet()
                                selectedMediaKeys = if (keys.isNotEmpty() && keys.all { it in selectedMediaKeys }) {
                                    selectedMediaKeys - keys
                                } else {
                                    selectedMediaKeys + keys
                                }
                            }) { Text("Select all", color = MaterialTheme.colorScheme.primary, maxLines = 1) }
                            if (vaultImportMode) {
                                TextButton(
                                    onClick = { selectedMediaKeys = emptySet() },
                                    enabled = selectedMediaKeys.isNotEmpty()
                                ) { Text("Clear", color = Color(0xFF667085), maxLines = 1) }
                            }
                        }
                        if (vaultImportMode) {
                            Button(
                                onClick = {
                                    if (selectedImportUris.isNotEmpty()) {
                                        onVaultImportSelected?.invoke(selectedImportUris, vaultImportTargetFolder!!)
                                    }
                                },
                                enabled = selectedImportUris.isNotEmpty(),
                                contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 12.dp, vertical = 8.dp)
                            ) { Text("Add to Vault ($selectedCount)", maxLines = 1, softWrap = false, fontSize = 12.sp) }
                        } else if (selectedAlbum == "__recycle_bin__") {
                            TextButton(onClick = {
                                requestRestore(selectedFilteredItems)
                            }, enabled = selectedCount > 0) {
                                Text("Restore", color = Color(0xFF16834A), maxLines = 1)
                            }
                            TextButton(onClick = {
                                requestPermanentDelete(selectedFilteredItems)
                            }, enabled = selectedCount > 0) {
                                Text("Delete", color = MaterialTheme.colorScheme.error, maxLines = 1)
                            }
                        } else {
                            TextButton(onClick = {
                                requestTrash(selectedFilteredItems)
                            }, enabled = selectedCount > 0) {
                                Text("Delete", color = MaterialTheme.colorScheme.error, maxLines = 1)
                            }
                            if (onCancelUploadSelection != null) {
                                TextButton(onClick = { onCancelUploadSelection.invoke() }) {
                                    Text("Cancel", maxLines = 1)
                                }
                            }
                            Button(
                                onClick = {
                                    val selectedUploadUris = selectedFilteredItems
                                        .map { it.uri }
                                        .distinct()
                                    if (selectedUploadUris.isNotEmpty()) {
                                        onUploadSelected?.invoke(selectedUploadUris)
                                    }
                                },
                                enabled = selectedCount > 0 && onUploadSelected != null,
                                contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 12.dp, vertical = 8.dp)
                            ) {
                                Text("Upload ($selectedCount)", maxLines = 1, softWrap = false, fontSize = 12.sp)
                            }
                        }
                    }
                }
            }

            when (selectedTab) {
                "Files" -> if (vaultImportMode) VaultDocumentsImportPickerContent(
                    targetFolder = vaultImportTargetFolder!!,
                    onSelected = { uris -> onVaultImportSelected?.invoke(uris, vaultImportTargetFolder!!) }
                )
                "Apps" -> if (vaultImportMode) VaultInstalledAppsImportPickerContent(
                    targetFolder = vaultImportTargetFolder!!,
                    onSelected = { uris -> onVaultImportSelected?.invoke(uris, vaultImportTargetFolder!!) }
                )
                "Photos", "Videos", "Audio" -> {
                    if (sortedVisibleMedia.isEmpty()) {
                        if (!mediaLoaded) {
                            GalleryLoadingState()
                        } else {
                            val emptyMessage = if (searchQuery.isNotBlank()) {
                                when (selectedTab) {
                                    "Photos" -> "No matching photos found"
                                    "Videos" -> "No matching videos found"
                                    else -> "No matching audio files found"
                                }
                            } else {
                                when (selectedTab) {
                                    "Photos" -> "No photos found on this device"
                                    "Videos" -> "No videos found on this device"
                                    else -> "No audio files found on this device"
                                }
                            }
                            GalleryEmptyState(emptyMessage)
                        }
                    } else {
                        DeviceMediaGrid(
                            media = sortedVisibleMedia,
                            videoImageLoader = videoImageLoader,
                            selectionMode = selectionMode,
                            selectedKeys = selectedMediaKeys,
                            onItemClick = { item ->
                                val key = item.mediaKey
                                if (selectionMode) selectedMediaKeys = if (key in selectedMediaKeys) selectedMediaKeys - key else selectedMediaKeys + key
                                else { previewItems = sortedVisibleMedia; previewItem = item }
                            },
                            onItemLongClick = { item ->
                                val key = item.mediaKey
                                selectionMode = true
                                selectedMediaKeys = selectedMediaKeys + key
                            },
                            onRename = requestRename,
                            onDelete = { item -> requestTrash(listOf(item)) },
                            onRestore = { item -> requestRestore(listOf(item)) },
                            onPermanentDelete = { item -> requestPermanentDelete(listOf(item)) }
                        )
                    }
                }
                "Albums" -> {
                    val albumSourceMedia = galleryAlbumMediaForTarget(filteredMedia, vaultImportTargetFolder)
                    val albumFavorites = if (vaultImportMode) {
                        galleryAlbumMediaForTarget(favoriteMedia, vaultImportTargetFolder)
                    } else favoriteMedia
                    val albumTrash = filteredTrashMedia
                    val albums = albumSourceMedia.groupBy { it.album }.toList().sortedBy { it.first.lowercase() }
                    if (selectedAlbum != null) {
                        val albumMedia = when (selectedAlbum) {
                            "__favorites__" -> if (vaultImportMode) {
                                galleryAlbumMediaForTarget(favoriteMedia, vaultImportTargetFolder)
                            } else favoriteMedia
                            "__recycle_bin__" -> filteredTrashMedia
                            else -> galleryAlbumMediaForTarget(
                                filteredMedia.filter { it.album == selectedAlbum },
                                vaultImportTargetFolder
                            )
                        }
                        val sortedAlbumMedia = when (sortOrder) {
                            "Oldest" -> albumMedia.sortedBy { it.dateAdded }
                            "Name" -> albumMedia.sortedBy { it.name.lowercase() }
                            else -> albumMedia.sortedByDescending { it.dateAdded }
                        }
                        Column(Modifier.fillMaxSize()) {
                            Row(
                                Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                TextButton(onClick = { selectedAlbum = null }) {
                                    Text("← Albums", fontSize = 12.sp, maxLines = 1)
                                }
                                Text(
                                    when (selectedAlbum) {
                                        "__favorites__" -> "Favorites"
                                        "__recycle_bin__" -> "Recycle Bin"
                                        else -> galleryAlbumDisplayName(selectedAlbum.orEmpty(), vaultImportTargetFolder)
                                    },
                                    modifier = Modifier.weight(1f),
                                    color = Color(0xFF17243A),
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                if (selectedAlbum != "__recycle_bin__") TextButton(
                                    onClick = {
                                        sortOrder = when (sortOrder) {
                                            "Newest" -> "Oldest"
                                            "Oldest" -> "Name"
                                            else -> "Newest"
                                        }
                                    }
                                ) {
                                    Text(
                                        when (sortOrder) {
                                            "Newest" -> "Newest first"
                                            "Oldest" -> "Oldest first"
                                            else -> "Name A-Z"
                                        },
                                        color = MaterialTheme.colorScheme.primary,
                                        fontSize = 11.sp,
                                        maxLines = 1
                                    )
                                }
                            }
                            if (sortedAlbumMedia.isEmpty()) {
                                val albumLoading = if (selectedAlbum == "__recycle_bin__") !trashMediaLoaded else !mediaLoaded
                                if (albumLoading) {
                                    GalleryLoadingState()
                                } else {
                                    GalleryEmptyState(when {
                                        searchQuery.isNotBlank() -> "No matching items found"
                                        selectedAlbum == "__favorites__" -> "No favorite photos or videos yet"
                                        selectedAlbum == "__recycle_bin__" -> "Recycle Bin is empty"
                                        else -> "This album has no accessible media"
                                    })
                                }
                            } else {
                                DeviceMediaGrid(
                                    media = sortedAlbumMedia,
                                    videoImageLoader = videoImageLoader,
                                    selectionMode = selectionMode,
                                    selectedKeys = selectedMediaKeys,
                                    onItemClick = { item ->
                                        val key = item.mediaKey
                                        if (selectionMode) selectedMediaKeys = if (key in selectedMediaKeys) selectedMediaKeys - key else selectedMediaKeys + key
                                        else { previewItems = sortedAlbumMedia; previewItem = item }
                                    },
                                    onItemLongClick = { item ->
                                        val key = item.mediaKey
                                        selectionMode = true
                                        selectedMediaKeys = selectedMediaKeys + key
                                    },
                                    onRename = requestRename,
                                    onDelete = { item -> requestTrash(listOf(item)) },
                                    onRestore = { item -> requestRestore(listOf(item)) },
                                    onPermanentDelete = { item -> requestPermanentDelete(listOf(item)) }
                                )
                            }
                        }
                    } else {
                        // MediaStore album groups are the folders this app can enumerate without broad storage access.

                        LazyVerticalGrid(
                            columns = GridCells.Adaptive(minSize = 160.dp),
                            modifier = Modifier.fillMaxSize(),
                            contentPadding = androidx.compose.foundation.layout.PaddingValues(start = 10.dp, top = 8.dp, end = 10.dp, bottom = 12.dp),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            item(key = "favorites-virtual-folder") {
                                Card(
                                    modifier = Modifier.fillMaxWidth().clickable {
                                        selectedAlbum = "__favorites__"
                                        selectedMediaKeys = VaultGallerySelectionPolicy.selectionAfterAlbumNavigation(
                                            selectedMediaKeys,
                                            preserveForVaultImport = vaultImportMode
                                        )
                                    },
                                    shape = RoundedCornerShape(16.dp),
                                    colors = CardDefaults.cardColors(containerColor = Color(0xFFFFEEF1)),
                                    elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
                                ) {
                                    Box(
                                        Modifier.fillMaxWidth().aspectRatio(1.25f).background(Color(0xFFFFDCE3)),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Icon(Icons.Default.Favorite, contentDescription = null, tint = Color(0xFFE34B67), modifier = Modifier.size(48.dp))
                                    }
                                    Column(Modifier.fillMaxWidth().padding(10.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                        Text("Favorites", color = Color(0xFF17243A), fontSize = 13.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        Text("${albumFavorites.size} items", color = Color(0xFF536176), fontSize = 10.sp)
                                        Text(formatGallerySize(albumFavorites.sumOf { it.sizeBytes }).ifBlank { "Favorites" }, color = Color(0xFF5B6B82), fontSize = 10.sp, maxLines = 1)
                                    }
                                }
                            }
                            gridItems(albums, key = { it.first }) { albumEntry ->
                                val albumName = albumEntry.first
                                val albumItems = albumEntry.second
                                val folderKey = albumName.lowercase()
                                val folderTint = when {
                                    "camera" in folderKey -> MaterialTheme.colorScheme.primaryContainer
                                    "download" in folderKey -> Color(0xFFE4F7EE)
                                    "screenshot" in folderKey -> Color(0xFFE8F4FF)
                                    albumItems.all { it.isVideo } -> Color(0xFFF1E8FF)
                                    "whatsapp" in folderKey -> Color(0xFFFFF0E3)
                                    else -> Color(0xFFFFF0F3)
                                }
                                val folderIcon = when {
                                    "camera" in folderKey -> Icons.Default.CameraAlt
                                    "download" in folderKey -> Icons.Default.Download
                                    "screenshot" in folderKey -> Icons.Default.Image
                                    albumItems.all { it.isVideo } -> Icons.Default.VideoLibrary
                                    else -> Icons.Default.Folder
                                }
                                Card(
                                    modifier = Modifier.fillMaxWidth().clickable {
                                        selectedAlbum = albumName
                                        selectedMediaKeys = VaultGallerySelectionPolicy.selectionAfterAlbumNavigation(
                                            selectedMediaKeys,
                                            preserveForVaultImport = vaultImportMode
                                        )
                                    },
                                    shape = RoundedCornerShape(16.dp),
                                    colors = CardDefaults.cardColors(containerColor = folderTint),
                                    elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
                                ) {
                                    val coverItem = albumItems.firstOrNull()
                                    if (coverItem != null && !coverItem.isAudio) {
                                        AsyncImage(
                                            model = if (coverItem.isVideo) ImageRequest.Builder(context).data(coverItem.uri).videoFrameMillis(1_000).crossfade(true).build() else coverItem.uri,
                                            imageLoader = videoImageLoader,
                                            contentDescription = "$albumName album cover",
                                            contentScale = ContentScale.Crop,
                                            modifier = Modifier.fillMaxWidth().aspectRatio(1.25f)
                                        )
                                    } else {
                                        Box(
                                            Modifier.fillMaxWidth().aspectRatio(1.25f).background(Color.White.copy(alpha = .82f)),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            Icon(
                                                if (coverItem?.isAudio == true) Icons.Default.MusicNote else folderIcon,
                                                contentDescription = null,
                                                tint = if (coverItem?.isAudio == true) Color(0xFF2878C8) else Color(0xFFE59A2F),
                                                modifier = Modifier.size(48.dp)
                                            )
                                        }
                                    }
                                    Column(Modifier.fillMaxWidth().padding(10.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                        Text(
                                            galleryAlbumDisplayName(albumName, vaultImportTargetFolder),
                                            color = Color(0xFF17243A),
                                            fontSize = 13.sp,
                                            fontWeight = FontWeight.Bold,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        Text("${albumItems.size} items", color = Color(0xFF536176), fontSize = 10.sp)
                                        Text(formatGallerySize(albumItems.sumOf { it.sizeBytes }).ifBlank { "Media folder" }, color = Color(0xFF5B6B82), fontSize = 10.sp, maxLines = 1)
                                    }
                                }
                            }
                            if (!vaultImportMode) {
                                item(key = "recycle-bin-virtual-folder") {
                                    Card(
                                        modifier = Modifier.fillMaxWidth().clickable {
                                            selectedAlbum = "__recycle_bin__"
                                            selectedMediaKeys = emptySet()
                                        },
                                        shape = RoundedCornerShape(16.dp),
                                        colors = CardDefaults.cardColors(containerColor = Color(0xFFFFF1E8)),
                                        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
                                    ) {
                                        Box(
                                            Modifier.fillMaxWidth().aspectRatio(1.25f).background(Color(0xFFFFE3D2)),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            Icon(Icons.Default.Delete, contentDescription = null, tint = Color(0xFFD66A32), modifier = Modifier.size(48.dp))
                                        }
                                        Column(Modifier.fillMaxWidth().padding(10.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                            Text("Recycle Bin", color = Color(0xFF17243A), fontSize = 13.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                            Text("${albumTrash.size} items", color = Color(0xFF536176), fontSize = 10.sp)
                                            Text(formatGallerySize(albumTrash.sumOf { it.sizeBytes }).ifBlank { "Recycle Bin" }, color = Color(0xFF5B6B82), fontSize = 10.sp, maxLines = 1)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    if (!isLiveAppLocked()) previewItem?.let { item ->
        SharedMediaPreviewDialog(
            source = PreviewMediaSource.UriSource(item.uri),
            displayName = item.name,
            previousSource = previewItems.getOrNull(previewItems.indexOfFirst { it.uri == item.uri } - 1)
                ?.let { PreviewMediaSource.UriSource(it.uri) },
            nextSource = previewItems.getOrNull(previewItems.indexOfFirst { it.uri == item.uri } + 1)
                ?.let { PreviewMediaSource.UriSource(it.uri) },
            onDismiss = { previewItem = null },
            isInRecycleBin = item.isTrashed,
            onRename = if (item.isTrashed) null else ({ requestRename(item) }),
            // The action target is the same item that supplies the current preview source.
            onDelete = {
                if (item.isTrashed) requestPermanentDelete(listOf(item))
                else requestTrash(listOf(item))
            },
            onRestore = { requestRestore(listOf(item)) },
            onSwipeNext = {
                val index = previewItems.indexOfFirst { it.uri == item.uri }
                previewItems.getOrNull(index + 1)?.let { previewItem = it }
            },
            onSwipePrevious = {
                val index = previewItems.indexOfFirst { it.uri == item.uri }
                previewItems.getOrNull(index - 1)?.let { previewItem = it }
            },
            onShare = {
                runCatching {
                    val mime = context.contentResolver.getType(item.uri) ?: when { item.isVideo -> "video/*"; item.isAudio -> "audio/*"; else -> "image/*" }
                    val send = Intent(Intent.ACTION_SEND).apply {
                        type = mime
                        putExtra(Intent.EXTRA_STREAM, item.uri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    context.startActivity(Intent.createChooser(send, "Share ${item.name}"))
                }.onFailure { galleryActionMessage = "Unable to share this file: ${it.message}" }
            },
            isFavorite = item.uri.toString() in favoriteUris,
            onFavorite = {
                val prefs = context.getSharedPreferences("gallery_favorites", Context.MODE_PRIVATE)
                val key = item.uri.toString()
                val favorite = key !in favoriteUris
                prefs.edit().apply {
                    if (favorite) putBoolean(key, true) else remove(key)
                }.apply()
                refreshKey++
                galleryActionMessage = if (favorite) "Added to Favorites. The original file stays in its current folder." else "Removed from Favorites. The original file stays in its current folder."
            },
            onEdit = {
                runCatching {
                    val mime = context.contentResolver.getType(item.uri) ?: when { item.isVideo -> "video/*"; item.isAudio -> "audio/*"; else -> "image/*" }
                    val edit = Intent(Intent.ACTION_EDIT).apply {
                        setDataAndType(item.uri, mime)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                    }
                    context.startActivity(Intent.createChooser(edit, "Edit ${item.name}"))
                }.onFailure { galleryActionMessage = "No compatible editor was found: ${it.message}" }
            },
            onCopy = { launchGalleryFolderPicker(item, "Copy") },
            onMove = { launchGalleryFolderPicker(item, "Move") },
            isHideInProgress = item.uri.toString() in hideInProgressUris,
            onHide = {
                val sourceKey = item.uri.toString()
                if (sourceKey !in hideInProgressUris) {
                    hideInProgressUris = hideInProgressUris + sourceKey
                    scope.launch {
                        try {
                    if (com.habib.storage.vault.VaultGalleryHidePolicy.canRequestOriginalRemoval(vaultImportFactory.isGallerySourceVerified(item.uri))) {
                        // The original may be removed only after the encrypted Vault object
                        // and its catalogue entry were committed successfully on Vault unlock.
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                            // Guard before begin/save: a block touches
                            // neither the verified proof nor the original.
                            if (!guardGalleryConsentLaunch("vault_move")) {
                                galleryActionMessage = joinGalleryMessages(
                                    galleryActionMessage,
                                    "The verified Vault copy is safe and its Gallery proof was not touched; tap Hide again once the previous request is resolved."
                                )
                            } else if (galleryLaunchBlockedByLock(
                                    "The app locked before the removal request could open, so the Gallery original was not removed. The verified Vault copy is safe and its Gallery proof was not touched; unlock and tap Hide again."
                                )
                            ) {
                                // Locked during async work: no begin,
                                // save or launch; proof stays intact.
                            } else {
                            var attemptedToken: String? = null
                            val previousTargets = pendingTrashTargets
                            val previousAction = pendingTrashAction
                            runCatching {
                                require(item.uri.scheme == "content" && item.uri.authority == MediaStore.AUTHORITY) {
                                    "This item is not a MediaStore file. Android cannot authorize its removal through the Gallery delete screen."
                                }
                                val pending = MediaStore.createDeleteRequest(
                                    context.contentResolver,
                                    listOf(item.uri)
                                )
                                pendingTrashTargets = listOf(item)
                                pendingTrashAction = "vault_move"
                                val consentToken = beginGallerySystemDialog("device-gallery-vault-move")
                                    ?: error("The previous Android picker is still active. Finish it before removing the original.")
                                attemptedToken = consentToken
                                GalleryPendingConsentStore(context).save(
                                    pendingTrashTargets.map { it.uri }, "vault_move", consentToken
                                )
                                galleryActionMessage = "The encrypted Vault copy has been verified. Approve Android's request to remove the Gallery original."
                                trashActionLauncher.launch(IntentSenderRequest.Builder(pending.intentSender).build())
                            }.onFailure {
                                val consentToken = attemptedToken
                                if (attemptedToken == null) {
                                    pendingTrashTargets = previousTargets
                                    pendingTrashAction = previousAction
                                } else {
                                    pendingTrashTargets = emptyList()
                                    pendingTrashAction = null
                                }
                                persistGalleryLaunchFailure(
                                    "The verified Vault copy is safe. Android could not open the removal approval, so this attempt did not remove the original: ${it.message ?: "Unknown error"}. Check Gallery for the original's current state.",
                                    consentToken,
                                    "The saved Vault-move request could not be discarded; it will be verified and reported when Gallery is reopened.",
                                    clearRecord = {
                                        consentToken == null ||
                                            GalleryPendingConsentStore(context)
                                                .clear(consentToken)
                                    },
                                    commitSession = {
                                        if (consentToken != null) {
                                            commitGallerySystemDialog(
                                                "device-gallery-vault-move",
                                                consentToken, true
                                            )
                                            galleryConsentCallbackStale = false
                                        }
                                    }
                                )
                            }
                            }
                        } else {
                            galleryActionMessage = "The encrypted Vault copy is verified. Android 11 or newer is required to request removal of the Gallery original; it has been kept."
                        }
                    } else if (vaultImportFactory.isGallerySourcePending(item.uri)) {
                        galleryActionMessage = "This file is already queued for encrypted Vault import. Unlock Private Vault and let the import finish; the Gallery original will stay until verification succeeds."
                    } else {
                        val result = withContext(Dispatchers.IO) {
                            runCatching {
                                val input = context.contentResolver.openInputStream(item.uri)
                                    ?: throw IllegalStateException("Cannot read the selected media.")
                                input.use { source ->
                                    vaultImportFactory.enqueueLockedImport(
                                        source = source,
                                        displayName = item.name,
                                        mimeType = context.contentResolver.getType(item.uri),
                                        isVideo = item.isVideo,
                                        isAudio = item.isAudio,
                                        sourceUri = item.uri
                                    )
                                }
                            }
                        }
                        result.onSuccess {
                            galleryActionMessage = "Encrypted transfer queued safely. The original remains in Gallery. Unlock Private Vault to import and verify the copy, then tap Hide again to approve removal of the original."
                        }.onFailure {
                            galleryActionMessage = "Vault transfer could not be queued. The original file has not been deleted. ${it.message ?: ""}"
                        }
                    }
                        } finally {
                            hideInProgressUris = hideInProgressUris - sourceKey
                        }
                    }
                }
            },
            onWallpaper = {
                runCatching {
                    val wallpaper = Intent(Intent.ACTION_ATTACH_DATA).apply {
                        setDataAndType(item.uri, "image/*")
                        putExtra("mimeType", "image/*")
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    context.startActivity(Intent.createChooser(wallpaper, "Set as wallpaper"))
                }.onFailure { galleryActionMessage = "Unable to open wallpaper selection: ${it.message}" }
            }
        )
    }
   galleryActionMessage?.let { message ->
        AlertDialog(
            onDismissRequest = { galleryActionMessage = null },
            title = { Text("Gallery") },
            text = { Text(message) },
            confirmButton = { TextButton(onClick = { galleryActionMessage = null }) { Text("OK") } }
        )
    }
    if (showRenameDialog) {
        AlertDialog(
            onDismissRequest = {
                showRenameDialog = false
                pendingRenameItem = null
                renameError = null
            },
            title = { Text("Rename file") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedTextField(
                        value = renameInput,
                        onValueChange = { renameInput = it; renameError = null },
                        singleLine = true,
                        label = { Text("File name") },
                        supportingText = { Text("The original file extension will be preserved.") }
                    )
                    renameError?.let { Text(it, color = MaterialTheme.colorScheme.error, fontSize = 12.sp) }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val item = pendingRenameItem
                    if (item != null) {
                        val normalized = runCatching { normalizeGalleryRename(item.name, renameInput) }
                        normalized.onFailure { renameError = it.message ?: "Invalid file name." }
                        normalized.onSuccess { newName ->
                            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
                                renameError = "Renaming media requires Android 11 or newer."
                            } else {
                                var attemptedToken: String? = null
                                // Corrupt record: clear + report here
                                // instead of wedging every rename.
                                if (GalleryPendingOperationStore(context).hasCorruptRecord()) {
                                    val cleared = reportCorruptGalleryRecord("Gallery operation") {
                                        GalleryPendingOperationStore(context)
                                            .clearCorruptRecord()
                                    }
                                    releaseExpiredGalleryOperationSlotAfterCorruptClear(cleared)
                                    renameError =
                                        "A previous Gallery operation could not be verified. Tap Continue again to rename."
                                } else runCatching {
                                    check(GalleryPendingOperationStore(context).readAny() == null) {
                                        "A previous Gallery operation is still pending. Wait for its result before renaming."
                                    }
                                    val request = MediaStore.createWriteRequest(
                                        context.contentResolver,
                                        listOf(item.uri)
                                    )
                                    val operationToken = beginGallerySystemDialog("device-gallery-rename")
                                        ?: error("The previous Android picker is still active. Finish it before renaming.")
                                    attemptedToken = operationToken
                                    GalleryPendingOperationStore(context).save(
                                        item.toPendingOperation(
                                            operation = "rename",
                                            token = operationToken,
                                            startedAt = gallerySystemDialogStartedAt,
                                            screenOffGeneration = gallerySystemDialogScreenOffAtStart,
                                            newName = newName
                                        )
                                    )
                                    renamePermissionLauncher.launch(
                                        IntentSenderRequest.Builder(request.intentSender).build()
                                    )
                                    showRenameDialog = false
                                    pendingRenameItem = null
                                }.onFailure {
                                    val failedToken = attemptedToken
                                    val report =
                                        "Could not request rename permission: ${it.message ?: "Unknown error"}"
                                    val already =
                                        galleryNoticeAlreadyReported(
                                            failedToken, report
                                        )
                                    val noticeSaved = appendGalleryExpiredNoticeOnce(
                                        report, failedToken
                                    )
                                    val clearNote = when {
                                        failedToken == null -> null
                                        !noticeSaved ->
                                            "This outcome could not be saved, so the saved rename record was kept and will be reported again when Gallery is reopened."
                                        !GalleryPendingOperationStore(context)
                                                .clear("rename", failedToken) ->
                                            "The saved rename record could not be discarded; it will be reported again when Gallery is reopened."
                                        else -> null
                                    }
                                    val clearNoteSaved = clearNote == null ||
                                        appendGalleryExpiredNoticeOnce(
                                            clearNote,
                                            failedToken?.let { it + ":clear" }
                                        )
                                    if (failedToken != null && noticeSaved &&
                                        clearNoteSaved
                                    ) {
                                        commitGallerySystemDialog(
                                            "device-gallery-rename", failedToken,
                                            noticeSaved
                                        )
                                        galleryConsentCallbackStale = false
                                    }
                                    renameError = joinGalleryMessages(
                                        if (already) null else report,
                                        clearNote
                                    )
                                }
                            }
                        }
                    }
                }) { Text("Continue") }
            },
            dismissButton = {
                TextButton(onClick = {
                    showRenameDialog = false
                    pendingRenameItem = null
                    renameError = null
                }) { Text("Cancel") }
            }
        )
    }
    if (pendingDeleteConfirmationAction != null) {
        val isPermanent = pendingDeleteConfirmationAction == "permanent"
        AlertDialog(
            onDismissRequest = { cancelGalleryDeleteConfirmation() },
            title = { Text(if (isPermanent) "Delete permanently?" else "Delete selected files?") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        if (isPermanent) {
                            "Are you sure you want to permanently delete ${pendingDeleteConfirmationTargets.size} selected file(s)? This cannot be undone."
                        } else {
                            "Are you sure you want to delete ${pendingDeleteConfirmationTargets.size} selected file(s)?"
                        }
                    )
                    Text(
                        pendingDeleteConfirmationTargets.take(8).joinToString("\n") { "• ${it.name}" },
                        color = Color(0xFF536176), fontSize = 12.sp, maxLines = 8,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (pendingDeleteConfirmationTargets.size > 8) {
                        Text("and ${pendingDeleteConfirmationTargets.size - 8} more file(s)", color = Color(0xFF536176), fontSize = 11.sp)
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = confirmDeleteAction) {
                    Text(if (isPermanent) "Yes, delete" else "Yes")
                }
            },
            dismissButton = {
                TextButton(onClick = { cancelGalleryDeleteConfirmation() }) {
                    Text("No")
                }
            }
        )
    }
    if (showDeleteUnavailable) {
        AlertDialog(
            onDismissRequest = { showDeleteUnavailable = false },
            title = { Text("Recycle Bin is not available") },
            text = { Text("Moving items to Recycle Bin and restoring them requires Android 11 or newer. Your files have not been deleted.") },
            confirmButton = { TextButton(onClick = { showDeleteUnavailable = false }) { Text("OK") } }
        )
    }
    }

@Composable
@OptIn(ExperimentalFoundationApi::class)
private fun DeviceMediaGrid(
    media: List<DeviceMediaItem>,
    videoImageLoader: ImageLoader,
    selectionMode: Boolean,
    selectedKeys: Set<String>,
    onItemClick: (DeviceMediaItem) -> Unit,
    onItemLongClick: (DeviceMediaItem) -> Unit,
    onRename: (DeviceMediaItem) -> Unit,
    onDelete: (DeviceMediaItem) -> Unit,
    onRestore: (DeviceMediaItem) -> Unit,
    onPermanentDelete: (DeviceMediaItem) -> Unit
) {
    val context = LocalContext.current
    LazyVerticalGrid(
        columns = GridCells.Fixed(3),
        modifier = Modifier.fillMaxSize(),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(start = 5.dp, top = 6.dp, end = 5.dp, bottom = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        media.groupBy { item ->
            val calendar = java.util.Calendar.getInstance().apply { timeInMillis = item.dateAdded * 1000L }
            "${calendar.get(java.util.Calendar.YEAR)}-${calendar.get(java.util.Calendar.MONTH)}"
        }.forEach { (monthKey, monthItems) ->
            item(span = { GridItemSpan(maxLineSpan) }) {
                val first = monthItems.first()
                val calendar = java.util.Calendar.getInstance().apply { timeInMillis = first.dateAdded * 1000L }
                val monthTitle = java.text.SimpleDateFormat("MMMM yyyy", java.util.Locale.getDefault()).format(calendar.time)
                Text(monthTitle, modifier = Modifier.fillMaxWidth().padding(start = 5.dp, top = 10.dp, bottom = 5.dp),
                    color = Color(0xFF17243A), fontSize = 14.sp, fontWeight = FontWeight.Bold)
            }
            gridItems(monthItems, key = { it.mediaKey }) { item ->
                val key = item.mediaKey
                val selected = key in selectedKeys
                var actionsExpanded by remember(item.uri) { mutableStateOf(false) }
                Box(Modifier.fillMaxWidth().aspectRatio(1f).clip(RoundedCornerShape(9.dp))
                    .background(Color(0xFFE8EEF7)).combinedClickable(
                        onClick = { onItemClick(item) },
                        onLongClick = { onItemLongClick(item) }
                    )) {
                    if (item.isVideo) {
                        AsyncImage(model = ImageRequest.Builder(context).data(item.uri).videoFrameMillis(1_000).crossfade(true).build(),
                            imageLoader = videoImageLoader, contentDescription = item.name,
                            modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                        Icon(Icons.Default.VideoLibrary, "Video", tint = Color.White,
                            modifier = Modifier.align(Alignment.TopStart).padding(6.dp)
                                .background(Color(0x99000000), RoundedCornerShape(20.dp)).padding(4.dp))
                    } else if (item.isAudio) {
                        Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center) {
                            Icon(Icons.Default.Collections, contentDescription = "Audio", tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(42.dp))
                            Text("AUDIO", color = Color(0xFF536176), fontSize = 10.sp, fontWeight = FontWeight.Bold)
                        }
                    } else {
                        AsyncImage(model = item.uri, contentDescription = item.name,
                            modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                    }
                    Row(
                        Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                            .background(Color(0xCC101010))
                            .padding(horizontal = 6.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Text(
                            item.name,
                            color = Color.White,
                            fontSize = 10.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        if (item.isVideo && (item.durationMs ?: 0L) > 0L) {
                            Text(
                                formatGalleryDuration(item.durationMs!!),
                                color = Color.White,
                                fontSize = 10.sp,
                                maxLines = 1
                            )
                        }
                    }
                    if (selectionMode) Box(Modifier.align(Alignment.TopEnd).padding(5.dp).size(24.dp)
                        .clip(CircleShape).background(if (selected) MaterialTheme.colorScheme.primary else Color(0x99000000)),
                        contentAlignment = Alignment.Center) {
                        Text(if (selected) "✓" else "○", color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                    } else {
                        Box(Modifier.align(Alignment.TopEnd).padding(3.dp)) {
                            IconButton(
                                onClick = { actionsExpanded = true },
                                modifier = Modifier.size(30.dp).background(Color(0x99000000), CircleShape)
                            ) {
                                Icon(Icons.Default.MoreVert, contentDescription = "File actions", tint = Color.White)
                            }
                            DropdownMenu(
                                expanded = actionsExpanded,
                                onDismissRequest = { actionsExpanded = false }
                            ) {
                                if (item.isTrashed) {
                                    DropdownMenuItem(
                                        text = { Text("Restore") },
                                        onClick = { actionsExpanded = false; onRestore(item) }
                                    )
                                    DropdownMenuItem(
                                        text = { Text("Delete permanently") },
                                        onClick = { actionsExpanded = false; onPermanentDelete(item) }
                                    )
                                } else {
                                    DropdownMenuItem(
                                        text = { Text("Rename") },
                                        onClick = { actionsExpanded = false; onRename(item) }
                                    )
                                    DropdownMenuItem(
                                        text = { Text("Delete") },
                                        onClick = { actionsExpanded = false; onDelete(item) }
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun GalleryLoadingState() {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        CircularProgressIndicator(color = MaterialTheme.colorScheme.primary)
    }
}

@Composable
private fun GalleryEmptyState(message: String) {
    Column(
        Modifier.fillMaxSize().padding(28.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Icon(Icons.Default.Collections, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.height(54.dp))
        Text(message, color = Color(0xFF17243A), fontWeight = FontWeight.SemiBold)
        Text("Media on your device will appear here.", color = Color(0xFF5B6B82), fontSize = 12.sp)
    }
}

private fun galleryPermissions(): Array<String> = when {
    Build.VERSION.SDK_INT >= 34 -> arrayOf(
        Manifest.permission.READ_MEDIA_IMAGES,
        Manifest.permission.READ_MEDIA_VIDEO,
        Manifest.permission.READ_MEDIA_AUDIO,
        Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED
    )
    Build.VERSION.SDK_INT >= 33 -> arrayOf(
        Manifest.permission.READ_MEDIA_IMAGES,
        Manifest.permission.READ_MEDIA_VIDEO,
        Manifest.permission.READ_MEDIA_AUDIO
    )
    else -> arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
}

private fun hasGalleryAccess(context: Context): Boolean {
    if (Build.VERSION.SDK_INT >= 34) {
        return ContextCompat.checkSelfPermission(context, Manifest.permission.READ_MEDIA_IMAGES) == PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.READ_MEDIA_VIDEO) == PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.READ_MEDIA_AUDIO) == PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED) == PackageManager.PERMISSION_GRANTED
    }
    if (Build.VERSION.SDK_INT >= 33) {
        return ContextCompat.checkSelfPermission(context, Manifest.permission.READ_MEDIA_IMAGES) == PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.READ_MEDIA_VIDEO) == PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.READ_MEDIA_AUDIO) == PackageManager.PERMISSION_GRANTED
    }
    return ContextCompat.checkSelfPermission(context, Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
}

private fun hasFullGalleryAccess(context: Context): Boolean {
    if (Build.VERSION.SDK_INT >= 33) {
        return ContextCompat.checkSelfPermission(context, Manifest.permission.READ_MEDIA_IMAGES) == PackageManager.PERMISSION_GRANTED &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.READ_MEDIA_VIDEO) == PackageManager.PERMISSION_GRANTED &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.READ_MEDIA_AUDIO) == PackageManager.PERMISSION_GRANTED
    }
    return ContextCompat.checkSelfPermission(context, Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
}

private fun queryDeviceMedia(context: Context, onlyTrashed: Boolean = false): List<DeviceMediaItem> {
    val resolver = context.contentResolver
    val result = mutableListOf<DeviceMediaItem>()
    fun readCollection(collection: Uri, isVideo: Boolean, isAudio: Boolean = false) {
        val columns = buildList {
            add(MediaStore.MediaColumns._ID)
            add(MediaStore.MediaColumns.DISPLAY_NAME)
            add(MediaStore.MediaColumns.SIZE)
            add(MediaStore.MediaColumns.DATE_ADDED)
            add(if (isAudio) MediaStore.Audio.Media.ALBUM else MediaStore.Images.Media.BUCKET_DISPLAY_NAME)
            if (isVideo) add(MediaStore.Video.Media.DURATION)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) add(MediaStore.MediaColumns.IS_TRASHED)
        }.toTypedArray()
        try {
            val cursor = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val queryArgs = Bundle().apply {
                    putInt(
                        MediaStore.QUERY_ARG_MATCH_TRASHED,
                        if (onlyTrashed) MediaStore.MATCH_ONLY else MediaStore.MATCH_EXCLUDE
                    )
                }
                resolver.query(collection, columns, queryArgs, null)
            } else if (!onlyTrashed) {
                resolver.query(
                    collection, columns, null, null,
                    "${MediaStore.MediaColumns.DATE_ADDED} DESC"
                )
            } else null
            cursor?.use { cursor ->
                val idIndex = cursor.getColumnIndex(MediaStore.MediaColumns._ID)
                if (idIndex < 0) return@use
                val nameIndex = cursor.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
                val sizeIndex = cursor.getColumnIndex(MediaStore.MediaColumns.SIZE)
                val dateIndex = cursor.getColumnIndex(MediaStore.MediaColumns.DATE_ADDED)
                val albumIndex = cursor.getColumnIndex(if (isAudio) MediaStore.Audio.Media.ALBUM else MediaStore.Images.Media.BUCKET_DISPLAY_NAME)
                val durationIndex = if (isVideo) cursor.getColumnIndex(MediaStore.Video.Media.DURATION) else -1
                val trashedIndex = cursor.getColumnIndex(MediaStore.MediaColumns.IS_TRASHED)
                while (cursor.moveToNext()) {
                    val id = cursor.getLong(idIndex)
                    result += DeviceMediaItem(
                        id = id,
                        uri = Uri.withAppendedPath(collection, id.toString()),
                        name = if (nameIndex >= 0) cursor.getString(nameIndex) ?: "Untitled" else "Untitled",
                        album = if (albumIndex >= 0) cursor.getString(albumIndex) ?: "Unknown album" else "Unknown album",
                        sizeBytes = if (sizeIndex >= 0) cursor.getLong(sizeIndex) else 0L,
                        dateAdded = if (dateIndex >= 0) cursor.getLong(dateIndex) else 0L,
                        isVideo = isVideo,
                        isAudio = isAudio,
                        isTrashed = trashedIndex >= 0 && cursor.getInt(trashedIndex) != 0,
                        durationMs = if (durationIndex >= 0 && !cursor.isNull(durationIndex))
                            cursor.getLong(durationIndex).takeIf { it > 0L } else null
                    )
                }
            }
        } catch (_: SecurityException) {
            // Keep results from the other media type if only one permission is granted.
        } catch (_: IllegalArgumentException) {
            // A provider-specific unsupported column must not hide the other collection.
        }
    }

    // The synthetic external volume includes all attached external storage volumes.
    val images = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
    } else MediaStore.Images.Media.EXTERNAL_CONTENT_URI
    val videos = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
    } else MediaStore.Video.Media.EXTERNAL_CONTENT_URI

    readCollection(images, false)
    readCollection(videos, true)
    val audio = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
    } else MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
    readCollection(audio, false, true)
    return result.distinctBy { it.uri }.sortedByDescending { it.dateAdded }
}

internal data class DeviceStorageOverview(
    val totalBytes: Long,
    val usedBytes: Long,
    val freeBytes: Long,
    val photoBytes: Long,
    val videoBytes: Long,
    val audioBytes: Long,
    val documentBytes: Long,
    val hasFullMediaAccess: Boolean
)

internal fun queryPhoneStorageOverview(context: Context): DeviceStorageOverview {
    val storagePath = Environment.getExternalStorageDirectory().absolutePath
    val stat = StatFs(storagePath)
    val total = stat.totalBytes.coerceAtLeast(0L)
    val free = stat.availableBytes.coerceIn(0L, total)
    val media = if (hasGalleryAccess(context)) queryDeviceMedia(context) else emptyList()
    return DeviceStorageOverview(
        totalBytes = total,
        usedBytes = (total - free).coerceAtLeast(0L),
        freeBytes = free,
        photoBytes = media.filter { !it.isVideo && !it.isAudio }.sumOf { it.sizeBytes.coerceAtLeast(0L) },
        videoBytes = media.filter { it.isVideo }.sumOf { it.sizeBytes.coerceAtLeast(0L) },
        audioBytes = media.filter { it.isAudio }.sumOf { it.sizeBytes.coerceAtLeast(0L) },
        documentBytes = if (hasDocumentsAccess(context)) queryDeviceDocuments(context).sumOf { it.sizeBytes.coerceAtLeast(0L) } else 0L,
        hasFullMediaAccess = hasFullGalleryAccess(context)
    )
}


internal data class DocumentMediaItem(
    val uri: Uri,
    val name: String,
    val sizeBytes: Long,
    val dateModified: Long,
    val mimeType: String
)

internal val SUPPORTED_DOCUMENT_MIME_TYPES = setOf(
    "application/pdf",
    "application/msword",
    "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
    "application/vnd.ms-excel",
    "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
    "application/vnd.ms-powerpoint",
    "application/vnd.openxmlformats-officedocument.presentationml.presentation",
    "text/plain",
    "text/csv",
    "application/csv",
    "application/zip",
    "application/x-zip-compressed",
    "application/x-rar-compressed",
    "application/vnd.rar",
    "application/x-7z-compressed",
    "application/rtf",
    "application/vnd.oasis.opendocument.text",
    "application/vnd.oasis.opendocument.spreadsheet",
    "application/vnd.oasis.opendocument.presentation"
)

internal fun isSupportedDocumentMimeType(mimeType: String?): Boolean =
    mimeType?.let { it.substringBefore(';').trim().lowercase(java.util.Locale.ROOT) in SUPPORTED_DOCUMENT_MIME_TYPES } == true

internal fun resolveGalleryInitialTab(startInAlbums: Boolean, initialTab: String): String {
    if (startInAlbums) return "Albums"
    return initialTab.takeIf { it in setOf("Photos", "Videos", "Audio", "Albums", "Files", "Apps") } ?: "Photos"
}

internal fun sumDocumentBytes(fileSizes: Iterable<Long>): Long =
    fileSizes.sumOf { it.coerceAtLeast(0L) }

internal fun queryDeviceDocuments(context: Context): List<DocumentMediaItem> {
    val resolver = context.contentResolver
    val collection = MediaStore.Files.getContentUri("external")
    val projection = arrayOf(
        MediaStore.MediaColumns._ID,
        MediaStore.MediaColumns.DISPLAY_NAME,
        MediaStore.MediaColumns.SIZE,
        MediaStore.MediaColumns.DATE_MODIFIED,
        MediaStore.MediaColumns.MIME_TYPE
    )
    return try {
        resolver.query(
            collection,
            projection,
            null,
            null,
            "${MediaStore.MediaColumns.DATE_MODIFIED} DESC"
        )?.use { cursor ->
            val idIndex = cursor.getColumnIndex(MediaStore.MediaColumns._ID)
            val nameIndex = cursor.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
            val sizeIndex = cursor.getColumnIndex(MediaStore.MediaColumns.SIZE)
            val dateIndex = cursor.getColumnIndex(MediaStore.MediaColumns.DATE_MODIFIED)
            val mimeIndex = cursor.getColumnIndex(MediaStore.MediaColumns.MIME_TYPE)
            if (idIndex < 0 || nameIndex < 0 || mimeIndex < 0) return@use emptyList()
            buildList {
                while (cursor.moveToNext()) {
                    val name = cursor.getString(nameIndex) ?: "Untitled document"
                    val providerMime = if (mimeIndex >= 0) cursor.getString(mimeIndex) else null
                    if (!isSupportedDocumentFile(name, providerMime)) continue
                    val id = cursor.getLong(idIndex)
                    add(
                        DocumentMediaItem(
                            uri = ContentUris.withAppendedId(collection, id),
                            name = name,
                            sizeBytes = if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) cursor.getLong(sizeIndex).coerceAtLeast(0L) else 0L,
                            dateModified = if (dateIndex >= 0 && !cursor.isNull(dateIndex)) cursor.getLong(dateIndex).coerceAtLeast(0L) else 0L,
                            mimeType = providerMime?.substringBefore(';')?.trim()?.takeIf { it.isNotBlank() }
                                ?: mimeTypeForDocumentName(name) ?: "application/octet-stream"
                        )
                    )
                }
            }.sortedByDescending { it.dateModified }
        }.orEmpty()
    } catch (_: SecurityException) {
        emptyList()
    } catch (_: IllegalArgumentException) {
        emptyList()
    } catch (_: RuntimeException) {
        emptyList()
    }
}

internal fun hasDocumentsAccess(context: Context): Boolean =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        Environment.isExternalStorageManager()
    } else {
        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_EXTERNAL_STORAGE) ==
            PackageManager.PERMISSION_GRANTED
    }

@Composable
internal fun DocumentsScreen() {
    val context = LocalContext.current
    var hasAccess by remember { mutableStateOf(hasDocumentsAccess(context)) }
    var documents by remember { mutableStateOf<List<DocumentMediaItem>>(emptyList()) }
    var searchQuery by remember { mutableStateOf("") }
    var isLoading by remember { mutableStateOf(false) }
    val refreshScope = rememberCoroutineScope()

    val settingsLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        hasAccess = hasDocumentsAccess(context)
    }
    val legacyPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasAccess = granted && hasDocumentsAccess(context)
    }

    fun requestDocumentsAccess() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val appSettings = Intent(
                android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                Uri.parse("package:${context.packageName}")
            )
            try {
                settingsLauncher.launch(appSettings)
            } catch (_: ActivityNotFoundException) {
                settingsLauncher.launch(Intent(android.provider.Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
            } catch (_: SecurityException) {
                android.widget.Toast.makeText(context, "Unable to open storage access settings.", android.widget.Toast.LENGTH_LONG).show()
            }
        } else {
            legacyPermissionLauncher.launch(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
    }

    LaunchedEffect(hasAccess) {
        if (hasAccess) {
            isLoading = true
            documents = withContext(Dispatchers.IO) { queryDeviceDocuments(context) }
            isLoading = false
        } else {
            documents = emptyList()
        }
    }

    val visibleDocuments = remember(documents, searchQuery) {
        documents.filter { it.name.contains(searchQuery.trim(), ignoreCase = true) }
    }

    Column(Modifier.fillMaxSize().background(Color(0xFFF7F9FC))) {
        Row(
            Modifier.fillMaxWidth().background(Color.White).padding(horizontal = 18.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f)) {
                Text("Documents", color = Color(0xFF17243A), fontSize = 22.sp, fontWeight = FontWeight.Bold)
                Text(
                    if (hasAccess) "${documents.size} files" else "Storage permission required",
                    color = Color(0xFF667085), fontSize = 12.sp
                )
            }
            if (hasAccess) {
                TextButton(onClick = {
                    isLoading = true
                    // Re-query on demand without changing any other app storage permissions.
                    refreshScope.launch {
                        documents = withContext(Dispatchers.IO) { queryDeviceDocuments(context) }
                        isLoading = false
                    }
                }) { Icon(Icons.Default.Refresh, contentDescription = "Refresh") }
            }
        }

        if (!hasAccess) {
            Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(Icons.Default.Description, contentDescription = null, tint = Color(0xFFF59E0B), modifier = Modifier.size(52.dp))
                    Spacer(Modifier.height(12.dp))
                    Text("Allow access to all files", color = Color(0xFF17243A), fontSize = 17.sp, fontWeight = FontWeight.Bold)
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "Habib Storage needs storage access to find supported documents across your phone folders. Photos, videos and audio are not shown here.",
                        color = Color(0xFF667085), fontSize = 13.sp,
                        textAlign = androidx.compose.ui.text.style.TextAlign.Center
                    )
                    Spacer(Modifier.height(16.dp))
                    Button(onClick = { requestDocumentsAccess() }) { Text("Grant storage access") }
                }
            }
        } else {
            OutlinedTextField(
                value = searchQuery,
                onValueChange = { searchQuery = it },
                modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp),
                singleLine = true,
                placeholder = { Text("Search documents") }
            )
            when {
                isLoading -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
                visibleDocuments.isEmpty() -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(
                        if (documents.isEmpty()) "No supported documents found on this device" else "No matching documents",
                        color = Color(0xFF667085), fontSize = 14.sp
                    )
                }
                else -> LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    items(visibleDocuments, key = { it.uri.toString() }) { item ->
                        Card(
                            modifier = Modifier.fillMaxWidth().clickable {
                                val viewIntent = Intent(Intent.ACTION_VIEW).apply {
                                    setDataAndType(item.uri, item.mimeType)
                                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                }
                                try {
                                    context.startActivity(Intent.createChooser(viewIntent, "Open document"))
                                } catch (_: ActivityNotFoundException) {
                                    android.widget.Toast.makeText(context, "No app is available to open this document.", android.widget.Toast.LENGTH_LONG).show()
                                } catch (_: SecurityException) {
                                    android.widget.Toast.makeText(context, "Unable to access this document. Refresh the list and try again.", android.widget.Toast.LENGTH_LONG).show()
                                }
                            },
                            shape = RoundedCornerShape(14.dp),
                            colors = CardDefaults.cardColors(containerColor = Color.White)
                        ) {
                            Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 13.dp), verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Default.Description, contentDescription = null, tint = Color(0xFFF59E0B), modifier = Modifier.size(30.dp))
                                Spacer(Modifier.width(12.dp))
                                Column(Modifier.weight(1f)) {
                                    Text(item.name, color = Color(0xFF17243A), fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text(
                                        "${formatGallerySize(item.sizeBytes).ifBlank { "0 B" }} • " +
                                            if (item.dateModified > 0L) java.text.SimpleDateFormat("MMM d, yyyy", java.util.Locale.getDefault()).format(java.util.Date(item.dateModified * 1000L)) else "Date unavailable",
                                        color = Color(0xFF667085), fontSize = 11.sp
                                    )
                                }
                                Icon(Icons.Default.ChevronRight, contentDescription = null, tint = Color(0xFF98A2B3))
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun formatGallerySize(bytes: Long): String {
    if (bytes <= 0L) return ""
    if (bytes < 1024L) return "${bytes} B"
    val units = listOf("KB", "MB", "GB", "TB")
    var value = bytes.toDouble()
    var index = -1
    do {
        value /= 1024.0
        index++
    } while (value >= 1024.0 && index < units.lastIndex)
    return String.format(java.util.Locale.US, "%.1f %s", value, units[index])
}

/**
 * Truthful outcome for a Gallery pending operation interrupted by process
 * death. Only a confirmed partial destination is removed; an unverifiable
 * destination is kept and reported, never claimed as success.
 */
internal data class GalleryReconcileOutcome(
    val message: String,
    val resumeMoveRemoval: Boolean = false
)

private data class GalleryTargetInfo(
    val name: String?,
    val sizeBytes: Long?,
    // True only when the provider confirms the document no longer exists
    // (empty cursor / FileNotFound), distinct from "could not be checked".
    val missing: Boolean
)

private fun reconcileGalleryPendingOperation(
    context: Context,
    orphan: GalleryPendingOperation,
    resumeCopyDone: Boolean = false
): GalleryReconcileOutcome {
    fun queryTarget(uri: Uri): GalleryTargetInfo = try {
        val cursor = context.contentResolver.query(
            uri,
            arrayOf(
                android.provider.OpenableColumns.DISPLAY_NAME,
                android.provider.OpenableColumns.SIZE
            ),
            null, null, null
        )
        if (cursor == null) {
            GalleryTargetInfo(null, null, missing = false)
        } else {
            cursor.use {
                if (!it.moveToFirst()) {
                    GalleryTargetInfo(null, null, missing = true)
                } else {
                    val nameIndex = it.getColumnIndex(
                        android.provider.OpenableColumns.DISPLAY_NAME
                    )
                    val sizeIndex = it.getColumnIndex(
                        android.provider.OpenableColumns.SIZE
                    )
                    GalleryTargetInfo(
                        name = if (nameIndex >= 0) it.getString(nameIndex) else null,
                        sizeBytes = if (sizeIndex >= 0 && !it.isNull(sizeIndex)) {
                            it.getLong(sizeIndex)
                        } else null,
                        missing = false
                    )
                }
            }
        }
    } catch (failure: java.io.FileNotFoundException) {
        GalleryTargetInfo(null, null, missing = true)
    } catch (cancelled: kotlinx.coroutines.CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        GalleryTargetInfo(null, null, missing = false)
    }

    fun originalState(): GalleryConsentFileState =
        queryGalleryConsentStates(context, listOf(orphan.mediaUri))[orphan.mediaUri]
            ?: GalleryConsentFileState.UNKNOWN

    return when {
        orphan.operation == "rename" &&
            orphan.phase == GalleryPendingOperation.PHASE_AWAITING_CALLBACK ->
            GalleryReconcileOutcome(
                "A previous rename request was interrupted before it was approved. The original file name is unchanged."
            )
        orphan.operation == "rename" -> {
            val target = queryTarget(orphan.mediaUri)
            GalleryReconcileOutcome(
                when {
                    target.missing ->
                        "A previous rename was interrupted and the file no longer exists. Gallery was refreshed."
                    target.name == null ->
                        "A previous rename was interrupted and the file could not be checked. Gallery was refreshed."
                    target.name == orphan.newName ->
                        "A previous rename had completed: the file is now named ${target.name}."
                    else ->
                        "A previous rename did not complete. The file is still named ${target.name}."
                }
            )
        }
        orphan.phase == GalleryPendingOperation.PHASE_AWAITING_CALLBACK ->
            GalleryReconcileOutcome(
                "A previous ${orphan.action?.lowercase() ?: "copy/move"} was interrupted before a destination folder was confirmed. It did not start; the original is unchanged."
            )
        orphan.phase == GalleryPendingOperation.PHASE_COPY_DONE_AWAITING_REMOVAL -> {
            val target = orphan.targetUri?.let { queryTarget(Uri.parse(it)) }
            val targetVerified = target != null && !target.missing &&
                galleryCopyTargetOutcome(
                    orphan.sizeBytes, target.sizeBytes
                ) == GalleryCopyTargetOutcome.COMPLETE
            val state = originalState()
            if (resumeCopyDone && targetVerified &&
                state == GalleryConsentFileState.ACTIVE
            ) {
                GalleryReconcileOutcome(
                    "A previous move's destination copy (${target?.name ?: "copied file"}) was verified complete. Removal of the original will resume for your confirmation.",
                    resumeMoveRemoval = true
                )
            } else {
                GalleryReconcileOutcome(buildString {
                    append("A previous move was interrupted after the destination copy")
                    if (targetVerified) {
                        append(" (${target?.name ?: "copied file"}) was verified")
                    } else if (target?.missing == true) {
                        append(" no longer exists at the destination")
                    } else {
                        append(" could not be verified")
                    }
                    append(". ")
                    when (state) {
                        GalleryConsentFileState.ACTIVE ->
                            append("The original is still in Gallery; delete it manually only if the copy is complete. No further deletion was attempted.")
                        GalleryConsentFileState.TRASHED ->
                            append("The original is already in Recycle Bin. No further deletion was attempted.")
                        GalleryConsentFileState.MISSING ->
                            append("The original no longer exists.")
                        GalleryConsentFileState.UNKNOWN ->
                            append("The original could not be checked. No further deletion was attempted.")
                    }
                })
            }
        }
        else -> {
            // Executing copy/move interrupted after the destination was
            // persisted: size-verify it instead of duplicating on retry.
            // Only a confirmed partial (0 < target < expected) is deleted;
            // UNKNOWN/zero-size/oversized/unknown-expected destinations are
            // kept and reported, never removed on a guess.
            val targetUri = orphan.targetUri?.let { Uri.parse(it) }
            if (targetUri == null) {
                GalleryReconcileOutcome(
                    "A previous ${orphan.action?.lowercase() ?: "copy/move"} was interrupted while copying, before its destination could be saved. The original is unchanged; check the destination folder for a partial file before retrying."
                )
            } else {
                val target = queryTarget(targetUri)
                val actionLabel = orphan.action?.lowercase() ?: "copy/move"
                when {
                    target.missing -> GalleryReconcileOutcome(
                        "A previous $actionLabel was interrupted and its destination file no longer exists, so there is no partial copy to remove. The original is unchanged; you can retry."
                    )
                    else -> when (
                        galleryCopyTargetOutcome(orphan.sizeBytes, target.sizeBytes)
                    ) {
                        GalleryCopyTargetOutcome.COMPLETE ->
                            if (orphan.action == "Move") {
                                GalleryReconcileOutcome(
                                    "A previous move's destination copy (${target.name ?: "copied file"}) was verified complete. Removal of the original will resume for your confirmation.",
                                    resumeMoveRemoval = true
                                )
                            } else {
                                GalleryReconcileOutcome(
                                    "A previous copy had already completed at the destination (${target.name ?: "copied file"}). It was retained; retrying the copy would create a duplicate. The original is unchanged."
                                )
                            }
                        GalleryCopyTargetOutcome.PARTIAL -> {
                            val deleted = runCatching {
                                DocumentsContract.deleteDocument(
                                    context.contentResolver, targetUri
                                )
                            }.getOrDefault(false)
                            GalleryReconcileOutcome(
                                "A previous $actionLabel was interrupted and its destination file was only partially copied. " +
                                    if (deleted) {
                                        "The partial destination file was removed. The original is unchanged; you can retry."
                                    } else {
                                        "The partial destination file could not be removed; check the destination folder and delete it manually before retrying. The original is unchanged."
                                    }
                            )
                        }
                        GalleryCopyTargetOutcome.UNKNOWN,
                        GalleryCopyTargetOutcome.OVERSIZED -> GalleryReconcileOutcome(
                            "A previous $actionLabel was interrupted and its destination file could not be verified as complete, so it was kept and not deleted. " +
                                "Check the destination folder before retrying; retrying without checking may create a duplicate. The original is unchanged."
                        )
                    }
                }
            }
        }
    }
}

private fun copyGalleryItemToFolder(
    context: Context,
    item: DeviceMediaItem,
    treeUri: Uri,
    onTargetCreated: (Uri) -> Boolean
): Uri {
    val resolver = context.contentResolver
    val treeDocumentId = DocumentsContract.getTreeDocumentId(treeUri)
    val parentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, treeDocumentId)
    val mime = resolver.getType(item.uri) ?: when { item.isVideo -> "video/*"; item.isAudio -> "audio/*"; else -> "image/*" }
    val target = DocumentsContract.createDocument(resolver, parentUri, mime, item.name)
        ?: throw IllegalStateException("The selected folder did not create a destination file.")
    // Persist the destination immediately after creation, before writing,
    // so process death mid-copy is reconciled by size instead of leaving
    // an unknown partial/complete file that a retry would duplicate.
    if (!onTargetCreated(target)) {
        val deleted = runCatching {
            DocumentsContract.deleteDocument(resolver, target)
        }.getOrDefault(false)
        throw IllegalStateException(
            "The destination file could not be preserved safely, so the copy was not started. " +
                if (deleted) {
                    "The created destination file was removed."
                } else {
                    "The created destination file could not be removed; check the selected folder before retrying."
                }
        )
    }
    try {
        val input = resolver.openInputStream(item.uri)
            ?: throw IllegalStateException("Cannot read the original media.")
        val output = resolver.openOutputStream(target, "w")
            ?: throw IllegalStateException("Cannot write to the selected folder.")
        val copied = input.use { source -> output.use { destination -> source.copyTo(destination) } }
        if (item.sizeBytes > 0L && copied != item.sizeBytes) {
            throw IllegalStateException("The copied file size did not match the original.")
        }
        // Even when the source size was unknown, verify the destination
        // actually holds every copied byte before claiming success.
        val targetSize = runCatching {
            resolver.query(
                target,
                arrayOf(android.provider.OpenableColumns.SIZE),
                null, null, null
            )?.use { cursor ->
                val sizeIndex = cursor.getColumnIndex(android.provider.OpenableColumns.SIZE)
                if (cursor.moveToFirst() && sizeIndex >= 0 && !cursor.isNull(sizeIndex)) {
                    cursor.getLong(sizeIndex)
                } else null
            }
        }.getOrNull()
        if (targetSize == null || targetSize != copied) {
            // Fail closed: an unverifiable destination must never be
            // claimed verified (Move would then remove the original).
            throw IllegalStateException("The copied file could not be verified at the destination.")
        }
        return target
    } catch (cancelled: kotlinx.coroutines.CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        val deleted = runCatching {
            DocumentsContract.deleteDocument(resolver, target)
        }.getOrDefault(false)
        if (failure is kotlinx.coroutines.CancellationException) throw failure
        throw IllegalStateException(
            (failure.message ?: "The copy failed.") + " " +
                if (deleted) {
                    "Any partial destination file was removed."
                } else {
                    "The partial destination file could not be removed; check the selected folder and delete it manually before retrying."
                }
        )
    }
}


/**
 * Validates a user-entered MediaStore display name without changing the file's type.
 * Android MediaStore rename is only requested after explicit system write approval.
 */
internal fun normalizeGalleryRename(originalName: String, requestedName: String): String {
    val cleanName = requestedName.trim()
    require(cleanName.isNotEmpty()) { "File name cannot be empty." }
    require(cleanName.length <= 255) { "File name must be 255 characters or fewer." }
    require(cleanName != "." && cleanName != "..") { "This file name is not allowed." }
    require(!cleanName.endsWith('.')) { "File name cannot end with a dot." }
    require(cleanName.none { it == '/' || it == '\\' || it == '\u0000' || it.isISOControl() }) {
        "File name cannot contain path separators or control characters."
    }

    val originalExtension = originalName.substringAfterLast('.', "")
        .takeIf { originalName.contains('.') && it.isNotEmpty() }
    if (originalExtension != null) {
        val requestedExtension = cleanName.substringAfterLast('.', "")
            .takeIf { cleanName.contains('.') && it.isNotEmpty() }
        if (requestedExtension == null) return "$cleanName.$originalExtension"
        require(requestedExtension.equals(originalExtension, ignoreCase = true)) {
            "The original file extension .$originalExtension must be preserved."
        }
    }
    return cleanName
}

private fun renameGalleryMediaItem(context: Context, item: DeviceMediaItem, newName: String): String {
    check(Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        "MediaStore rename requires Android 11 or newer."
    }
    val resolver = context.contentResolver
    val values = ContentValues().apply {
        put(MediaStore.MediaColumns.DISPLAY_NAME, newName)
    }
    val updatedRows = resolver.update(item.uri, values, null, null)
    check(updatedRows == 1) { "The media provider did not update the selected file." }
    val actualName = resolver.query(
        item.uri,
        arrayOf(MediaStore.MediaColumns.DISPLAY_NAME),
        null,
        null,
        null
    )?.use { cursor ->
        if (cursor.moveToFirst()) cursor.getString(0) else null
    }
    return actualName ?: throw IllegalStateException("The renamed file could not be verified.")
}

@Composable
internal fun VaultDocumentsImportPickerContent(
    targetFolder: String,
    onSelected: (List<Uri>) -> Unit
) {
    val context = LocalContext.current
    var hasAccess by remember(context) { mutableStateOf(hasDocumentsAccess(context)) }
    var documents by remember { mutableStateOf<List<DocumentMediaItem>>(emptyList()) }
    var selected by remember { mutableStateOf<Set<String>>(emptySet()) }
    var loading by remember { mutableStateOf(false) }
    LaunchedEffect(hasAccess) {
        if (hasAccess) {
            loading = true
            documents = withContext(Dispatchers.IO) { queryDeviceDocuments(context) }
            loading = false
        } else {
            documents = emptyList()
            selected = emptySet()
        }
    }
    Column(Modifier.fillMaxSize().background(Color(0xFFF5F7FC)).padding(12.dp)) {
        Text("Choose documents and files for ${VaultFolderImportPolicy.root(targetFolder)}.", fontWeight = FontWeight.SemiBold, color = Color(0xFF17243A))
        Text("Only supported document and archive types are listed. Images, videos and audio are excluded.", fontSize = 12.sp, color = Color(0xFF667085))
        if (!hasAccess) {
            Text("Document access is not available. No new storage permission was requested. Use Browse to choose files with Android’s system picker.", modifier = Modifier.padding(vertical = 18.dp), color = Color(0xFF667085))
        } else if (loading) {
            CircularProgressIndicator(Modifier.padding(18.dp))
        } else if (documents.isEmpty()) {
            Text("No supported documents found on this device.", modifier = Modifier.padding(vertical = 18.dp), color = Color(0xFF667085))
        } else {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("${selected.size} of ${documents.size} selected", modifier = Modifier.weight(1f), color = Color(0xFF667085))
                TextButton(onClick = { selected = if (selected.size == documents.size) emptySet() else documents.map { it.uri.toString() }.toSet() }) { Text(if (selected.size == documents.size) "Clear all" else "Select all") }
            }
            LazyColumn(Modifier.weight(1f)) {
                items(documents, key = { it.uri.toString() }) { item ->
                    Row(Modifier.fillMaxWidth().clickable { selected = if (item.uri.toString() in selected) selected - item.uri.toString() else selected + item.uri.toString() }.padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                        androidx.compose.material3.Checkbox(checked = item.uri.toString() in selected, onCheckedChange = { checked -> selected = if (checked) selected + item.uri.toString() else selected - item.uri.toString() })
                        Column(Modifier.weight(1f)) {
                            Text(item.name, maxLines = 1, overflow = TextOverflow.Ellipsis, color = Color(0xFF17243A))
                            Text("${item.mimeType} · ${formatGallerySize(item.sizeBytes)}", fontSize = 11.sp, color = Color(0xFF667085))
                        }
                    }
                }
            }
            Button(onClick = { onSelected(documents.filter { it.uri.toString() in selected }.map { it.uri }) }, enabled = selected.isNotEmpty(), modifier = Modifier.fillMaxWidth()) { Text("Add to Vault (${selected.size})") }
        }
    }
}
