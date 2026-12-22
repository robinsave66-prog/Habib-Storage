package com.habib.storage

import android.Manifest
import android.app.Activity
import android.content.ContentValues
import android.content.Context
import android.content.Intent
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
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.VideoLibrary
import androidx.compose.material.icons.filled.Delete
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private data class DeviceMediaItem(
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

    fun save(uris: List<Uri>, action: String, token: String) {
        require(action in setOf("trash", "folder_move", "restore", "permanent", "vault_move"))
        require(token.isNotBlank())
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
        val token = payload.optString("token").takeIf { it.isNotBlank() }
            ?: return null
        return GalleryConsentRequest(uris, action, token)
    }

    fun hasCorruptRecord(): Boolean =
        preferences.getString("pending_consent", null) != null && read() == null

    @Synchronized
    fun clearCorruptRecord(): Boolean {
        if (!hasCorruptRecord()) return false
        return preferences.edit().remove("pending_consent").commit()
    }

    /** Clear only the request that owns [expectedToken]; never another operation's. */
    fun clear(expectedToken: String?) {
        if (expectedToken.isNullOrBlank()) return
        if (read()?.token != expectedToken) return
        // Best-effort: a failed clear must not crash the callback; the
        // orphan reconciliation reports and retries on next entry.
        preferences.edit().remove("pending_consent").commit()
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
    "trash", "folder_move" -> state == GalleryConsentFileState.TRASHED
    "restore" -> state == GalleryConsentFileState.ACTIVE
    "permanent", "vault_move" -> state == GalleryConsentFileState.MISSING
    else -> null
}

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
    hasFullMediaAccess: Boolean
): String = when {
    expired && hasFullMediaAccess ->
        "Android granted full Device Gallery media access after the request expired${if (screenOff) " and the phone screen was turned off" else ""}. The expired action was not resumed; Gallery was refreshed. You can continue with the granted access."
    expired && hasAnyMediaAccess ->
        "Android granted limited Device Gallery media access after the request expired${if (screenOff) " and the phone screen was turned off" else ""}. The expired action was not resumed; Gallery was refreshed. You can continue with the available media."
    expired ->
        "The Device Gallery media-permission request expired${if (screenOff) " after the phone screen was turned off" else ""}, and Android has not granted media access. Gallery was refreshed; request access again before continuing."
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
    startInSelectionMode: Boolean = false,
    onBrowseStorage: (() -> Unit)? = null,
    isAppLocked: Boolean = false,
    onUploadSelected: ((List<Uri>) -> Unit)? = null,
    vaultImportTargetFolder: String? = null,
    vaultImportStartedAtElapsedRealtime: Long? = null,
    vaultImportScreenOffGenerationAtStart: Int? = null,
    onVaultImportSelected: ((List<Uri>, String) -> Unit)? = null,
    onCancelVaultImport: (() -> Unit)? = null
) {
    val context = LocalContext.current
    val videoImageLoader = remember(context) {
        ImageLoader.Builder(context)
            .components { add(VideoFrameDecoder.Factory()) }
            .build()
    }
    var selectedTab by remember { mutableStateOf(if (startInAlbums) "Albums" else "Photos") }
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

    fun finishGallerySystemDialog(pickerKind: String, pickerToken: String?): Boolean {
        val activity = context as? MainActivity
        if (activity == null ||
            !activity.isExternalPickerTokenCurrent(pickerKind, pickerToken)
        ) {
            // Stale or tokenless callback: reject without consuming a newer
            // operation's slot, pending state or deadline evidence.
            galleryConsentCallbackStale = true
            return true
        }
        val startedAt = galleryConsentPrefs.getLong("${GALLERY_DIALOG_STARTED_AT}_$pickerKind", 0L)
            .takeIf { it > 0L } ?: gallerySystemDialogStartedAt
        val screenOffAtStart = galleryConsentPrefs.getInt(
            "${GALLERY_DIALOG_SCREEN_OFF}_$pickerKind",
            gallerySystemDialogScreenOffAtStart
        )
        gallerySystemDialogStartedAt = 0L
        galleryConsentPrefs.edit()
            .remove("${GALLERY_DIALOG_STARTED_AT}_$pickerKind")
            .remove("${GALLERY_DIALOG_SCREEN_OFF}_$pickerKind")
            .commit()
        val activityExpired = activity.finishExternalPicker(pickerKind, pickerToken)
        when (pickerKind) {
            "device-gallery-permission" -> galleryPermissionPickerToken = null
            "device-gallery-trash" -> galleryTrashPickerToken = null
            "device-gallery-rename" -> galleryRenamePickerToken = null
            "device-gallery-vault-move" -> galleryVaultMovePickerToken = null
        }
        return activityExpired || VaultSessionSecurityPolicy.shouldRejectPickerResult(
            startedAt,
            android.os.SystemClock.elapsedRealtime(),
            screenOffAtStart,
            activity.vaultScreenOffSignal
        )
    }

    val permissions = remember { galleryPermissions() }
    val hasAccess = remember(refreshKey) { hasGalleryAccess(context) }
    val hasFullAccess = remember(refreshKey) { hasFullGalleryAccess(context) }
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        val screenOffAtStart = galleryConsentPrefs.getInt(
            "${GALLERY_DIALOG_SCREEN_OFF}_device-gallery-permission",
            gallerySystemDialogScreenOffAtStart
        )
        val screenOff = (context as? MainActivity)?.vaultScreenOffSignal != screenOffAtStart
        val expired = finishGallerySystemDialog(
            "device-gallery-permission", galleryPermissionPickerToken
        )
        if (galleryConsentCallbackStale) {
            galleryConsentCallbackStale = false
            return@rememberLauncherForActivityResult
        }
        // Android's actual permission state wins over a late ActivityResult.
        val hasAnyMediaAccess = hasGalleryAccess(context)
        val hasFullMediaAccess = hasFullGalleryAccess(context)
        refreshKey++
        selectedMediaKeys = emptySet()
        galleryActionMessage = galleryMediaPermissionResultMessage(
            expired, screenOff, hasAnyMediaAccess, hasFullMediaAccess
        )
    }
    val trashActionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult()
    ) { result ->
        val restoredPending = GalleryPendingConsentStore(context).read()
        val action = restoredPending?.action ?: pendingTrashAction
        val consentKind = if (action == "vault_move") {
            "device-gallery-vault-move"
        } else {
            "device-gallery-trash"
        }
        val consentToken = restoredPending?.token ?: if (action == "vault_move") {
            galleryVaultMovePickerToken
        } else {
            galleryTrashPickerToken
        }
        val expired = finishGallerySystemDialog(consentKind, consentToken)
        if (galleryConsentCallbackStale) {
            galleryConsentCallbackStale = false
            return@rememberLauncherForActivityResult
        }
        val targets = restoredPending?.uris?.map { uri ->
            DeviceMediaItem(-1L, uri, uri.lastPathSegment.orEmpty(), "", 0L, 0L, false)
        }?.takeIf { it.isNotEmpty() } ?: pendingTrashTargets
        GalleryPendingConsentStore(context).clear(consentToken)
        if (action == "folder_move") {
            // The Move record lived through copy + removal confirmation;
            // its outcome is now being reported, so it can be cleared.
            val moveRecord = GalleryPendingOperationStore(context).readAny()
            if (moveRecord != null && moveRecord.operation == "folder" &&
                moveRecord.phase == GalleryPendingOperation.PHASE_COPY_DONE_AWAITING_REMOVAL &&
                targets.any { it.uri == moveRecord.mediaUri }
            ) {
                GalleryPendingOperationStore(context).clear("folder", moveRecord.token)
                GalleryActivePendingTokens.unmark(moveRecord.token)
            }
        }
        pendingTrashTargets = emptyList()
        pendingTrashAction = null
        if (expired) {
            scope.launch {
                val observedStates = withContext(Dispatchers.IO) {
                    targets.associate { item ->
                        val state = runCatching {
                            val queryArgs = Bundle().apply {
                                putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_INCLUDE)
                            }
                            val cursor = context.contentResolver.query(
                                item.uri,
                                arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.IS_TRASHED),
                                queryArgs,
                                null
                            )
                            galleryConsentFileState(cursor)
                        }.getOrDefault(GalleryConsentFileState.UNKNOWN)
                        item.uri to state
                    }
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
                val activeCount = observedStates.values.count { it == GalleryConsentFileState.ACTIVE }
                val trashedCount = observedStates.values.count { it == GalleryConsentFileState.TRASHED }
                val missingCount = observedStates.values.count { it == GalleryConsentFileState.MISSING }
                val unknownCount = observedStates.values.count { it == GalleryConsentFileState.UNKNOWN }
                galleryActionMessage = when (action) {
                    "restore" -> "${confirmed.size} file(s) confirmed restored; $trashedCount remain in Recycle Bin, $missingCount no longer exist, and $unknownCount could not be checked. Gallery refreshed."
                    "trash" -> "${confirmed.size} file(s) confirmed in Recycle Bin; $activeCount remain outside it, $missingCount no longer exist, and $unknownCount could not be checked. Gallery refreshed."
                    "folder_move" -> "${confirmed.size} original file(s) confirmed removed after the destination copy; $activeCount original(s) remain in Gallery, $missingCount no longer exist, and $unknownCount could not be checked. Any completed destination copy was retained."
                    "permanent" -> "${confirmed.size} file(s) confirmed permanently removed; ${activeCount + trashedCount} still exist, and $unknownCount could not be checked. Gallery refreshed."
                    "vault_move" -> "${confirmed.size} original file(s) confirmed removed after Vault copy; ${activeCount + trashedCount} remain, and $unknownCount could not be checked. Gallery refreshed."
                    else -> "The Gallery request expired. File states were checked and Gallery was refreshed."
                } + if (proofClearFailed > 0) {
                    " Gallery proof for $proofClearFailed removed file(s) could not be cleared; re-import before deleting anything at those locations."
                } else ""
            }
        } else if (targets.isNotEmpty() && action != null) {
            // Verify the provider state for every item; a system dialog result alone is not enough.
            val failed = targets.filter { item ->
                val observedState = runCatching {
                    val verifyArgs = Bundle().apply {
                        putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_INCLUDE)
                    }
                    val cursor = context.contentResolver.query(
                        item.uri,
                        arrayOf(
                            MediaStore.MediaColumns._ID,
                            MediaStore.MediaColumns.IS_TRASHED
                        ),
                        verifyArgs,
                        null
                    )
                    galleryConsentFileState(cursor)
                }.getOrDefault(GalleryConsentFileState.UNKNOWN)
                galleryConsentActionConfirmed(action, observedState) != true
            }
            refreshKey++
            selectedMediaKeys = emptySet()
            val succeededTargets = targets.filterNot { it in failed }
            val proofClearFailed = if (action == "vault_move") {
                succeededTargets.count { item ->
                    runCatching { vaultImportFactory.markGallerySourceRemoved(item.uri) }.isFailure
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
            if (failed.isEmpty()) {
                // Keep the preview open on the next item after a successful single-item action.
                if (!activePreviewWasRemoved) {
                    galleryActionMessage = when (action) {
                        "trash" -> "${targets.size} file(s) deleted successfully."
                        "folder_move" -> "${targets.size} file(s) copied to the selected folder and the original(s) were removed."
                        "restore" -> "${targets.size} file(s) restored to their original locations."
                        "vault_move" -> "${targets.size} file(s) moved to encrypted Vault storage. Unlock Private Vault to view them."
                        else -> "${targets.size} file(s) permanently deleted."
                    }
                }
            } else {
                galleryActionMessage = when (action) {
                    "trash" -> "Could not move ${failed.size} of ${targets.size} file(s) to Recycle Bin. Those files were not confirmed as trashed."
                    "folder_move" -> "The destination copy was completed, but Android did not confirm removal of ${failed.size} original file(s). The copies remain in the selected folder and the originals remain in Gallery."
                    "restore" -> "Could not confirm restoration for ${failed.size} of ${targets.size} file(s). Gallery was refreshed; check each file's current location."
                    "vault_move" -> "Could not verify removal of ${failed.size} original file(s). The encrypted Vault copy is retained; no further deletion was attempted."
                    else -> "Could not permanently delete ${failed.size} of ${targets.size} file(s)."
                }
            }
            if (proofClearFailed > 0 && galleryActionMessage != null) {
                galleryActionMessage = galleryActionMessage +
                    " Gallery proof for $proofClearFailed removed file(s) could not be cleared; re-import before deleting anything at those locations."
            }
        } else if (targets.isNotEmpty()) {
            galleryActionMessage = when (action) {
                "vault_move" -> "Vault copy is safely encrypted on this phone, but the original remains in Gallery because removal was not approved."
                "folder_move" -> "The destination copy is retained, but the original remains in Gallery because removal was not approved."
                else -> "No changes made. The operation was cancelled."
            }
        }
    }
    /** Clear a copy-done Move record when removal will not be requested. */
    fun clearCopyDoneMoveRecord() {
        val record = GalleryPendingOperationStore(context).readAny()
        if (record != null && record.operation == "folder" &&
            record.phase == GalleryPendingOperation.PHASE_COPY_DONE_AWAITING_REMOVAL
        ) {
            GalleryPendingOperationStore(context).clear("folder", record.token)
            GalleryActivePendingTokens.unmark(record.token)
        }
    }
    fun requestTrash(targets: List<DeviceMediaItem>, afterCopy: Boolean = false) {
        if (afterCopy) {
            // The snapshot may be stale: if every original is already
            // trashed or gone, removal must not be requested (and never
            // escalated to permanent deletion); free the Move record.
            val states = targets.map { item ->
                runCatching {
                    val queryArgs = Bundle().apply {
                        putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_INCLUDE)
                    }
                    galleryConsentFileState(
                        context.contentResolver.query(
                            item.uri,
                            arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.IS_TRASHED),
                            queryArgs, null
                        )
                    )
                }.getOrDefault(GalleryConsentFileState.UNKNOWN)
            }
            if (states.isNotEmpty() && states.none {
                    it == GalleryConsentFileState.ACTIVE || it == GalleryConsentFileState.UNKNOWN
                }
            ) {
                clearCopyDoneMoveRecord()
                refreshKey++
                galleryActionMessage = if (states.all { it == GalleryConsentFileState.TRASHED }) {
                    "Copy completed and retained. The original was already in Recycle Bin, so removal was not requested again."
                } else {
                    "Copy completed and retained. The original is already in Recycle Bin or no longer exists, so removal was not requested."
                }
                return
            }
        }
        val eligible = targets.filterNot { it.isTrashed }
        if (eligible.isNotEmpty()) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                pendingDeleteConfirmationTargets = eligible
                pendingDeleteConfirmationAction = if (afterCopy) "folder_move" else "trash"
            } else {
                if (afterCopy) clearCopyDoneMoveRecord()
                galleryActionMessage = if (afterCopy) {
                    "The destination copy was completed, but Android 11 or newer is required to request removal of the original. The original remains in Gallery."
                } else {
                    "Recycle Bin requires Android 11 or newer. No files were deleted."
                }
            }
        } else if (afterCopy) {
            clearCopyDoneMoveRecord()
            galleryActionMessage =
                "Copy completed and retained. The original was already in Recycle Bin, so removal was not requested again."
        } else {
            showDeleteUnavailable = true
        }
    }
    val requestRestore: (List<DeviceMediaItem>) -> Unit = { targets ->
        if (targets.isNotEmpty() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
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
                if (consentToken != null) {
                    finishGallerySystemDialog("device-gallery-trash", consentToken)
                    galleryConsentCallbackStale = false
                    GalleryPendingConsentStore(context).clear(consentToken)
                }
                if (attemptedToken == null) {
                    pendingTrashTargets = previousTargets
                    pendingTrashAction = previousAction
                } else {
                    pendingTrashTargets = emptyList()
                    pendingTrashAction = null
                }
                galleryActionMessage = "Could not restore selected file(s): ${it.message ?: "Unknown error"}"
            }
        } else if (targets.isNotEmpty()) {
            galleryActionMessage = "Restore requires Android 11 or newer. Your files remain unchanged."
        }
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
        val targets = pendingDeleteConfirmationTargets
        val action = pendingDeleteConfirmationAction
        pendingDeleteConfirmationTargets = emptyList()
        pendingDeleteConfirmationAction = null
        if (targets.isNotEmpty() && action != null) {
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
                    if (consentToken != null) {
                        finishGallerySystemDialog("device-gallery-trash", consentToken)
                        galleryConsentCallbackStale = false
                        GalleryPendingConsentStore(context).clear(consentToken)
                    }
                    if (attemptedToken == null) {
                        pendingTrashTargets = previousTargets
                        pendingTrashAction = previousAction
                    } else {
                        pendingTrashTargets = emptyList()
                        pendingTrashAction = null
                    }
                    if (action == "folder_move") clearCopyDoneMoveRecord()
                    galleryActionMessage = when (action) {
                        "trash" -> "Could not move files to Recycle Bin: ${it.message ?: "Unknown error"}. No files were deleted."
                        "folder_move" -> "The destination copy is retained, but removal of the original could not be requested: ${it.message ?: "Unknown error"}. The original remains in Gallery."
                        else -> "Could not request permanent deletion: ${it.message ?: "Unknown error"}"
                    }
                }
            } else {
                galleryActionMessage = "This Gallery action requires Android 11 or newer. Your files remain unchanged."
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
        val expired = finishGallerySystemDialog("device-gallery-rename", callbackToken)
        if (galleryConsentCallbackStale) {
            galleryConsentCallbackStale = false
            return@rememberLauncherForActivityResult
        }
        val pendingOperation = GalleryPendingOperationStore(context).read(
            "rename", callbackToken
        )
        if (expired) {
            if (pendingOperation != null) {
                GalleryPendingOperationStore(context).clear("rename", pendingOperation.token)
            }
            galleryActionMessage = "The rename permission request expired. The original file name is unchanged."
        } else if (galleryRenameCallbackMayApply(
                pendingOperation, callbackToken, result.resultCode, expired
            )
        ) {
            val item = pendingOperation!!.toDeviceMediaItem()
            val newName = pendingOperation.newName.orEmpty()
            // Keep the record until the verified outcome is reported, so a
            // process death mid-rename is reconciled instead of silent.
            if (!GalleryPendingOperationStore(context).updatePhase(
                    "rename", pendingOperation.token,
                    GalleryPendingOperation.PHASE_EXECUTING
                )
            ) {
                GalleryPendingOperationStore(context).clear("rename", pendingOperation.token)
                galleryActionMessage = "The rename could not be preserved safely, so it was not started. The original file name is unchanged."
                return@rememberLauncherForActivityResult
            }
            GalleryActivePendingTokens.mark(pendingOperation.token)
            scope.launch {
                val renamed = withContext(Dispatchers.IO) {
                    runCatching { renameGalleryMediaItem(context, item, newName) }
                }
                if (renamed.exceptionOrNull() is kotlinx.coroutines.CancellationException) {
                    // Keep the record: orphan reconciliation reports the truth.
                    GalleryActivePendingTokens.unmark(pendingOperation.token)
                    throw renamed.exceptionOrNull() as kotlinx.coroutines.CancellationException
                }
                GalleryPendingOperationStore(context).clear("rename", pendingOperation.token)
                GalleryActivePendingTokens.unmark(pendingOperation.token)
                renamed.onSuccess { actualName ->
                    refreshKey++
                    previewItems = previewItems.map { if (it.uri == item.uri) it.copy(name = actualName) else it }
                    previewItem = previewItem?.let { if (it.uri == item.uri) it.copy(name = actualName) else it }
                    galleryActionMessage = if (actualName == newName) {
                        "Renamed successfully to $actualName."
                    } else {
                        "The storage provider saved the file as $actualName."
                    }
                }.onFailure {
                    refreshKey++
                    galleryActionMessage = "Could not verify or complete the rename: ${it.message ?: "Unknown error"}. The Gallery has been refreshed."
                }
            }
        } else if (pendingOperation != null) {
            GalleryPendingOperationStore(context).clear("rename", pendingOperation.token)
            galleryActionMessage = "Rename was not approved. The original file name is unchanged."
        } else {
            galleryActionMessage = "The rename result had no matching saved operation. The original file name is unchanged."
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
            // Stale callback: complete no-op. It must not overwrite a newer
            // operation's message or touch its pending state.
            return@rememberLauncherForActivityResult
        }
        val pendingOperation = GalleryPendingOperationStore(context).read(
            "folder", folderPickerToken
        )
        if (pendingOperation == null) {
            GalleryPendingOperationStore(context).clearCorruptRecord()
            activity.finishExternalPicker("device-gallery-folder", folderPickerToken)
            folderPickerToken = null
            galleryActionMessage = "The destination-folder result had no matching saved operation. No copy or move was performed."
            return@rememberLauncherForActivityResult
        }
        val processDeath = activity.externalPickerRestoredAfterProcessDeath(
            "device-gallery-folder", folderPickerToken
        )
        val pickerExpired = activity.finishExternalPicker("device-gallery-folder", folderPickerToken) ||
            VaultSessionSecurityPolicy.hasPickerTimedOut(
                pendingOperation.startedAtElapsedRealtime,
                android.os.SystemClock.elapsedRealtime()
            )
        val screenOff = activity?.vaultScreenOffSignal != pendingOperation.screenOffGeneration
        folderPickerStartedAt = 0L
        folderPickerToken = null
        val item = pendingOperation.toDeviceMediaItem()
        val action = pendingOperation.action
        pendingFolderItem = null
        pendingFolderAction = null
        if (pickerExpired) {
            GalleryPendingOperationStore(context).clear("folder", pendingOperation.token)
            galleryActionMessage = if (processDeath) {
                "The app was restarted while the destination-folder picker was open, so the selection was discarded. The copy/move did not start; choose the folder again."
            } else {
                externalPickerExpiryMessage(
                    itemDescription = "destination folder",
                    screenOff = screenOff,
                    hasSelection = treeUri != null
                ) + " The copy/move did not start."
            }
        } else if (treeUri == null) {
            GalleryPendingOperationStore(context).clear("folder", pendingOperation.token)
            galleryActionMessage = "Destination folder selection cancelled. No copy or move was performed."
        } else if (action != null) {
            // Keep the record through execution (and, for Move, through the
            // removal confirmation) so process death is reconciled truthfully.
            if (!GalleryPendingOperationStore(context).updatePhase(
                    "folder", pendingOperation.token,
                    GalleryPendingOperation.PHASE_EXECUTING,
                    treeUri = treeUri.toString()
                )
            ) {
                GalleryPendingOperationStore(context).clear("folder", pendingOperation.token)
                galleryActionMessage = "The copy/move could not be preserved safely, so it was not started. The original is unchanged."
                return@rememberLauncherForActivityResult
            }
            GalleryActivePendingTokens.mark(pendingOperation.token)
            scope.launch {
                val result = withContext(Dispatchers.IO) {
                    runCatching { copyGalleryItemToFolder(context, item, treeUri) }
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
                            GalleryPendingOperationStore(context).clear("folder", pendingOperation.token)
                            GalleryActivePendingTokens.unmark(pendingOperation.token)
                            galleryActionMessage = "Copy completed and retained. The original remains in Gallery; removal was not requested because the pending move could not be preserved."
                        } else {
                            galleryActionMessage = "Copy completed. Android will now ask permission to remove the original."
                            requestTrash(listOf(item), afterCopy = true)
                        }
                    } else {
                        GalleryPendingOperationStore(context).clear("folder", pendingOperation.token)
                        GalleryActivePendingTokens.unmark(pendingOperation.token)
                        galleryActionMessage = "File copied successfully."
                    }
                }.onFailure {
                    GalleryPendingOperationStore(context).clear("folder", pendingOperation.token)
                    GalleryActivePendingTokens.unmark(pendingOperation.token)
                    galleryActionMessage = "Could not ${action.lowercase()} this file: ${it.message ?: "Unknown error"}. Any partial destination file was removed."
                }
            }
        } else {
            GalleryPendingOperationStore(context).clear("folder", pendingOperation.token)
            galleryActionMessage = "The saved copy/move operation was invalid. No copy or move was performed."
        }
    }
    fun launchGalleryFolderPicker(item: DeviceMediaItem, action: String) {
        if (GalleryPendingOperationStore(context).hasCorruptRecord()) {
            galleryActionMessage = if (GalleryPendingOperationStore(context).clearCorruptRecord()) {
                refreshKey++
                "A previous Gallery operation could not be verified and was discarded. Gallery was refreshed; check the file, then try again."
            } else {
                "A previous Gallery operation could not be verified or discarded. Restart the app, then try again."
            }
            return
        }
        if (GalleryPendingOperationStore(context).readAny() != null) {
            galleryActionMessage = "A previous Gallery operation is still pending. Wait for its result before starting another copy or move."
            return
        }
        val activity = context as? MainActivity
        if (activity == null) {
            galleryActionMessage = "Could not open the destination folder picker: the main app screen is unavailable. No copy or move was performed."
            return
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
            // Clear only this attempt's pending operation. A failed begin
            // (previous picker still owns the slot) must not erase the
            // previous operation's pending state or token.
            launchedToken?.let { token ->
                GalleryPendingOperationStore(context).clear("folder", token)
                if (folderPickerToken == token) folderPickerToken = null
            }
            if (launchedToken != null) {
                pendingFolderItem = null
                pendingFolderAction = null
            }
            galleryActionMessage = "Could not open the destination folder picker: ${failure.message ?: "Unknown error"}"
        }
    }

    // Reconcile a pending Gallery operation whose callback/execution was
    // interrupted (process death, lost saved-state, screen-off expiry, or
    // leaving during the removal confirmation). A live, unexpired picker
    // slot still owns its outcome; everything else is reported and freed
    // here so rename/copy/move can run again.
    LaunchedEffect(Unit) {
        val activity = context as? MainActivity
        if (GalleryPendingOperationStore(context).hasCorruptRecord()) {
            if (GalleryPendingOperationStore(context).clearCorruptRecord()) {
                refreshKey++
                galleryActionMessage =
                    "A previous Gallery operation could not be verified and was discarded. Gallery was refreshed; check the file before retrying."
            }
        }
        if (GalleryPendingConsentStore(context).hasCorruptRecord()) {
            if (GalleryPendingConsentStore(context).clearCorruptRecord()) {
                refreshKey++
                galleryActionMessage =
                    "A previous Gallery permission request could not be verified and was discarded. Gallery was refreshed; check the files before retrying."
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
            val processDeath = activity?.externalPickerRestoredAfterProcessDeath(
                kind, orphan.token
            ) == true
            val expired = processDeath || VaultSessionSecurityPolicy.shouldRejectPickerResult(
                orphan.startedAtElapsedRealtime,
                android.os.SystemClock.elapsedRealtime(),
                orphan.screenOffGeneration,
                activity?.vaultScreenOffSignal ?: orphan.screenOffGeneration
            )
            val executingHere = GalleryActivePendingTokens.isActive(orphan.token) &&
                orphan.phase == GalleryPendingOperation.PHASE_EXECUTING
            val awaitingLivePicker = slotCurrent && !expired &&
                orphan.phase == GalleryPendingOperation.PHASE_AWAITING_CALLBACK
            if (!executingHere && !awaitingLivePicker) {
                // Copy-done with no confirmation dialog alive, expired
                // screen-off/timeout pending, and lost callbacks all land
                // here: free the slot/record/token and report the truth.
                if (slotCurrent) activity?.finishExternalPicker(kind, orphan.token)
                val outcome = withContext(Dispatchers.IO) {
                    runCatching { reconcileGalleryPendingOperation(context, orphan) }
                }
                GalleryPendingOperationStore(context).clear(orphan.operation, orphan.token)
                GalleryActivePendingTokens.unmark(orphan.token)
                refreshKey++
                galleryActionMessage = outcome.getOrElse {
                    "A previous Gallery ${orphan.operation} was interrupted and could not be verified. Gallery was refreshed; check the file before retrying."
                }
            }
        }
        // Consent orphan: callback lost (screen-off/process death) must be
        // verified and reported, never silently overwritten by the next one.
        val consent = GalleryPendingConsentStore(context).read()
        if (consent != null && consent.token != null) {
            val consentKind = if (consent.action == "vault_move") {
                "device-gallery-vault-move"
            } else {
                "device-gallery-trash"
            }
            val slotCurrent = activity != null &&
                activity.isExternalPickerTokenCurrent(consentKind, consent.token)
            val processDeath = activity?.externalPickerRestoredAfterProcessDeath(
                consentKind, consent.token
            ) == true
            val startedAt = galleryConsentPrefs.getLong(
                "${GALLERY_DIALOG_STARTED_AT}_$consentKind", 0L
            )
            val screenOffAtStart = galleryConsentPrefs.getInt(
                "${GALLERY_DIALOG_SCREEN_OFF}_$consentKind",
                activity?.vaultScreenOffSignal ?: 0
            )
            val expired = processDeath || startedAt <= 0L ||
                VaultSessionSecurityPolicy.shouldRejectPickerResult(
                    startedAt,
                    android.os.SystemClock.elapsedRealtime(),
                    screenOffAtStart,
                    activity?.vaultScreenOffSignal ?: screenOffAtStart
                )
            if (!slotCurrent || expired) {
                if (slotCurrent) activity?.finishExternalPicker(consentKind, consent.token)
                val states = withContext(Dispatchers.IO) {
                    consent.uris.map { uri ->
                        runCatching {
                            val queryArgs = Bundle().apply {
                                putInt(
                                    MediaStore.QUERY_ARG_MATCH_TRASHED,
                                    MediaStore.MATCH_INCLUDE
                                )
                            }
                            galleryConsentFileState(
                                context.contentResolver.query(
                                    uri,
                                    arrayOf(
                                        MediaStore.MediaColumns._ID,
                                        MediaStore.MediaColumns.IS_TRASHED
                                    ),
                                    queryArgs, null
                                )
                            )
                        }.getOrDefault(GalleryConsentFileState.UNKNOWN)
                    }
                }
                val confirmed = states.count {
                    galleryConsentActionConfirmed(consent.action, it) == true
                }
                val unknown = states.count { it == GalleryConsentFileState.UNKNOWN }
                GalleryPendingConsentStore(context).clear(consent.token)
                if (consent.action == "folder_move") clearCopyDoneMoveRecord()
                refreshKey++
                galleryActionMessage =
                    "A previous Gallery ${consent.action.replace('_', ' ')} request was interrupted. " +
                        "$confirmed of ${consent.uris.size} file(s) are confirmed in the requested state; " +
                        "$unknown could not be checked. Gallery was refreshed; no further action was taken."
            }
        }
    }

    var mediaLoaded by remember(refreshKey, hasAccess) { mutableStateOf(false) }
    var trashMediaLoaded by remember(refreshKey, hasAccess) { mutableStateOf(false) }
    val media by produceState(
        initialValue = emptyList<DeviceMediaItem>(),
        key1 = refreshKey,
        key2 = hasAccess
    ) {
        mediaLoaded = false
        value = if (hasAccess) withContext(Dispatchers.IO) {
            queryDeviceMedia(context)
        } else emptyList()
        mediaLoaded = true
    }
    val trashMedia by produceState(
        initialValue = emptyList<DeviceMediaItem>(),
        key1 = refreshKey,
        key2 = hasAccess
    ) {
        trashMediaLoaded = false
        value = if (hasAccess && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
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
                if (vaultImportMode) "Add from Gallery" else if (startInAlbums) "Folders" else "Gallery",
                modifier = Modifier.weight(1f),
                fontSize = 20.sp,
                fontWeight = FontWeight.Bold,
                color = Color(0xFF17243A),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            if (vaultImportMode) {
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
                val availableTabs = when (vaultImportTargetFolder?.substringBefore('/')) {
                    "Pictures" -> listOf("Photos", "Albums")
                    "Videos" -> listOf("Videos", "Albums")
                    "Audio" -> listOf("Audio", "Albums")
                    else -> listOf("Photos", "Videos", "Audio", "Albums")
                }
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

        if (!hasAccess) {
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
                            finishGallerySystemDialog("device-gallery-permission", consentToken)
                            galleryConsentCallbackStale = false
                            galleryActionMessage = "Could not request media access: ${it.message ?: "Unknown error"}"
                        }
                    }
                }) {
                    Text("Grant Media Access")
                }
            }
        } else {
            if (!hasFullAccess) {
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
                                finishGallerySystemDialog("device-gallery-permission", consentToken)
                                galleryConsentCallbackStale = false
                                galleryActionMessage = "Could not request full media access: ${it.message ?: "Unknown error"}"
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
                selectedTab == "Albums" && selectedAlbum == "__favorites__" -> favoriteMedia
                selectedTab == "Albums" && selectedAlbum != null -> filteredMedia.filter { it.album == selectedAlbum }
                else -> sortedVisibleMedia
            }.filter { item ->
                when (vaultImportTargetFolder?.substringBefore('/')) {
                    "Pictures" -> !item.isVideo && !item.isAudio
                    "Videos" -> item.isVideo
                    "Audio" -> item.isAudio
                    else -> true
                }
            }
            // Vault import selections span every visited album. The normal Gallery
            // selection remains scoped to the currently visible album/location.
            val vaultImportSelectionCandidates = (if (selectedTab == "Albums") filteredMedia else selectionCandidates)
                .filter { item ->
                    when (vaultImportTargetFolder?.substringBefore('/')) {
                        "Pictures" -> !item.isVideo && !item.isAudio
                        "Videos" -> item.isVideo
                        "Audio" -> item.isAudio
                        else -> true
                    }
                }
            if (selectionMode && (
                    selectedTab != "Albums" || selectedAlbum != null ||
                        (vaultImportMode && selectedMediaKeys.isNotEmpty())
                )) {
                val selectedImportUris = VaultGallerySelectionPolicy.selectByKey(
                    if (vaultImportMode) vaultImportSelectionCandidates else selectionCandidates,
                    selectedMediaKeys
                ) { it.mediaKey }
                    .map { it.uri }
                    .distinct()
                val selectedCount = if (vaultImportMode) selectedImportUris.size else selectedMediaKeys.size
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
                                val keys = selectionCandidates.map { it.mediaKey }.toSet()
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
                                requestRestore(trashMedia.filter { it.mediaKey in selectedMediaKeys })
                            }, enabled = selectedMediaKeys.isNotEmpty()) {
                                Text("Restore", color = Color(0xFF16834A), maxLines = 1)
                            }
                            TextButton(onClick = {
                                requestPermanentDelete(trashMedia.filter { it.mediaKey in selectedMediaKeys })
                            }, enabled = selectedMediaKeys.isNotEmpty()) {
                                Text("Delete", color = MaterialTheme.colorScheme.error, maxLines = 1)
                            }
                        } else {
                            TextButton(onClick = {
                                requestTrash(media.filter { it.mediaKey in selectedMediaKeys })
                            }, enabled = selectedMediaKeys.isNotEmpty()) {
                                Text("Delete", color = MaterialTheme.colorScheme.error, maxLines = 1)
                            }
                            Button(
                                onClick = {
                                    val selectedUploadUris = media
                                        .filter { it.mediaKey in selectedMediaKeys }
                                        .map { it.uri }
                                        .distinct()
                                    if (selectedUploadUris.isNotEmpty()) {
                                        onUploadSelected?.invoke(selectedUploadUris)
                                    }
                                },
                                enabled = selectedMediaKeys.isNotEmpty() && onUploadSelected != null,
                                contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 12.dp, vertical = 8.dp)
                            ) {
                                Text("Upload (${selectedMediaKeys.size})", maxLines = 1, softWrap = false, fontSize = 12.sp)
                            }
                        }
                    }
                }
            }

            when (selectedTab) {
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
                    val albums = filteredMedia.groupBy { it.album }.toList().sortedBy { it.first.lowercase() }
                    if (selectedAlbum != null) {
                        val albumMedia = when (selectedAlbum) {
                            "__favorites__" -> favoriteMedia
                            "__recycle_bin__" -> filteredTrashMedia
                            else -> filteredMedia.filter { it.album == selectedAlbum }
                        }.filter { item ->
                            when (vaultImportTargetFolder?.substringBefore('/')) {
                                "Pictures" -> !item.isVideo && !item.isAudio
                                "Videos" -> item.isVideo
                                "Audio" -> item.isAudio
                                else -> true
                            }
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
                                        else -> selectedAlbum.orEmpty()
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
                        LazyColumn(
                            modifier = Modifier.fillMaxSize(),
                            contentPadding = androidx.compose.foundation.layout.PaddingValues(
                                horizontal = 10.dp,
                                vertical = 8.dp
                            ),
                            verticalArrangement = Arrangement.spacedBy(9.dp)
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
                                    shape = RoundedCornerShape(18.dp),
                                    colors = CardDefaults.cardColors(containerColor = Color(0xFFFFEEF1)),
                                    elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
                                ) {
                                    Row(Modifier.fillMaxWidth().padding(13.dp), verticalAlignment = Alignment.CenterVertically) {
                                        Box(Modifier.size(48.dp).clip(RoundedCornerShape(14.dp)).background(Color.White.copy(alpha = .85f)),
                                            contentAlignment = Alignment.Center) {
                                            Icon(Icons.Default.Favorite, contentDescription = null, tint = Color(0xFFE34B67), modifier = Modifier.size(27.dp))
                                        }
                                        Spacer(Modifier.width(11.dp))
                                        Column(Modifier.weight(1f)) {
                                            Text("Favorites", color = Color(0xFF17243A), fontSize = 13.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                            Text("${favoriteMedia.size} items", color = Color(0xFF536176), fontSize = 11.sp)
                                            Text("Saved here without moving originals", color = Color(0xFF5B6B82), fontSize = 11.sp, maxLines = 2)
                                        }
                                    }
                                }
                            }
                            items(albums, key = { it.first }) { albumEntry ->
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
                                    shape = RoundedCornerShape(18.dp),
                                    colors = CardDefaults.cardColors(containerColor = folderTint),
                                    elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
                                ) {
                                    Row(Modifier.fillMaxWidth().padding(13.dp), verticalAlignment = Alignment.CenterVertically) {
                                        Box(Modifier.size(48.dp).clip(RoundedCornerShape(14.dp)).background(Color.White.copy(alpha = .82f)),
                                            contentAlignment = Alignment.Center) {
                                            val coverItem = albumItems.firstOrNull()
                                            if (coverItem != null) {
                                                AsyncImage(
                                                    model = if (coverItem.isVideo) ImageRequest.Builder(context).data(coverItem.uri).videoFrameMillis(1_000).crossfade(true).build() else coverItem.uri,
                                                    imageLoader = videoImageLoader,
                                                    contentDescription = "$albumName album cover",
                                                    contentScale = ContentScale.Crop,
                                                    modifier = Modifier.fillMaxSize()
                                                )
                                            } else {
                                                Icon(folderIcon, contentDescription = null, tint = when {
                                                    "camera" in folderKey -> Color(0xFF2689E8)
                                                    "download" in folderKey -> Color(0xFF20A66A)
                                                    albumItems.all { it.isVideo } -> Color(0xFF9B59D0)
                                                    else -> Color(0xFFE59A2F)
                                                }, modifier = Modifier.size(27.dp))
                                            }
                                        }
                                        Spacer(Modifier.width(11.dp))
                                        Column(Modifier.weight(1f)) {
                                            Text(albumName, color = Color(0xFF17243A), fontSize = 13.sp,
                                                fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                            Text("${albumItems.size} items", color = Color(0xFF536176), fontSize = 10.sp)
                                            Text(formatGallerySize(albumItems.sumOf { it.sizeBytes }).ifBlank { "Media folder" },
                                                color = Color(0xFF5B6B82), fontSize = 10.sp, maxLines = 1)
                                        }
                                    }
                                }
                            }
                            if (!vaultImportMode) {
                                item(key = "recycle-bin-virtual-folder") {
                                    Card(
                                        modifier = Modifier.fillMaxWidth().clickable { selectedAlbum = "__recycle_bin__"; selectedMediaKeys = emptySet() },
                                        shape = RoundedCornerShape(18.dp),
                                        colors = CardDefaults.cardColors(containerColor = Color(0xFFFFF1E8)),
                                        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
                                    ) {
                                        Row(Modifier.fillMaxWidth().padding(13.dp), verticalAlignment = Alignment.CenterVertically) {
                                            Box(Modifier.size(48.dp).clip(RoundedCornerShape(14.dp)).background(Color.White.copy(alpha = .88f)),
                                                contentAlignment = Alignment.Center) {
                                                Icon(Icons.Default.Delete, contentDescription = null, tint = Color(0xFFD66A32), modifier = Modifier.size(27.dp))
                                            }
                                            Spacer(Modifier.width(11.dp))
                                            Column(Modifier.weight(1f)) {
                                                Text("Recycle Bin", color = Color(0xFF17243A), fontSize = 13.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                                Text("${trashMedia.size} items", color = Color(0xFF536176), fontSize = 10.sp)
                                                Text("Restore or permanently delete", color = Color(0xFF5B6B82), fontSize = 9.sp, maxLines = 2)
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
    }
    if (!isAppLocked) previewItem?.let { item ->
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
                                if (consentToken != null) {
                                    finishGallerySystemDialog("device-gallery-vault-move", consentToken)
                                    galleryConsentCallbackStale = false
                                    GalleryPendingConsentStore(context).clear(consentToken)
                                }
                                if (attemptedToken == null) {
                                    pendingTrashTargets = previousTargets
                                    pendingTrashAction = previousAction
                                } else {
                                    pendingTrashTargets = emptyList()
                                    pendingTrashAction = null
                                }
                                galleryActionMessage = "The verified Vault copy is safe. The original remains in Gallery because Android could not open the removal approval: ${it.message ?: "Unknown error"}"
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
                                runCatching {
                                    check(!GalleryPendingOperationStore(context).hasCorruptRecord()) {
                                        "A previous Gallery operation could not be verified. Reopen Gallery so it can be reported and discarded before renaming."
                                    }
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
                                    if (failedToken != null) {
                                        finishGallerySystemDialog("device-gallery-rename", failedToken)
                                        galleryConsentCallbackStale = false
                                        GalleryPendingOperationStore(context).clear("rename", failedToken)
                                    }
                                    renameError = "Could not request rename permission: ${it.message ?: "Unknown error"}"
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
            onDismissRequest = {
                if (pendingDeleteConfirmationAction == "folder_move") {
                    clearCopyDoneMoveRecord()
                    galleryActionMessage = "Removal cancelled. The destination copy is retained and the original remains in Gallery."
                }
                pendingDeleteConfirmationTargets = emptyList()
                pendingDeleteConfirmationAction = null
            },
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
                TextButton(onClick = {
                    val wasFolderMove = pendingDeleteConfirmationAction == "folder_move"
                    if (wasFolderMove) clearCopyDoneMoveRecord()
                    pendingDeleteConfirmationTargets = emptyList()
                    pendingDeleteConfirmationAction = null
                    galleryActionMessage = if (wasFolderMove) {
                        "Removal cancelled. The destination copy is retained and the original remains in Gallery."
                    } else {
                        "Cancelled. No files were changed."
                    }
                }) { Text("No") }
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
        contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 5.dp, vertical = 6.dp),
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
        hasFullMediaAccess = hasFullGalleryAccess(context)
    )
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
 * death. Never deletes anything: an unverifiable partial copy is reported,
 * not silently removed or claimed as success.
 */
private fun reconcileGalleryPendingOperation(
    context: Context,
    orphan: GalleryPendingOperation
): String {
    fun queryNameAndSize(uri: Uri): Pair<String?, Long?>? = runCatching {
        context.contentResolver.query(
            uri,
            arrayOf(
                android.provider.OpenableColumns.DISPLAY_NAME,
                android.provider.OpenableColumns.SIZE
            ),
            null, null, null
        )?.use { cursor ->
            if (!cursor.moveToFirst()) return@use null
            val nameIndex = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
            val sizeIndex = cursor.getColumnIndex(android.provider.OpenableColumns.SIZE)
            (if (nameIndex >= 0) cursor.getString(nameIndex) else null) to
                (if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) cursor.getLong(sizeIndex) else null)
        }
    }.getOrNull()

    return when {
        orphan.operation == "rename" &&
            orphan.phase == GalleryPendingOperation.PHASE_AWAITING_CALLBACK ->
            "A previous rename request was interrupted before it was approved. The original file name is unchanged."
        orphan.operation == "rename" -> {
            val currentName = queryNameAndSize(orphan.mediaUri)?.first
            when {
                currentName == null ->
                    "A previous rename was interrupted and the file could not be checked. Gallery was refreshed."
                currentName == orphan.newName ->
                    "A previous rename had completed before the app restarted: the file is now named $currentName."
                else ->
                    "A previous rename did not complete. The file is still named $currentName."
            }
        }
        orphan.phase == GalleryPendingOperation.PHASE_AWAITING_CALLBACK ->
            "A previous ${orphan.action?.lowercase() ?: "copy/move"} was interrupted before a destination folder was confirmed. It did not start; the original is unchanged."
        orphan.phase == GalleryPendingOperation.PHASE_COPY_DONE_AWAITING_REMOVAL -> {
            val target = orphan.targetUri?.let { queryNameAndSize(Uri.parse(it)) }
            val targetVerified = target != null && target.second != null &&
                orphan.sizeBytes > 0L && target.second == orphan.sizeBytes
            val originalState = runCatching {
                val queryArgs = android.os.Bundle().apply {
                    putInt(
                        android.provider.MediaStore.QUERY_ARG_MATCH_TRASHED,
                        android.provider.MediaStore.MATCH_INCLUDE
                    )
                }
                galleryConsentFileState(
                    context.contentResolver.query(
                        orphan.mediaUri,
                        arrayOf(
                            android.provider.MediaStore.MediaColumns._ID,
                            android.provider.MediaStore.MediaColumns.IS_TRASHED
                        ),
                        queryArgs, null
                    )
                )
            }.getOrDefault(GalleryConsentFileState.UNKNOWN)
            buildString {
                append("A previous move was interrupted after the destination copy")
                if (targetVerified) {
                    append(" (${target?.first ?: "copied file"}) was verified")
                } else {
                    append(" could not be verified")
                }
                append(". ")
                when (originalState) {
                    GalleryConsentFileState.ACTIVE ->
                        append("The original is still in Gallery; delete it manually only if the copy is complete. No further deletion was attempted.")
                    GalleryConsentFileState.TRASHED ->
                        append("The original is already in Recycle Bin. No further deletion was attempted.")
                    GalleryConsentFileState.MISSING ->
                        append("The original no longer exists.")
                    GalleryConsentFileState.UNKNOWN ->
                        append("The original could not be checked. No further deletion was attempted.")
                }
            }
        }
        else ->
            "A previous ${orphan.action?.lowercase() ?: "copy/move"} was interrupted while copying. The original is unchanged; check the destination folder for a partial file before retrying."
    }
}

private fun copyGalleryItemToFolder(
    context: Context,
    item: DeviceMediaItem,
    treeUri: Uri
): Uri {
    val resolver = context.contentResolver
    val treeDocumentId = DocumentsContract.getTreeDocumentId(treeUri)
    val parentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, treeDocumentId)
    val mime = resolver.getType(item.uri) ?: when { item.isVideo -> "video/*"; item.isAudio -> "audio/*"; else -> "image/*" }
    val target = DocumentsContract.createDocument(resolver, parentUri, mime, item.name)
        ?: throw IllegalStateException("The selected folder did not create a destination file.")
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
    } catch (failure: Exception) {
        runCatching { DocumentsContract.deleteDocument(resolver, target) }
        throw failure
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
