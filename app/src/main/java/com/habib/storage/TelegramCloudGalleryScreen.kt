package com.habib.storage

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.InsertDriveFile
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.VideoLibrary
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Sort
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.platform.LocalContext
import com.habib.storage.cloud.CloudDownloadExportService
import com.habib.storage.cloud.CloudDownloadLocationRepository
import com.habib.storage.cloud.CloudConnectionState
import com.habib.storage.cloud.CloudProvider
import com.habib.storage.cloud.SharedPreferencesCloudAccountRepository
import com.habib.storage.cloud.TelegramCloudAccountCatalog
import com.habib.storage.cloud.TelegramCloudCatalogAccessService
import com.habib.storage.cloud.TelegramCloudFilePreviewService
import com.habib.storage.cloud.TelegramCloudGallerySessionHolder
import com.habib.storage.cloud.TelegramCloudCatalogEntry
import com.habib.storage.cloud.TelegramCloudUploadQueueStore
import com.habib.storage.cloud.telegramCloudUploadRequiresPostUnlockRecovery
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.collect
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.File
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.os.Build
import java.util.concurrent.atomic.AtomicBoolean
import java.text.DateFormat
import java.util.Date

private val CloudGalleryInk = Color(0xFF17243A)
private val CloudGalleryMuted = Color(0xFF5B6B82)
private val CloudGalleryMutedIcon = Color(0xFF718096)
internal const val TELEGRAM_CLOUD_GALLERY_THUMBNAIL_PARALLELISM = 1
internal const val TELEGRAM_CLOUD_GALLERY_THUMBNAIL_MAX_DOWNLOAD_BYTES = 20L * 1024L * 1024L
private val CloudGalleryThumbnailSemaphore = Semaphore(TELEGRAM_CLOUD_GALLERY_THUMBNAIL_PARALLELISM)

/** Returns a user-facing reason when a Cloud file cannot be rendered in the in-app viewer. */
internal fun telegramCloudPreviewUnsupportedReason(displayName: String, mimeType: String?): String? {
    val extension = displayName.substringAfterLast('.', "").lowercase()
    val mime = mimeType?.substringBefore(';')?.trim()?.lowercase().orEmpty()
    val supportedExtensions = setOf(
        "jpg", "jpeg", "png", "webp", "gif", "bmp", "heic", "heif",
        "mp4", "m4v", "3gp", "webm", "mkv", "mov",
        "mp3", "m4a", "aac", "wav", "ogg", "flac", "opus", "amr",
        "pdf"
    )
    val supportedMime = mime == "application/pdf" ||
        mime.startsWith("image/") || mime.startsWith("video/") || mime.startsWith("audio/")
    if (supportedMime || extension in supportedExtensions) return null
    val type = mime.takeIf { it.isNotBlank() } ?: extension.takeIf { it.isNotBlank() }?.let { ".$it" } ?: "unknown"
    return "This file type ($type) cannot be previewed inside Habib Storage. It was not downloaded. Use Save to Phone to open it with another app."
}

internal fun telegramCloudGalleryShouldOpenPreviewDirectly(
    hasCachedFile: Boolean,
    hasSessionPassword: Boolean = false
): Boolean = hasCachedFile || hasSessionPassword

internal fun telegramCloudGalleryPreviewProgressPercent(downloadedBytes: Long, totalBytes: Long): Int? =
    if (totalBytes > 0L) {
        ((downloadedBytes.coerceIn(0L, totalBytes) * 100L) / totalBytes).toInt()
    } else null

internal enum class TelegramCloudPreviewBackAction { NONE, CANCEL, SHOW_WORKING }

internal fun telegramCloudGalleryPreviewBackAction(
    isBusy: Boolean,
    vaultImportHandedOff: Boolean,
    cancelAlreadyRequested: Boolean
): TelegramCloudPreviewBackAction = when {
    !isBusy || cancelAlreadyRequested -> TelegramCloudPreviewBackAction.NONE
    vaultImportHandedOff -> TelegramCloudPreviewBackAction.SHOW_WORKING
    else -> TelegramCloudPreviewBackAction.CANCEL
}

internal fun telegramCloudGalleryBackShouldCancelPreview(previewBusy: Boolean): Boolean = previewBusy

internal fun telegramCloudGalleryShouldStartPreviewImmediately(hasSessionPassword: Boolean): Boolean =
    hasSessionPassword

internal fun telegramCloudGalleryPreviewActionLabel(hasError: Boolean): String =
    if (hasError) "Retry" else "Preview"

internal fun telegramCloudEpochMismatchRetryMessage(operation: String): String =
    "$operation could not update this Gallery session because it changed during the operation. Refresh Cloud Gallery and retry."

internal fun telegramCloudThumbnailShouldDownload(
    hasCachedPreview: Boolean,
    isVideo: Boolean,
    originalSizeBytes: Long = 1L
): Boolean = !hasCachedPreview && !isVideo &&
    originalSizeBytes in 1L..TELEGRAM_CLOUD_GALLERY_THUMBNAIL_MAX_DOWNLOAD_BYTES

internal fun telegramCloudThumbnailCanUseCachedPreview(hasCachedPreview: Boolean): Boolean =
    hasCachedPreview

/**
 * Owns a thumbnail cache lease from the instant acquisition reports it.
 * The callback closes the cancellation hand-off gap: even if acquire throws
 * immediately after obtaining a file, this scope releases that lease once.
 */
internal suspend fun <T> withTelegramCloudThumbnailLease(
    acquire: suspend (onLeaseAcquired: (File) -> Unit) -> File?,
    release: (File) -> Unit,
    consume: suspend (File) -> T
): T? {
    var leasedFile: File? = null
    return try {
        val acquired = acquire { file -> leasedFile = file }
        if (leasedFile == null) leasedFile = acquired
        val file = leasedFile ?: return null
        consume(file)
    } finally {
        leasedFile?.let(release)
        leasedFile = null
    }
}

/** Add-media navigation is blocked only while a remote delete is actively running. */
internal fun telegramCloudGalleryAddMediaEnabled(
    deleteBusy: Boolean,
    batchDeleteBusy: Boolean
): Boolean = !deleteBusy && !batchDeleteBusy

internal fun telegramCloudGalleryAddMediaLabel(mediaCategory: String): String = when (mediaCategory) {
    "Photos" -> "+ Add Photos"
    "Videos" -> "+ Add Videos"
    else -> "+ Add Media"
}


internal fun telegramCloudGalleryShouldInvalidateSessionPassword(failureMessage: String?): Boolean =
    failureMessage?.contains("password is incorrect", ignoreCase = true) == true

internal fun <T> telegramCloudGalleryRequestSaveToPhone(
    entry: T,
    startSave: (T, CharArray) -> Unit
) {
    startSave(entry, charArrayOf())
}

internal fun <T> telegramCloudGalleryRequestSaveToVault(
    entry: T,
    startSave: (T, CharArray) -> Unit
) {
    startSave(entry, charArrayOf())
}

internal fun telegramCloudGalleryCanSaveToVaultWithoutPassword(
    hasSessionPassword: Boolean,
    hasCachedFile: Boolean
): Boolean = hasSessionPassword || hasCachedFile

internal fun telegramCloudVaultImportAlreadyExists(
    activeFileIds: Set<String>,
    recycleBinFileIds: Set<String>,
    targetFileId: String
): Boolean = targetFileId in activeFileIds || targetFileId in recycleBinFileIds

internal fun telegramCloudVaultImportFileId(accountId: String, entryId: String): String {
    require(accountId.isNotBlank() && entryId.isNotBlank())
    val identity = "telegram-cloud-vault:$accountId:$entryId"
    return java.util.UUID.nameUUIDFromBytes(identity.toByteArray(Charsets.UTF_8)).toString()
}

internal fun telegramCloudGalleryShouldDecodeFullSizeImage(
    hasCachedBitmap: Boolean,
    cachedBitmapIsThumbnail: Boolean
): Boolean = !hasCachedBitmap || cachedBitmapIsThumbnail

internal fun telegramCloudGalleryShouldDecodeFullSizeVideoPoster(
    hasCachedPoster: Boolean,
    cachedPosterIsThumbnail: Boolean
): Boolean = !hasCachedPoster || cachedPosterIsThumbnail

internal fun telegramCloudGalleryRequestAddMedia(
    accountId: String,
    category: String,
    onAddMedia: (String, String) -> Unit
) {
    onAddMedia(accountId, category)
}

internal fun telegramCloudGalleryCreateAddMediaHandler(
    selectTargetAccount: (String) -> Unit,
    setPickerTab: (String) -> Unit,
    navigateTo: (String) -> Unit
): (String, String) -> Unit = { targetAccountId, category ->
    selectTargetAccount(targetAccountId)
    setPickerTab(category)
    navigateTo("Upload Manager")
}

@Composable
internal fun TelegramCloudGalleryScreen(
    accountId: String? = null,
    onBack: (() -> Unit)? = null,
    onAddMedia: (String, String) -> Unit,
    screenOffSignal: () -> Int = { 0 },
    onScreenOffDuringOperation: (Int) -> Unit = {},
    onSaveToVault: (
        TelegramCloudCatalogEntry,
        File,
        (String) -> Unit,
        (Boolean, String) -> Unit
    ) -> Unit = { _, _, _, complete -> complete(false, "Private Vault import is unavailable.") },
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val repository = remember(context) { SharedPreferencesCloudAccountRepository(context) }
    val accessService = remember(context) { TelegramCloudCatalogAccessService(context) }
    val previewService = remember(context) { TelegramCloudGallerySessionHolder.previewService(context) }
    val downloadLocationRepository = remember(context) { CloudDownloadLocationRepository(context) }
    val downloadExportService = remember(context) { CloudDownloadExportService(context) }
    var accounts by remember { mutableStateOf(emptyList<com.habib.storage.cloud.CloudAccount>()) }
    LaunchedEffect(repository) {
        accounts = withContext(Dispatchers.IO) { repository.getAccounts() }
    }
    val connectedAccounts = accounts.filter {
        it.provider == CloudProvider.TELEGRAM &&
            it.enabled &&
            it.connectionState == CloudConnectionState.CONNECTED &&
            (accountId == null || it.id == accountId)
    }
    var selectedAccountId by remember(accountId) {
        mutableStateOf(accountId ?: connectedAccounts.firstOrNull()?.id.orEmpty())
    }
    LaunchedEffect(accounts, accountId) {
        if (selectedAccountId.isBlank()) {
            selectedAccountId = accountId ?: connectedAccounts.firstOrNull()?.id.orEmpty()
        }
    }
    var password by remember { mutableStateOf("") }
    var catalog by remember(accountId) {
        mutableStateOf(accountId?.let { TelegramCloudGallerySessionHolder.catalog(it, screenOffSignal()) })
    }
    var busy by remember { mutableStateOf(false) }
    var unlockJob by remember { mutableStateOf<Job?>(null) }
    var unlockCancelRequested by remember { mutableStateOf(false) }
    var refreshJob by remember { mutableStateOf<Job?>(null) }
    var refreshCancelRequested by remember { mutableStateOf(false) }
    var isRefreshing by remember { mutableStateOf(false) }
    var unlockProgress by remember { mutableStateOf<String?>(null) }
    var postUnlockRecoveryBusy by remember { mutableStateOf(false) }
    var postUnlockRecoveryPendingCount by remember { mutableStateOf(0) }
    var postUnlockRecoverySuccessCount by remember { mutableStateOf(0) }
    var postUnlockRecoveryFailedCount by remember { mutableStateOf(0) }
    var postUnlockRecoveryStatus by remember { mutableStateOf<String?>(null) }
    var postUnlockRecoveryWarning by remember { mutableStateOf<String?>(null) }
    var postUnlockRecoveryJob by remember { mutableStateOf<Job?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var warningDismissed by remember(catalog) { mutableStateOf(false) }
    var search by remember { mutableStateOf("") }
    var currentFolder by remember { mutableStateOf("") }
    var mediaCategory by remember { mutableStateOf<String?>(null) }
    var recentOnly by remember { mutableStateOf(false) }
    var newestFirst by remember { mutableStateOf(true) }
    var previewEntry by remember { mutableStateOf<TelegramCloudCatalogEntry?>(null) }
    var previewPassword by remember { mutableStateOf("") }
    var previewBusy by remember { mutableStateOf(false) }
    var previewJob by remember { mutableStateOf<Job?>(null) }
    var previewCancelRequested by remember { mutableStateOf(false) }
    var vaultImportHandedOff by remember { mutableStateOf(false) }
    var previewDownloadPercent by remember { mutableStateOf<Int?>(null) }
    var previewDownloadedBytes by remember { mutableStateOf(0L) }
    var previewTotalBytes by remember { mutableStateOf(0L) }
    var thumbnailRevision by remember { mutableStateOf(0) }
    val thumbnailDurations = remember { mutableStateMapOf<String, String>() }
    var previewOperationLabel by remember { mutableStateOf("Downloading encrypted file") }
    var previewSuccess by remember { mutableStateOf<String?>(null) }
    var previewError by remember { mutableStateOf<String?>(null) }
    var previewFile by remember { mutableStateOf<File?>(null) }
    var previewCacheEntryId by remember { mutableStateOf<String?>(null) }
    var previewDisplayName by remember { mutableStateOf("") }
    var previewDisplayMimeType by remember { mutableStateOf<String?>(null) }
    var refreshPassword by remember { mutableStateOf("") }
    var showRefreshPassword by remember { mutableStateOf(false) }
    var renameEntry by remember { mutableStateOf<TelegramCloudCatalogEntry?>(null) }
    var renameName by remember { mutableStateOf("") }
    var renamePassword by remember { mutableStateOf("") }
    var renameBusy by remember { mutableStateOf(false) }
    var renameJob by remember { mutableStateOf<Job?>(null) }
    var renameCancelRequested by remember { mutableStateOf(false) }
    var renameError by remember { mutableStateOf<String?>(null) }
    var deleteEntry by remember { mutableStateOf<TelegramCloudCatalogEntry?>(null) }
    var deletePassword by remember { mutableStateOf("") }
    var deleteBusy by remember { mutableStateOf(false) }
    var deleteJob by remember { mutableStateOf<Job?>(null) }
    var deleteCancelRequested by remember { mutableStateOf(false) }
    var deleteError by remember { mutableStateOf<String?>(null) }
    var selectionMode by remember { mutableStateOf(false) }
    var selectedEntryIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    var batchDeleteDialog by remember { mutableStateOf(false) }
    var batchDeletePassword by remember { mutableStateOf("") }
    var batchDeleteBusy by remember { mutableStateOf(false) }
    val batchDeleteCancelSignal = remember { AtomicBoolean(false) }
    // Consume Back while any Cloud Gallery operation is active so the parent
    // Vault screen cannot be dismissed underneath an in-flight operation.
    val cloudGalleryBusy = busy || previewBusy || renameBusy || deleteBusy || batchDeleteBusy
    val previewBackMessage = "Cloud file operation is running. Cancel it below before leaving this screen."
    val cancelPreviewOperation: () -> Unit = {
        when (telegramCloudGalleryPreviewBackAction(previewBusy, vaultImportHandedOff, previewCancelRequested)) {
            TelegramCloudPreviewBackAction.CANCEL -> {
                previewCancelRequested = true
                previewError = "Cancellation requested. The Cloud file operation is stopping and temporary files will be cleaned up."
                previewJob?.cancel()
            }
            TelegramCloudPreviewBackAction.SHOW_WORKING -> {
                previewError = "Working… Private Vault import is already in progress and cannot be cancelled here. Wait for it to finish."
            }
            TelegramCloudPreviewBackAction.NONE -> Unit
        }
    }
    val dismissPreviewDialog: () -> Unit = {
        if (previewBusy) cancelPreviewOperation()
        else {
            previewEntry = null
            previewPassword = ""
            previewError = null
        }
    }
    var batchDeleteError by remember { mutableStateOf<String?>(null) }
    var observedScreenOffGeneration by remember { mutableStateOf(screenOffSignal()) }
    var observedAccountParameter by remember { mutableStateOf(accountId) }
    val currentScreenOffGeneration = screenOffSignal()
    val sessionPasswordAvailable = TelegramCloudGallerySessionHolder.hasPassword(selectedAccountId, currentScreenOffGeneration)

    // Recovery is intentionally independent of the unlock timeout and does not
    // participate in cloudGalleryBusy, so it never blocks Gallery interaction.
    val startPostUnlockRecovery: (String, Long, CharArray) -> Unit = { recoveryAccountId, recoveryChannelId, recoveryPassword ->
        val recoveryGeneration = screenOffSignal()
        val recoverySessionEpoch = TelegramCloudGallerySessionHolder.captureSessionEpoch(context)
        postUnlockRecoveryJob?.cancel()
        postUnlockRecoveryBusy = true
        postUnlockRecoveryPendingCount = 0
        postUnlockRecoverySuccessCount = 0
        postUnlockRecoveryFailedCount = 0
        postUnlockRecoveryWarning = null
        postUnlockRecoveryStatus = "Preparing background Cloud recovery…"
        postUnlockRecoveryJob = scope.launch {
            try {
                postUnlockRecoveryPendingCount = withContext(Dispatchers.IO) {
                    runCatching {
                        TelegramCloudUploadQueueStore(context).getAll().count { job ->
                            job.accountId == recoveryAccountId && telegramCloudUploadRequiresPostUnlockRecovery(job.state)
                        }
                    }.getOrDefault(0)
                }
                postUnlockRecoveryStatus = if (postUnlockRecoveryPendingCount > 0) {
                    "Resuming $postUnlockRecoveryPendingCount pending upload(s) in background…"
                } else {
                    "Finishing Cloud catalogue recovery in background…"
                }
                val result = accessService.recoverPostUnlockWork(
                    accountId = recoveryAccountId,
                    channelId = recoveryChannelId,
                    password = recoveryPassword,
                    onProgress = { stage -> scope.launch { postUnlockRecoveryStatus = stage } }
                )
                postUnlockRecoverySuccessCount = result.resumedUploadCount
                postUnlockRecoveryFailedCount = result.failedUploadCount
                postUnlockRecoveryWarning = result.warning
                postUnlockRecoveryStatus = when {
                    result.failedUploadCount > 0 -> "Some uploads need attention."
                    result.resumedUploadCount > 0 -> "${result.resumedUploadCount} upload(s) completed."
                    result.warning != null -> "Cloud recovery finished with a warning."
                    else -> "Cloud Gallery is up to date."
                }
                if (screenOffSignal() == recoveryGeneration && selectedAccountId == recoveryAccountId) {
                    if (TelegramCloudGallerySessionHolder.captureSessionEpoch(context) != recoverySessionEpoch) {
                        postUnlockRecoveryWarning = telegramCloudEpochMismatchRetryMessage("Background Cloud recovery")
                        postUnlockRecoveryStatus = "Cloud recovery needs a refresh."
                    } else if (result.catalog.snapshot == null) {
                        TelegramCloudGallerySessionHolder.invalidateAuthenticatedSession(recoveryAccountId)
                        catalog = result.catalog
                        postUnlockRecoveryWarning = result.catalog.warning
                            ?: "The Cloud catalogue could not be verified. Pending uploads were not published; refresh after recovery."
                        postUnlockRecoveryStatus = "Cloud catalogue needs recovery."
                    } else if (TelegramCloudGallerySessionHolder.establish(result.catalog, recoveryGeneration, recoverySessionEpoch)) {
                        catalog = result.catalog
                    } else {
                        postUnlockRecoveryWarning = telegramCloudEpochMismatchRetryMessage("Background Cloud recovery")
                        postUnlockRecoveryStatus = "Cloud recovery needs a refresh."
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                postUnlockRecoveryWarning = failure.message ?: "Background Cloud recovery failed."
                postUnlockRecoveryStatus = "Cloud recovery needs attention."
            } finally {
                recoveryPassword.fill(Char.MIN_VALUE)
                if (screenOffSignal() == recoveryGeneration && selectedAccountId == recoveryAccountId) {
                    postUnlockRecoveryBusy = false
                    postUnlockRecoveryJob = null
                }
            }
        }
    }

    val clearGallerySessionForScreenOff: (Int) -> Unit = { previousGeneration ->
        TelegramCloudGallerySessionHolder.clear(context)
        catalog = null
        previewFile = null
        previewCacheEntryId = null
        previewEntry = null
        observedScreenOffGeneration = screenOffSignal()
        onScreenOffDuringOperation(previousGeneration)
    }

    LaunchedEffect(currentScreenOffGeneration) {
        if (observedScreenOffGeneration != currentScreenOffGeneration) {
            TelegramCloudGallerySessionHolder.clear(context)
            catalog = null
            previewFile = null
            previewCacheEntryId = null
            previewEntry = null
            observedScreenOffGeneration = currentScreenOffGeneration
        }
    }

    LaunchedEffect(accountId) {
        if (observedAccountParameter != accountId) {
            TelegramCloudGallerySessionHolder.clear(context)
            catalog = null
            previewFile = null
            previewCacheEntryId = null
            previewEntry = null
            observedAccountParameter = accountId
        }
    }

    // Selection must never survive a change in account or visible gallery location.
    LaunchedEffect(selectedAccountId, currentFolder, search, recentOnly, mediaCategory) {
        selectedEntryIds = emptySet()
    }

    val startPreview: (TelegramCloudCatalogEntry, CharArray) -> Unit = { entry, secret ->
        previewEntry = entry
        previewDisplayName = entry.displayName
        previewDisplayMimeType = entry.mimeType
        previewCacheEntryId = entry.entryId
        val unsupportedReason = telegramCloudPreviewUnsupportedReason(entry.displayName, entry.mimeType)
        if (unsupportedReason != null) {
            previewError = null
            secret.fill('\u0000')
        } else {
            previewBusy = true
            previewCancelRequested = false
            previewDownloadPercent = null
            previewDownloadedBytes = 0L
            previewTotalBytes = entry.encryptedSizeBytes
            previewOperationLabel = "Downloading for preview"
            previewSuccess = null
            previewError = null
            val screenOffAtStart = screenOffSignal()
            previewJob = scope.launch {
                var operationSecret: CharArray? = null
                var passwordToRemember: CharArray? = null
                var unshownPreviewFile: File? = null
                try {
                    operationSecret = if (secret.isEmpty()) TelegramCloudGallerySessionHolder.passwordCopy(selectedAccountId, screenOffAtStart) ?: secret else secret
                    passwordToRemember = operationSecret?.takeIf { it.isNotEmpty() }?.copyOf()
                    val decryptedPreview = withTimeout(180_000L) {
                        previewService.downloadForPreview(
                            accountId = selectedAccountId,
                            entry = entry,
                            password = operationSecret ?: secret,
                            sessionGeneration = screenOffAtStart,
                            onLeaseAcquired = { unshownPreviewFile = it }
                        ) { downloaded, total ->
                            withContext(Dispatchers.Main.immediate) {
                                previewDownloadedBytes = downloaded
                                previewTotalBytes = total
                                previewDownloadPercent = telegramCloudGalleryPreviewProgressPercent(downloaded, total)
                            }
                        }
                    }
                    unshownPreviewFile = decryptedPreview
                    if (screenOffSignal() != screenOffAtStart) {
                        clearGallerySessionForScreenOff(screenOffAtStart)
                        return@launch
                    }
                    passwordToRemember?.let { TelegramCloudGallerySessionHolder.rememberPassword(selectedAccountId, screenOffAtStart, it, verificationSucceeded = true) }
                    val decodedThumbnail = withContext(Dispatchers.IO) {
                        createCloudGalleryThumbnail(decryptedPreview, isCloudVideoEntry(entry))
                    }
                    decodedThumbnail?.let { (bitmap, duration) ->
                        if (isCloudVideoEntry(entry)) TelegramCloudGallerySessionHolder.putVideoPoster(selectedAccountId, entry.entryId, bitmap)
                        else TelegramCloudGallerySessionHolder.putImageBitmap(selectedAccountId, entry.entryId, bitmap)
                        duration?.let { thumbnailDurations[entry.entryId] = it }
                        thumbnailRevision++
                    }
                    if (screenOffSignal() != screenOffAtStart) {
                        clearGallerySessionForScreenOff(screenOffAtStart)
                        return@launch
                    }
                    previewFile = decryptedPreview
                    unshownPreviewFile = null
                    previewEntry = null
                } catch (timeout: TimeoutCancellationException) {
                    previewError = "Cloud file preview timed out while downloading or decrypting. Check your connection and try again."
                } catch (cancelled: CancellationException) {
                    if (previewCancelRequested) previewError = "Cloud file preview was cancelled. Temporary preview files were cleaned up." else throw cancelled
                } catch (failure: Exception) {
                    if (telegramCloudGalleryShouldInvalidateSessionPassword(failure.message)) {
                        TelegramCloudGallerySessionHolder.invalidateAuthenticatedSession(selectedAccountId)
                    }
                    previewEntry = entry
                    previewError = failure.message ?: "Could not securely preview this Cloud file."
                } finally {
                    if (screenOffSignal() != screenOffAtStart) clearGallerySessionForScreenOff(screenOffAtStart)
                    passwordToRemember?.fill(Char.MIN_VALUE)
                    operationSecret?.fill(Char.MIN_VALUE)
                    secret.fill('\u0000')
                    unshownPreviewFile?.let(previewService::releasePreviewFile)
                    previewBusy = false
                    previewJob = null
                    previewCancelRequested = false
                }
            }
        }
    }

    val startSaveToPhone: (TelegramCloudCatalogEntry, CharArray) -> Unit = { entry, secret ->
        previewEntry = entry
        previewDisplayName = entry.displayName
        previewDisplayMimeType = entry.mimeType
        previewCacheEntryId = entry.entryId
        previewBusy = true
        previewCancelRequested = false
        previewDownloadPercent = null
        previewDownloadedBytes = 0L
        previewTotalBytes = entry.encryptedSizeBytes
        previewOperationLabel = "Saving to phone"
        previewSuccess = null
        previewError = null
        val screenOffAtStart = screenOffSignal()
        previewJob = scope.launch {
            var plaintextFile: File? = null
            var operationSecret: CharArray? = null
            var passwordToRemember: CharArray? = null
            try {
                val location = withContext(Dispatchers.IO) { downloadLocationRepository.getLocation() }
                    ?: error("Choose a Download Folder in Settings > Cloud Download Location before saving files.")
                val cachedPreview = previewService.getLeasedCachedPreviewFileCancellable(selectedAccountId, entry, screenOffAtStart)
                if (cachedPreview != null) {
                    previewOperationLabel = "Saving cached file to phone"
                    previewDownloadPercent = 100
                    previewDownloadedBytes = cachedPreview.length()
                    previewTotalBytes = entry.originalSizeBytes
                    plaintextFile = cachedPreview
                } else {
                    previewOperationLabel = "Downloading original to phone"
                    previewTotalBytes = entry.encryptedSizeBytes
                    operationSecret = if (secret.isEmpty()) TelegramCloudGallerySessionHolder.passwordCopy(selectedAccountId, screenOffAtStart) ?: secret else secret
                    passwordToRemember = operationSecret?.takeIf { it.isNotEmpty() }?.copyOf()
                    plaintextFile = withTimeout(180_000L) {
                        previewService.downloadForPreview(
                            accountId = selectedAccountId,
                            entry = entry,
                            password = operationSecret ?: secret,
                            allowLargeFiles = true,
                            sessionGeneration = screenOffAtStart,
                            onLeaseAcquired = { plaintextFile = it }
                        ) { downloaded, total ->
                            withContext(Dispatchers.Main.immediate) {
                                previewDownloadedBytes = downloaded
                                previewTotalBytes = total
                                previewDownloadPercent = telegramCloudGalleryPreviewProgressPercent(downloaded, total)
                            }
                        }
                    }
                }
                if (screenOffSignal() != screenOffAtStart) {
                    clearGallerySessionForScreenOff(screenOffAtStart)
                    return@launch
                }
                withContext(Dispatchers.IO) {
                    downloadExportService.export(
                        treeUri = location.treeUri,
                        source = plaintextFile!!.inputStream(),
                        displayName = entry.displayName,
                        mimeType = entry.mimeType,
                        expectedSizeBytes = entry.originalSizeBytes
                    )
                }
                if (screenOffSignal() != screenOffAtStart) {
                    clearGallerySessionForScreenOff(screenOffAtStart)
                    return@launch
                }
                passwordToRemember?.let { TelegramCloudGallerySessionHolder.rememberPassword(selectedAccountId, screenOffAtStart, it, verificationSucceeded = true) }
                previewDownloadPercent = 100
                previewSuccess = "Saved ${entry.displayName} to ${location.displayName}. The encrypted Telegram Cloud original was not changed."
            } catch (timeout: TimeoutCancellationException) {
                previewError = "Saving this Cloud file timed out during download. Check your connection and try again."
            } catch (cancelled: CancellationException) {
                if (previewCancelRequested) previewError = "Saving this Cloud file was cancelled. Temporary files were cleaned up." else throw cancelled
            } catch (failure: Exception) {
                if (telegramCloudGalleryShouldInvalidateSessionPassword(failure.message)) {
                    TelegramCloudGallerySessionHolder.invalidateAuthenticatedSession(selectedAccountId)
                    previewFile = null
                    previewEntry = entry
                }
                previewError = failure.message ?: "Could not securely save this Cloud file to your phone."
            } finally {
                if (screenOffSignal() != screenOffAtStart) clearGallerySessionForScreenOff(screenOffAtStart)
                passwordToRemember?.fill(Char.MIN_VALUE)
                operationSecret?.fill(Char.MIN_VALUE)
                secret.fill('\u0000')
                plaintextFile?.let(previewService::releasePreviewFile)
                previewBusy = false
                previewJob = null
                previewCancelRequested = false
            }
        }
    }

    val startSaveToVault: (TelegramCloudCatalogEntry, CharArray) -> Unit = { entry, secret ->
        previewEntry = entry
        previewDisplayName = entry.displayName
        previewDisplayMimeType = entry.mimeType
        previewCacheEntryId = entry.entryId
        previewBusy = true
        previewCancelRequested = false
        previewDownloadPercent = null
        previewDownloadedBytes = 0L
        previewTotalBytes = entry.encryptedSizeBytes
        previewOperationLabel = "Preparing Vault import"
        previewSuccess = null
        previewError = null
        val screenOffAtStart = screenOffSignal()
        previewJob = scope.launch {
            var operationSecret: CharArray? = null
            var passwordToRemember: CharArray? = null
            var handedOffToVault = false
            var retainedPlaintextFile: File? = null
            try {
                val cached = previewService.getLeasedCachedPreviewFileCancellable(selectedAccountId, entry, screenOffAtStart)
                val plaintextFile = if (cached != null) {
                    previewOperationLabel = "Preparing cached file for Vault import"
                    previewDownloadPercent = 100
                    previewDownloadedBytes = cached.length()
                    previewTotalBytes = entry.originalSizeBytes
                    cached
                } else {
                    operationSecret = if (secret.isEmpty()) {
                        TelegramCloudGallerySessionHolder.passwordCopy(selectedAccountId, screenOffAtStart) ?: secret
                    } else secret
                    passwordToRemember = operationSecret?.takeIf { it.isNotEmpty() }?.copyOf()
                    require(operationSecret?.isNotEmpty() == true) {
                        "Enter the Telegram Cloud password to download this file for Private Vault."
                    }
                    withTimeout(180_000L) {
                        previewService.downloadForPreview(
                            accountId = selectedAccountId,
                            entry = entry,
                            password = operationSecret ?: secret,
                            allowLargeFiles = true,
                            sessionGeneration = screenOffAtStart,
                            onLeaseAcquired = { retainedPlaintextFile = it }
                        ) { downloaded, total ->
                            withContext(Dispatchers.Main.immediate) {
                                previewDownloadedBytes = downloaded
                                previewTotalBytes = total
                                previewDownloadPercent = telegramCloudGalleryPreviewProgressPercent(downloaded, total)
                            }
                        }
                    }
                }
                retainedPlaintextFile = plaintextFile
                if (screenOffSignal() != screenOffAtStart) {
                    clearGallerySessionForScreenOff(screenOffAtStart)
                    return@launch
                }
                val plaintextFileVerified = withContext(Dispatchers.IO) {
                    plaintextFile.isFile && plaintextFile.length() == entry.originalSizeBytes
                }
                require(plaintextFileVerified) {
                    "The Cloud file size could not be verified before Vault import."
                }
                passwordToRemember?.let {
                    TelegramCloudGallerySessionHolder.rememberPassword(
                        selectedAccountId, screenOffAtStart, it, verificationSucceeded = true
                    )
                }
                previewOperationLabel = "Encrypting into Private Vault"
                previewDownloadPercent = null
                vaultImportHandedOff = true
                onSaveToVault(
                    entry,
                    plaintextFile,
                    { stage ->
                        previewOperationLabel = stage
                        previewDownloadPercent = null
                    },
                    { success, status ->
                        vaultImportHandedOff = false
                        retainedPlaintextFile?.let(previewService::releasePreviewFile)
                        retainedPlaintextFile = null
                        previewBusy = false
                        previewJob = null
                        previewCancelRequested = false
                        if (success) {
                            previewSuccess = status
                            previewError = null
                        } else {
                            previewError = status
                        }
                    }
                )
                handedOffToVault = true
            } catch (timeout: TimeoutCancellationException) {
                previewError = "Preparing this Cloud file for Vault import timed out. Check your connection and retry."
            } catch (cancelled: CancellationException) {
                if (previewCancelRequested) {
                    previewError = "Save to Vault was cancelled. No Vault import was confirmed."
                } else throw cancelled
            } catch (failure: Exception) {
                if (telegramCloudGalleryShouldInvalidateSessionPassword(failure.message)) {
                    TelegramCloudGallerySessionHolder.invalidateAuthenticatedSession(selectedAccountId)
                    previewFile = null
                    previewEntry = entry
                }
                previewError = failure.message ?: "Could not prepare this Cloud file for Private Vault."
            } finally {
                if (screenOffSignal() != screenOffAtStart) clearGallerySessionForScreenOff(screenOffAtStart)
                passwordToRemember?.fill(Char.MIN_VALUE)
                operationSecret?.fill(Char.MIN_VALUE)
                if (operationSecret !== secret) secret.fill(Char.MIN_VALUE)
                if (!handedOffToVault) {
                    vaultImportHandedOff = false
                    retainedPlaintextFile?.let(previewService::releasePreviewFile)
                    retainedPlaintextFile = null
                    previewBusy = false
                    previewJob = null
                    previewCancelRequested = false
                }
            }
        }
    }

    val entries = catalog?.snapshot?.entries.orEmpty()
    val normalizedSearch = search.trim().lowercase()
    val photoEntries = entries.filter { isCloudPhotoEntry(it) }
    val videoEntries = entries.filter { isCloudVideoEntry(it) }
    val otherEntries = entries.filter { !isCloudPhotoEntry(it) && !isCloudVideoEntry(it) }
    val categoryEntries = when {
        recentOnly || normalizedSearch.isNotEmpty() -> entries
        mediaCategory == "Photos" -> photoEntries
        mediaCategory == "Videos" -> videoEntries
        mediaCategory == "Other" -> otherEntries
        else -> entries
    }
    val isRootBrowse = mediaCategory == null && !recentOnly && normalizedSearch.isEmpty() && currentFolder.isBlank()
    val visibleEntries = telegramCloudRootVisibleEntries(isRootBrowse, categoryEntries.filter { entry ->
        val inFolder = mediaCategory != null || recentOnly || normalizedSearch.isNotEmpty() || entry.folderPath == currentFolder
        val matchesSearch = normalizedSearch.isEmpty() ||
            entry.displayName.lowercase().contains(normalizedSearch) ||
            entry.folderPath.lowercase().contains(normalizedSearch)
        inFolder && matchesSearch
    }).let { filtered ->
        if (recentOnly || newestFirst) filtered.sortedByDescending { it.uploadedAtEpochMillis }
        else filtered.sortedBy { it.displayName.lowercase() }
    }
    val selectedEntries = visibleEntries.filter { it.entryId in selectedEntryIds }
    val childFolders = if (mediaCategory != null || recentOnly || normalizedSearch.isNotEmpty()) emptyList() else {
        entries.mapNotNull { entry ->
            val prefix = if (currentFolder.isEmpty()) "" else "$currentFolder/"
            if (!entry.folderPath.startsWith(prefix) || entry.folderPath == currentFolder) null
            else entry.folderPath.removePrefix(prefix).substringBefore('/').takeIf { it.isNotBlank() }
        }.distinct().sorted()
    }
    val gridState = rememberLazyGridState()
    val thumbnailAttempts = remember { mutableSetOf<String>() }
    LaunchedEffect(selectedAccountId, currentScreenOffGeneration, sessionPasswordAvailable, visibleEntries) {
        if (!telegramCloudThumbnailShouldGenerate(sessionPasswordAvailable)) return@LaunchedEffect
        coroutineScope {
            val inFlight = mutableSetOf<String>()
            snapshotFlow {
                gridState.layoutInfo.visibleItemsInfo.mapNotNull { it.key as? String }
                    .filter { it.startsWith("entry:") }.map { it.removePrefix("entry:") }
            }.distinctUntilChanged().collect { visibleIds ->
                visibleIds.mapNotNull { id -> visibleEntries.firstOrNull { it.entryId == id } }
                    .filter { isCloudPhotoEntry(it) || isCloudVideoEntry(it) }
                    .forEach { entry ->
                        val attemptKey = "$selectedAccountId:$currentScreenOffGeneration:${entry.hashCode()}"
                        if (attemptKey !in thumbnailAttempts && inFlight.add(attemptKey)) {
                            launch {
                                try {
                                    CloudGalleryThumbnailSemaphore.withPermit {
                                        if (attemptKey in thumbnailAttempts) return@withPermit
                                        val cachedBitmap = if (isCloudVideoEntry(entry))
                                            TelegramCloudGallerySessionHolder.videoPoster(selectedAccountId, entry.entryId)
                                        else TelegramCloudGallerySessionHolder.imageBitmap(selectedAccountId, entry.entryId)
                                        if (cachedBitmap != null) {
                                            thumbnailAttempts.add(attemptKey)
                                            return@withPermit
                                        }
                                        var secret: CharArray? = null
                                        try {
                                            val decoded = withTelegramCloudThumbnailLease(
                                                acquire = { onLeaseAcquired ->
                                                    // Do not add another withContext(Dispatchers.IO) around this
                                                    // cancellable hand-off. The service already owns its IO
                                                    // dispatch and closes cancellation before returning the lease.
                                                    val cachedPreview = previewService.getLeasedCachedPreviewFileCancellable(
                                                        selectedAccountId, entry, currentScreenOffGeneration
                                                    )
                                                    if (cachedPreview != null) onLeaseAcquired(cachedPreview)
                                                    val shouldDownloadForThumbnail = telegramCloudThumbnailShouldDownload(
                                                        cachedPreview != null,
                                                        isCloudVideoEntry(entry),
                                                        entry.originalSizeBytes
                                                    )
                                                    if (shouldDownloadForThumbnail) {
                                                        secret = TelegramCloudGallerySessionHolder.passwordCopy(
                                                            selectedAccountId, currentScreenOffGeneration
                                                        ) ?: return@withTelegramCloudThumbnailLease null
                                                    }
                                                    if (cachedPreview == null && shouldDownloadForThumbnail) {
                                                        previewService.downloadForPreview(
                                                            accountId = selectedAccountId, entry = entry, password = secret!!,
                                                            sessionGeneration = currentScreenOffGeneration,
                                                            onLeaseAcquired = onLeaseAcquired
                                                        )
                                                    } else cachedPreview?.takeIf {
                                                        telegramCloudThumbnailCanUseCachedPreview(it.isFile)
                                                    }
                                                },
                                                release = previewService::releasePreviewFile,
                                                consume = { file ->
                                                    withContext(Dispatchers.IO) {
                                                        createCloudGalleryThumbnail(file, isCloudVideoEntry(entry))
                                                    }
                                                }
                                            )
                                            if (decoded != null && TelegramCloudGallerySessionHolder.hasPassword(selectedAccountId, currentScreenOffGeneration)) {
                                                if (isCloudVideoEntry(entry)) TelegramCloudGallerySessionHolder.putVideoPoster(selectedAccountId, entry.entryId, decoded.first)
                                                else TelegramCloudGallerySessionHolder.putImageBitmap(selectedAccountId, entry.entryId, decoded.first)
                                                decoded.second?.let { thumbnailDurations[entry.entryId] = it }
                                                thumbnailRevision++
                                            }
                                            thumbnailAttempts.add(attemptKey)
                                        } catch (cancelled: CancellationException) {
                                            throw cancelled
                                        } catch (_: Exception) {
                                            thumbnailAttempts.add(attemptKey)
                                        } catch (_: OutOfMemoryError) {
                                            thumbnailAttempts.add(attemptKey)
                                        } finally {
                                            secret?.fill(Char.MIN_VALUE)
                                        }
                                    }
                                } finally {
                                    inFlight.remove(attemptKey)
                                }
                            }
                        }
                    }
            }
        }
    }

    // One shared action keeps the header arrow and system Back in sync.
    val navigateBackWithinGallery: () -> Unit = {
        when {
            selectionMode -> { selectionMode = false; selectedEntryIds = emptySet() }
            normalizedSearch.isNotEmpty() -> search = ""
            recentOnly -> { recentOnly = false; search = "" }
            currentFolder.isNotEmpty() -> currentFolder = currentFolder.substringBeforeLast('/', "")
            mediaCategory != null -> { mediaCategory = null; currentFolder = ""; search = "" }
        }
    }
    BackHandler(
        enabled = cloudGalleryBusy || (catalog != null &&
            (selectionMode || normalizedSearch.isNotEmpty() ||
                recentOnly || currentFolder.isNotEmpty() || mediaCategory != null))
    ) {
        when {
            telegramCloudGalleryBackShouldCancelPreview(previewBusy) -> {
                cancelPreviewOperation()
            }
            cloudGalleryBusy -> error = previewBackMessage
            else -> navigateBackWithinGallery()
        }
    }

    Column(
        modifier.fillMaxSize()
            .clip(RoundedCornerShape(18.dp))
            .background(Color(0xFFF4F7FC))
            .padding(12.dp)
            .then(if (catalog == null) Modifier.imePadding().verticalScroll(rememberScrollState()) else Modifier)
    ) {
        Column(
            Modifier.fillMaxWidth().padding(
                horizontal = if (catalog == null) 10.dp else 4.dp,
                vertical = if (catalog == null) 8.dp else 2.dp
            ),
            verticalArrangement = Arrangement.spacedBy(if (catalog == null) 6.dp else 1.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (onBack != null) {
                    IconButton(enabled = previewBusy || !cloudGalleryBusy, onClick = {
                        when {
                            previewBusy -> cancelPreviewOperation()
                            cloudGalleryBusy -> error = previewBackMessage
                            catalog != null && (
                                selectionMode || normalizedSearch.isNotEmpty() ||
                                    recentOnly || currentFolder.isNotEmpty() || mediaCategory != null
                            ) -> navigateBackWithinGallery()
                            else -> onBack?.invoke()
                        }
                    }) {
                        Icon(Icons.Default.ArrowBack, contentDescription = "Back", tint = MaterialTheme.colorScheme.primary)
                    }
                } else {
                    Icon(Icons.Default.Cloud, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(if (catalog == null) 30.dp else 22.dp))
                }
                if (catalog == null) {
                    Column(Modifier.weight(1f).padding(start = 10.dp)) {
                        Text("Telegram Cloud Gallery", fontSize = 18.sp, fontWeight = FontWeight.Bold, color = CloudGalleryInk, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(
                            if (accountId != null) "Browse encrypted files in this Telegram account"
                            else "Browse encrypted files in your Telegram accounts",
                            fontSize = 12.sp,
                            color = CloudGalleryMuted,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                } else {
                    Column(Modifier.weight(1f).padding(start = 8.dp)) {
                        Text(
                            catalog?.accountName.orEmpty(),
                            fontWeight = FontWeight.Bold,
                            color = CloudGalleryInk,
                            fontSize = 13.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            when {
                                recentOnly -> "Recent files"
                                normalizedSearch.isNotEmpty() -> "Search results"
                                currentFolder.isNotBlank() -> currentFolder
                                mediaCategory != null -> mediaCategory!!
                                else -> "All files"
                            },
                            fontSize = 10.sp,
                            color = CloudGalleryMuted,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
                    IconButton(
                        enabled = previewBusy || !cloudGalleryBusy,
                        onClick = {
                            if (previewBusy) {
                                cancelPreviewOperation()
                            } else if (cloudGalleryBusy) {
                                error = previewBackMessage
                            } else if (catalog == null) {
                                scope.launch {
                                    val refreshedAccounts = withContext(Dispatchers.IO) { repository.getAccounts() }
                                    accounts = refreshedAccounts
                                    if (refreshedAccounts.none { it.id == selectedAccountId && it.enabled && it.connectionState == CloudConnectionState.CONNECTED }) {
                                        TelegramCloudGallerySessionHolder.clear(context)
                                        catalog = null
                                        previewFile = null
                                        previewCacheEntryId = null
                                        previewEntry = null
                                        selectedAccountId = accountId ?: refreshedAccounts.firstOrNull {
                                            it.provider == CloudProvider.TELEGRAM && it.enabled &&
                                                it.connectionState == CloudConnectionState.CONNECTED
                                        }?.id.orEmpty()
                                        catalog = null
                                    }
                                }
                            } else {
                                showRefreshPassword = true
                            }
                        }
                    ) {
                        if (busy) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                        else Icon(Icons.Default.Refresh, contentDescription = if (catalog == null) "Refresh accounts" else "Refresh catalogue")
                    }
                    if (isRefreshing) {
                        TextButton(onClick = {
                            refreshCancelRequested = true
                            error = "Cancelling Cloud Gallery refresh…"
                            refreshJob?.cancel()
                        }) { Text("Cancel refresh") }
                    }
            }

            if (connectedAccounts.isEmpty()) {
                Card(colors = CardDefaults.cardColors(containerColor = Color.White), shape = RoundedCornerShape(16.dp)) {
                    Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("No connected Telegram accounts", fontWeight = FontWeight.Bold, color = CloudGalleryInk)
                        Text("Connect and enable a Telegram account in Cloud Accounts before opening its Cloud Gallery.", color = CloudGalleryMuted, fontSize = 13.sp)
                    }
                }
            } else {
                if (accountId == null) {
                    Text("Telegram account", fontWeight = FontWeight.SemiBold, color = CloudGalleryInk)
                    connectedAccounts.forEach { account ->
                        Row(
                            Modifier.fillMaxWidth().clickable(enabled = !cloudGalleryBusy) {
                                if (selectedAccountId != account.id) {
                                    TelegramCloudGallerySessionHolder.clear(context)
                                    catalog = null
                                    previewFile = null
                                    previewCacheEntryId = null
                                    previewEntry = null
                                    selectedAccountId = account.id
                                    catalog = null
                                    currentFolder = ""
                                    mediaCategory = null
                                    recentOnly = false
                                    search = ""
                                    selectedEntryIds = emptySet()
                                    selectionMode = false
                                    error = null
                                }
                            }.padding(vertical = 2.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            RadioButton(selected = selectedAccountId == account.id, enabled = !cloudGalleryBusy, onClick = {
                                if (selectedAccountId != account.id) {
                                    TelegramCloudGallerySessionHolder.clear(context)
                                    catalog = null
                                    previewFile = null
                                    previewCacheEntryId = null
                                    previewEntry = null
                                }
                                selectedAccountId = account.id
                                catalog = null
                                currentFolder = ""
                                mediaCategory = null
                                recentOnly = false
                                search = ""
                                selectedEntryIds = emptySet()
                                selectionMode = false
                                error = null
                            })
                            Text(account.displayName, color = CloudGalleryInk, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
                if (catalog == null) {
                    OutlinedTextField(
                        value = password,
                        onValueChange = { password = it; error = null },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text("Telegram Cloud password") },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        enabled = !busy
                    )
                    Button(
                        onClick = {
                            if (selectedAccountId.isBlank() || password.isBlank()) {
                                error = "Select an account and enter your Cloud password."
                            } else {
                                busy = true
                                unlockProgress = "Connecting to Telegram…"
                                error = null
                                val unlockAccountId = selectedAccountId
                                val screenOffAtStart = screenOffSignal()
                                val secret = password.toCharArray()
                                password = ""
                                val unlockSessionEpoch = TelegramCloudGallerySessionHolder.captureSessionEpoch(context)
                                unlockCancelRequested = false
                                unlockJob = scope.launch {
                                    var retainedPassword: CharArray? = secret.copyOf()
                                    try {
                                        val unlockedCatalog = withTimeout(90_000L) {
                                            accessService.loadAccountSnapshot(
                                                accountId = unlockAccountId,
                                                password = secret,
                                                deferPostUnlockWork = true,
                                                onProgress = { stage -> scope.launch { unlockProgress = stage } }
                                            )
                                        }
                                        if (screenOffSignal() != screenOffAtStart) {
                                            clearGallerySessionForScreenOff(screenOffAtStart)
                                            return@launch
                                        }
                                        if (selectedAccountId == unlockAccountId) {
                                            if (TelegramCloudGallerySessionHolder.captureSessionEpoch(context) != unlockSessionEpoch) {
                                                error = telegramCloudEpochMismatchRetryMessage("Cloud Gallery unlock")
                                                retainedPassword?.fill(Char.MIN_VALUE)
                                                retainedPassword = null
                                            } else if (unlockedCatalog.snapshot == null) {
                                                // The password marker was valid, but every catalogue copy was damaged.
                                                // Show the explicit warning without establishing a writable session or publishing uploads.
                                                catalog = unlockedCatalog
                                                error = unlockedCatalog.warning
                                                    ?: "The Cloud catalogue could not be verified. Your files were not changed; refresh after recovery."
                                                retainedPassword?.fill(Char.MIN_VALUE)
                                                retainedPassword = null
                                            } else {
                                                val sessionEstablished = TelegramCloudGallerySessionHolder.establish(
                                                    unlockedCatalog, screenOffAtStart, unlockSessionEpoch
                                                )
                                                if (sessionEstablished) {
                                                    catalog = unlockedCatalog
                                                    val recoveryPassword = retainedPassword?.copyOf()
                                                    retainedPassword?.let { TelegramCloudGallerySessionHolder.rememberPassword(unlockAccountId, screenOffAtStart, it, verificationSucceeded = true) }
                                                    retainedPassword?.fill(Char.MIN_VALUE)
                                                    retainedPassword = null
                                                    currentFolder = ""
                                                    val recoveryChannelId = unlockedCatalog.channelId
                                                    if (recoveryPassword != null && recoveryChannelId != null) {
                                                        startPostUnlockRecovery(unlockAccountId, recoveryChannelId, recoveryPassword)
                                                    } else {
                                                        recoveryPassword?.fill(Char.MIN_VALUE)
                                                    }
                                                } else {
                                                    error = telegramCloudEpochMismatchRetryMessage("Cloud Gallery unlock")
                                                    retainedPassword?.fill(Char.MIN_VALUE)
                                                    retainedPassword = null
                                                }
                                            }
                                        }
                                    } catch (timeout: TimeoutCancellationException) {
                                        if (selectedAccountId == unlockAccountId) {
                                            error = "Cloud Gallery unlock timed out while waiting for Telegram or reading the encrypted catalogue. Check your connection and try again."
                                        }
                                    } catch (cancelled: CancellationException) {
                                        if (unlockCancelRequested && selectedAccountId == unlockAccountId) {
                                            error = "Cloud Gallery unlock was cancelled. You can try again."
                                        } else {
                                            throw cancelled
                                        }
                                    } catch (failure: OutOfMemoryError) {
                                        CloudGalleryCrashLog.record(context, "Cloud Gallery unlock ran out of memory", failure)
                                        if (selectedAccountId == unlockAccountId) {
                                            error = "Cloud Gallery ran out of available memory while scanning Telegram. Close other apps and try again. Diagnostic log saved inside Habib Storage."
                                        }
                                    } catch (failure: Exception) {
                                        if (selectedAccountId == unlockAccountId) {
                                            error = failure.message ?: "Could not load this Telegram Cloud catalogue."
                                        }
                                    } finally {
                                        retainedPassword?.fill(Char.MIN_VALUE)
                                        if (screenOffSignal() != screenOffAtStart) clearGallerySessionForScreenOff(screenOffAtStart)
                                        unlockProgress = null
                                        busy = false
                                        unlockJob = null
                                        unlockCancelRequested = false
                                    }
                                }
                            }
                        },
                        enabled = !busy && password.isNotBlank() && selectedAccountId.isNotBlank(),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        if (busy) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                        else Text("Unlock Cloud Gallery")
                    }
                    if (busy) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                unlockProgress ?: "Unlocking Telegram Cloud Gallery…",
                                modifier = Modifier.weight(1f),
                                color = CloudGalleryMuted,
                                fontSize = 12.sp
                            )
                            TextButton(onClick = {
                                unlockCancelRequested = true
                                error = "Cancelling Cloud Gallery unlock…"
                                unlockJob?.cancel()
                            }) { Text("Cancel") }
                        }
                    }
                }
            }

            error?.let {
                CompactExpandableMessage(
                    text = it,
                    color = MaterialTheme.colorScheme.error,
                    maxLines = 2,
                    onDismiss = { error = null }
                )
            }
        }

        if (catalog != null) {
            catalog?.warning?.takeUnless { warningDismissed }?.let { warning ->
                CompactExpandableMessage(
                    text = "Warning: $warning",
                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 3.dp),
                    color = Color(0xFF9A6700),
                    maxLines = 2,
                    onDismiss = { warningDismissed = true }
                )
            }
            if (postUnlockRecoveryBusy || postUnlockRecoveryStatus != null || postUnlockRecoveryWarning != null) {
                Card(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 3.dp),
                    colors = CardDefaults.cardColors(
                        containerColor = if (postUnlockRecoveryWarning != null || postUnlockRecoveryFailedCount > 0) Color(0xFFFFF4E5) else Color(0xFFEAF2FF)
                    ),
                    shape = RoundedCornerShape(10.dp)
                ) {
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        if (postUnlockRecoveryBusy) CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                        Column(Modifier.weight(1f)) {
                            Text(
                                postUnlockRecoveryStatus ?: "Cloud recovery is running…",
                                color = CloudGalleryInk,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                            if (postUnlockRecoveryBusy && postUnlockRecoveryPendingCount > 0) {
                                Text("$postUnlockRecoveryPendingCount upload(s) being checked or resumed", color = CloudGalleryMuted, fontSize = 10.sp)
                            }
                            postUnlockRecoveryWarning?.let {
                                Text(it, color = Color(0xFF9A6700), fontSize = 11.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            }
                        }
                        if (!postUnlockRecoveryBusy && (postUnlockRecoveryWarning != null || postUnlockRecoveryFailedCount > 0)) {
                            TextButton(
                                enabled = sessionPasswordAvailable && catalog?.channelId != null,
                                onClick = {
                                    val retryPassword = TelegramCloudGallerySessionHolder.passwordCopy(selectedAccountId, currentScreenOffGeneration)
                                    val retryChannelId = catalog?.channelId
                                    if (retryPassword != null && retryChannelId != null) {
                                        startPostUnlockRecovery(selectedAccountId, retryChannelId, retryPassword)
                                    } else {
                                        retryPassword?.fill(Char.MIN_VALUE)
                                    }
                                }
                            ) { Text("Retry") }
                        }
                    }
                }
            }
            Column(
                Modifier.fillMaxWidth().padding(horizontal = 2.dp),
                verticalArrangement = Arrangement.spacedBy(1.dp)
            ) {

                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    TextButton(onClick = {
                        selectionMode = !selectionMode
                        selectedEntryIds = emptySet()
                    }) { Text(if (selectionMode) "Cancel" else "Select") }
                    TextButton(onClick = {
                        selectedEntryIds = emptySet()
                        recentOnly = !recentOnly
                        currentFolder = ""
                        mediaCategory = null
                    }) { Text(if (recentOnly) "Browse" else "Recent") }
                    IconButton(onClick = { newestFirst = !newestFirst }) {
                        Icon(Icons.Default.Sort, contentDescription = "Change sort order")
                    }
                    val addMediaCategory = mediaCategory
                    if (accountId != null && (addMediaCategory == "Photos" || addMediaCategory == "Videos")) {
                        Button(
                            modifier = Modifier.heightIn(min = 48.dp),
                            enabled = telegramCloudGalleryAddMediaEnabled(
                                deleteBusy = deleteBusy,
                                batchDeleteBusy = batchDeleteBusy
                            ),
                            onClick = { telegramCloudGalleryRequestAddMedia(selectedAccountId, addMediaCategory, onAddMedia) },
                            shape = RoundedCornerShape(50),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = Color(0xFF1769E0),
                                contentColor = Color.White,
                                disabledContainerColor = Color(0xFF8EA6C8),
                                disabledContentColor = Color.White
                            ),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp)
                        ) {
                            Text(
                                telegramCloudGalleryAddMediaLabel(addMediaCategory),
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1
                            )
                        }
                    }
                    Text(
                        // Keep the visible label synchronized with the existing sort state.
                        if (recentOnly || newestFirst) "Newest first" else "Name A–Z",
                        color = CloudGalleryMuted,
                        fontSize = 11.sp,
                        maxLines = 1
                    )
                }
                if (deleteBusy || batchDeleteBusy) {
                    Text(
                        "Finish the current delete before adding media.",
                        color = CloudGalleryMuted,
                        fontSize = 11.sp,
                        modifier = Modifier.padding(start = 8.dp, top = 2.dp)
                    )
                }
                if (selectionMode) {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        TextButton(onClick = { selectedEntryIds = selectedEntryIds + visibleEntries.map { it.entryId } }) {
                            Text("Select visible")
                        }
                        TextButton(
                            enabled = selectedEntries.isNotEmpty(),
                            onClick = { batchDeletePassword = ""; batchDeleteError = null; batchDeleteDialog = true }
                        ) { Text("Delete (${selectedEntryIds.size})") }
                    }
                }
            }
            OutlinedTextField(
                value = search,
                onValueChange = { search = it; recentOnly = false; selectedEntryIds = emptySet() },
                modifier = Modifier.fillMaxWidth().padding(horizontal = 2.dp, vertical = 1.dp),
                label = { Text("Search files") },
                leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                singleLine = true
            )
            if (isRootBrowse) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 2.dp, vertical = 2.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        CloudGalleryCategoryCard("Photos", photoEntries.size, false, Modifier.weight(1f),
                            onClick = { currentFolder = ""; recentOnly = false; search = ""; mediaCategory = "Photos"; selectedEntryIds = emptySet() })
                        CloudGalleryCategoryCard("Videos", videoEntries.size, true, Modifier.weight(1f),
                            onClick = { currentFolder = ""; recentOnly = false; search = ""; mediaCategory = "Videos"; selectedEntryIds = emptySet() })
                    }
                    if (telegramCloudOtherCategoryVisible(otherEntries.size)) {
                        CloudGalleryCategoryCard("Other files", otherEntries.size, false, Modifier.fillMaxWidth(), isOther = true,
                            onClick = { currentFolder = ""; recentOnly = false; search = ""; mediaCategory = "Other"; selectedEntryIds = emptySet() })
                    }
                }
            }
            LazyVerticalGrid(
                columns = GridCells.Adaptive(minSize = 110.dp),
                state = gridState,
                modifier = Modifier.weight(1f).fillMaxWidth().padding(horizontal = 2.dp),
                contentPadding = PaddingValues(bottom = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                items(childFolders, key = { "folder:$it" }) { folder ->
                    Card(
                        modifier = Modifier.fillMaxWidth().aspectRatio(1f).clickable {
                            currentFolder = if (currentFolder.isBlank()) folder else "$currentFolder/$folder"
                            search = ""
                            recentOnly = false
                        },
                        colors = CardDefaults.cardColors(containerColor = Color.White),
                        shape = RoundedCornerShape(14.dp)
                    ) {
                        Column(Modifier.fillMaxSize().padding(10.dp), horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center) {
                            Icon(Icons.Default.Folder, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(38.dp))
                            Text(folder, color = CloudGalleryInk, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
                items(visibleEntries, key = { "entry:${it.entryId}" }) { entry ->
                    val thumbnail = if (isCloudVideoEntry(entry))
                        TelegramCloudGallerySessionHolder.videoPoster(selectedAccountId, entry.entryId)
                    else TelegramCloudGallerySessionHolder.imageBitmap(selectedAccountId, entry.entryId)
                    @Suppress("UNUSED_VARIABLE")
                    val thumbnailRevisionSnapshot = thumbnailRevision
                    CloudGalleryGridCell(
                        entry = entry, thumbnail = thumbnail, videoDuration = thumbnailDurations[entry.entryId],
                        isPreviewBusy = previewBusy && previewCacheEntryId == entry.entryId,
                        actionsEnabled = !cloudGalleryBusy,
                        selectionMode = selectionMode, selected = entry.entryId in selectedEntryIds,
                        onClick = {
                            if (cloudGalleryBusy) {
                                error = "Another Cloud Gallery operation is running. Wait for it to finish or cancel it first."
                            } else if (selectionMode) {
                                selectedEntryIds = if (entry.entryId in selectedEntryIds) selectedEntryIds - entry.entryId else selectedEntryIds + entry.entryId
                            } else {
                                previewDisplayName = entry.displayName
                                previewDisplayMimeType = entry.mimeType
                                previewCacheEntryId = entry.entryId
                                previewError = null
                                previewEntry = entry
                                previewPassword = ""
                                val previewAccountId = selectedAccountId
                                val previewGeneration = currentScreenOffGeneration
                                if (telegramCloudGalleryShouldStartPreviewImmediately(
                                        TelegramCloudGallerySessionHolder.hasPassword(previewAccountId, previewGeneration)
                                    )) {
                                    // Start the shared cache/download path immediately; the service
                                    // returns a cache hit without network or verifier work.
                                    startPreview(entry, charArrayOf())
                                } else {
                                    scope.launch {
                                        val cachedFile = previewService.getLeasedCachedPreviewFileCancellable(previewAccountId, entry, previewGeneration)
                                        if (selectedAccountId != previewAccountId || screenOffSignal() != previewGeneration) {
                                            cachedFile?.let(previewService::releasePreviewFile)
                                            return@launch
                                        }
                                        if (cachedFile != null) {
                                            previewEntry = null
                                            previewFile = cachedFile
                                        } else {
                                            previewFile = null
                                            previewEntry = entry
                                        }
                                    }
                                }
                            }
                        },
                        onLongPress = {
                            if (!selectionMode) { selectionMode = true; selectedEntryIds = setOf(entry.entryId) }
                            else selectedEntryIds = selectedEntryIds + entry.entryId
                        },
                        onToggleSelection = { checked ->
                            selectedEntryIds = if (checked) selectedEntryIds + entry.entryId else selectedEntryIds - entry.entryId
                        },
                        onRename = { renameEntry = entry; renameName = entry.displayName; renamePassword = ""; renameError = null },
                        onDelete = { deleteEntry = entry; deletePassword = ""; deleteError = null },
                        onSaveToPhone = {
                            if (sessionPasswordAvailable) {
                                telegramCloudGalleryRequestSaveToPhone(entry, startSaveToPhone)
                            } else {
                                previewEntry = entry
                                previewPassword = ""
                                previewError = null
                                previewSuccess = null
                            }
                        },
                        onSaveToVault = {
                            previewEntry = entry
                            previewPassword = ""
                            previewError = null
                            previewSuccess = null
                            val vaultAccountId = selectedAccountId
                            val vaultGeneration = currentScreenOffGeneration
                            scope.launch {
                                val hasCachedFile = withContext(Dispatchers.IO) {
                                    previewService.getCachedPreviewFile(vaultAccountId, entry, vaultGeneration) != null
                                }
                                if (selectedAccountId != vaultAccountId || screenOffSignal() != vaultGeneration) return@launch
                                if (!previewBusy && telegramCloudGalleryCanSaveToVaultWithoutPassword(
                                        TelegramCloudGallerySessionHolder.hasPassword(vaultAccountId, vaultGeneration), hasCachedFile
                                    )
                                ) {
                                    telegramCloudGalleryRequestSaveToVault(entry, startSaveToVault)
                                } else if (!previewBusy) {
                                    // The password prompt is shown only when neither a verified session
                                    // password nor this entry's authenticated cache file is available.
                                }
                            }
                        }
                    )
                }
                if (childFolders.isEmpty() && visibleEntries.isEmpty()) {
                    item {
                        Column(Modifier.fillMaxWidth().padding(28.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                            Icon(Icons.Default.Cloud, contentDescription = null, tint = CloudGalleryMutedIcon, modifier = Modifier.size(38.dp))
                            Text(if (entries.isEmpty()) "No files uploaded yet" else "No matching files", color = CloudGalleryInk, fontWeight = FontWeight.SemiBold)
                            Text("Uploads to this Telegram account will appear here after catalogue sync.", color = CloudGalleryMuted, fontSize = 12.sp)
                        }
                    }
                }
            }
        }
    }

    if (batchDeleteDialog) {
        AlertDialog(
            onDismissRequest = { if (!batchDeleteBusy) { batchDeleteDialog = false; batchDeletePassword = ""; batchDeleteError = null } },
            title = { Text("Delete selected Cloud files?") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Permanently delete ${selectedEntries.size} selected file(s) from this Telegram account only. Mirrored copies in other accounts, phone originals, and Private Vault files remain untouched.", fontSize = 12.sp)
                    Text(
                        selectedEntries.take(8).joinToString("\n") { "• ${it.displayName}" },
                        color = CloudGalleryMuted, fontSize = 12.sp, maxLines = 8,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (selectedEntries.size > 8) {
                        Text("and ${selectedEntries.size - 8} more file(s)", color = CloudGalleryMuted, fontSize = 11.sp)
                    }
                        if (!sessionPasswordAvailable) OutlinedTextField(
                            value = batchDeletePassword,
                            onValueChange = { batchDeletePassword = it; batchDeleteError = null },
                            label = { Text("Telegram Cloud password") },
                            singleLine = true,
                            visualTransformation = PasswordVisualTransformation(),
                            enabled = !batchDeleteBusy
                        )
                    batchDeleteError?.let { Text(it, color = MaterialTheme.colorScheme.error, fontSize = 12.sp) }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = !batchDeleteBusy && (sessionPasswordAvailable || batchDeletePassword.isNotBlank()) && selectedEntries.isNotEmpty(),
                    onClick = {
                        val activeCatalog = catalog
                        val screenOffAtStart = screenOffSignal()
                        val visibleEntryIds = visibleEntries.map { it.entryId }.toSet()
                        val targets = activeCatalog?.snapshot?.entries.orEmpty().filter {
                            it.entryId in selectedEntryIds && it.entryId in visibleEntryIds
                        }
                        if (activeCatalog == null || targets.isEmpty()) {
                            batchDeleteError = "No selected Cloud files remain. Refresh the gallery."
                        } else {
                            batchDeleteBusy = true
                            batchDeleteCancelSignal.set(false)
                            val secret = TelegramCloudGallerySessionHolder.passwordCopy(selectedAccountId, screenOffAtStart) ?: batchDeletePassword.toCharArray()
                            val batchDeleteSessionEpoch = TelegramCloudGallerySessionHolder.captureSessionEpoch(context)
                            batchDeletePassword = ""
                            scope.launch {
                                try {
                                    val result = withTimeout(180_000L) {
                                        accessService.deleteAccountFiles(
                                            activeCatalog,
                                            targets,
                                            secret,
                                            shouldContinue = { !batchDeleteCancelSignal.get() }
                                        )
                                    }
                                    if (screenOffSignal() != screenOffAtStart) {
                                        clearGallerySessionForScreenOff(screenOffAtStart)
                                        return@launch
                                    }
                                    result.deletedEntryIds.forEach { entryId ->
                                        TelegramCloudGallerySessionHolder.invalidateEntry(selectedAccountId, entryId)
                                    }
                                    val sessionEstablished = TelegramCloudGallerySessionHolder.establish(
                                        result.catalog, screenOffSignal(), batchDeleteSessionEpoch
                                    )
                                    if (sessionEstablished) catalog = result.catalog
                                    selectedEntryIds = selectedEntryIds - result.deletedEntryIds
                                    if (result.failures.isNotEmpty()) {
                                        TelegramCloudGallerySessionHolder.invalidateAuthenticatedSession(selectedAccountId)
                                    }
                                    if (!sessionEstablished) {
                                        batchDeleteError = telegramCloudEpochMismatchRetryMessage("Batch delete") +
                                            " ${result.deletedEntryIds.size} of ${targets.size} deletion(s) may already have completed; refresh before retrying."
                                    } else if (result.wasCancelled) {
                                        batchDeleteError = "Delete cancelled after the current file finished. Deleted ${result.deletedEntryIds.size} of ${targets.size}; remaining files were not started."
                                    } else if (result.failures.isEmpty()) {
                                        batchDeleteDialog = false
                                        batchDeleteError = null
                                        selectionMode = false
                                        selectedEntryIds = emptySet()
                                    } else {
                                        batchDeleteError = "Deleted ${result.deletedEntryIds.size} of ${targets.size}. Remaining items were not confirmed deleted. Retry after checking the connection. " + result.failures.joinToString("; ")
                                    }
                                } catch (timeout: TimeoutCancellationException) {
                                    batchDeleteError = "Batch delete timed out after 180 seconds. The current file may already have been deleted; refresh the gallery before retrying."
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (failure: Exception) {
                                    TelegramCloudGallerySessionHolder.invalidateAuthenticatedSession(selectedAccountId)
                                    batchDeleteError = failure.message ?: "Could not delete the selected Cloud files."
                                } finally {
                                    if (screenOffSignal() != screenOffAtStart) clearGallerySessionForScreenOff(screenOffAtStart)
                                    secret.fill('\u0000')
                                    batchDeleteBusy = false
                                    batchDeleteCancelSignal.set(false)
                                }
                            }
                        }
                    }
                ) {
                    if (batchDeleteBusy) CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                    else Text("Delete selected")
                }
            },
            dismissButton = {
                if (batchDeleteBusy) {
                    TextButton(onClick = {
                        batchDeleteCancelSignal.set(true)
                        batchDeleteError = "Cancellation requested. The current file will finish safely; remaining files will not start."
                    }) { Text("Stop after current file") }
                } else {
                    TextButton(onClick = {
                        batchDeleteDialog = false
                        batchDeletePassword = ""
                        batchDeleteError = null
                    }) { Text("Cancel") }
                }
            }
        )
    }

    if (showRefreshPassword) {
        AlertDialog(
            onDismissRequest = { if (!isRefreshing) { showRefreshPassword = false; refreshPassword = "" } },
            title = { Text("Refresh Cloud Gallery") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(if (sessionPasswordAvailable) "Refresh the encrypted catalogue using the authenticated session password." else "Refresh verifies your Telegram Cloud password and reloads the encrypted catalogue.")
                    if (!sessionPasswordAvailable) OutlinedTextField(
                        value = refreshPassword,
                        onValueChange = { refreshPassword = it; error = null },
                        label = { Text("Telegram Cloud password") },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        enabled = !isRefreshing
                    )
                    if (isRefreshing) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                            Text(unlockProgress ?: "Refreshing catalogue…")
                            TextButton(onClick = { refreshCancelRequested = true; refreshJob?.cancel() }) { Text("Cancel") }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = !isRefreshing && (sessionPasswordAvailable || refreshPassword.isNotBlank()),
                    onClick = {
                        val secret = TelegramCloudGallerySessionHolder.passwordCopy(selectedAccountId, currentScreenOffGeneration) ?: refreshPassword.toCharArray()
                        val retainedPassword = secret.copyOf()
                        refreshPassword = ""
                        val refreshAccountId = selectedAccountId
                        val screenOffAtStart = screenOffSignal()
                        val refreshSessionEpoch = TelegramCloudGallerySessionHolder.captureSessionEpoch(context)
                        busy = true
                        isRefreshing = true
                        refreshCancelRequested = false
                        unlockProgress = "Refreshing Telegram Cloud catalogue…"
                        refreshJob = scope.launch {
                            try {
                                val refreshed = withTimeout(90_000L) {
                                    accessService.loadAccountSnapshot(
                                        refreshAccountId, secret,
                                        onProgress = { stage -> unlockProgress = stage }
                                    )
                                }
                                if (screenOffSignal() != screenOffAtStart) {
                                    clearGallerySessionForScreenOff(screenOffAtStart)
                                    return@launch
                                }
                                if (selectedAccountId == refreshAccountId) {
                                    if (TelegramCloudGallerySessionHolder.captureSessionEpoch(context) != refreshSessionEpoch) {
                                        error = telegramCloudEpochMismatchRetryMessage("Cloud Gallery refresh")
                                    } else if (refreshed.snapshot == null) {
                                        TelegramCloudGallerySessionHolder.invalidateAuthenticatedSession(refreshAccountId)
                                        catalog = refreshed
                                        error = refreshed.warning
                                            ?: "The Cloud catalogue could not be verified. Your files were not changed."
                                        showRefreshPassword = false
                                    } else if (TelegramCloudGallerySessionHolder.establish(refreshed, screenOffAtStart, refreshSessionEpoch)) {
                                        catalog = refreshed
                                        TelegramCloudGallerySessionHolder.rememberPassword(refreshAccountId, screenOffAtStart, retainedPassword, verificationSucceeded = true)
                                        selectedEntryIds = emptySet()
                                        showRefreshPassword = false
                                    } else {
                                        error = telegramCloudEpochMismatchRetryMessage("Cloud Gallery refresh")
                                    }
                                }
                            } catch (timeout: TimeoutCancellationException) {
                                error = "Cloud Gallery refresh timed out. The previous catalogue remains available."
                            } catch (cancelled: CancellationException) {
                                if (!refreshCancelRequested) throw cancelled
                                error = "Cloud Gallery refresh was cancelled. The previous catalogue remains available."
                            } catch (failure: OutOfMemoryError) {
                                CloudGalleryCrashLog.record(context, "Cloud Gallery refresh ran out of memory", failure)
                                error = "Cloud Gallery ran out of available memory while refreshing. Close other apps and try again. Diagnostic log saved inside Habib Storage."
                            } catch (failure: Exception) {
                                TelegramCloudGallerySessionHolder.invalidateAuthenticatedSession(refreshAccountId)
                                error = failure.message ?: "Could not refresh this Telegram Cloud catalogue."
                            } finally {
                                if (screenOffSignal() != screenOffAtStart) clearGallerySessionForScreenOff(screenOffAtStart)
                                secret.fill('\u0000')
                                retainedPassword.fill(Char.MIN_VALUE)
                                busy = false
                                isRefreshing = false
                                refreshJob = null
                                refreshCancelRequested = false
                                unlockProgress = null
                            }
                        }
                    }
                ) { Text("Refresh") }
            },
            dismissButton = {
                TextButton(enabled = !isRefreshing, onClick = { showRefreshPassword = false; refreshPassword = "" }) { Text("Cancel") }
            }
        )
    }

    previewEntry?.let { selected ->
        val sessionAuthenticated = previewService.hasCachedPreview(selectedAccountId, selected, currentScreenOffGeneration)
        AlertDialog(
            onDismissRequest = { dismissPreviewDialog() },
            title = { Text("Preview Cloud file") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(selected.displayName, maxLines = 3, overflow = TextOverflow.Ellipsis)
                    if (!sessionAuthenticated && !sessionPasswordAvailable) {
                        Text("Enter your Telegram Cloud password to securely download and decrypt this file for preview. The plaintext copy stays in the app-private Gallery session cache and is cleared when you leave the Gallery or the app locks.", fontSize = 12.sp)
                        OutlinedTextField(
                            value = previewPassword,
                            onValueChange = { previewPassword = it; previewError = null },
                            label = { Text("Telegram Cloud password") },
                            singleLine = true,
                            visualTransformation = PasswordVisualTransformation(),
                            enabled = !previewBusy
                        )
                    } else {
                        Text(if (sessionAuthenticated) "This file is already decrypted in the current authenticated Gallery session." else "Your Cloud password is available for this authenticated session. The new file will download and decrypt without another password prompt.", fontSize = 12.sp)
                    }
                    if (previewBusy) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                            Column(Modifier.weight(1f)) {
                                Text(
                                    previewDownloadPercent?.let { "$previewOperationLabel: $it%" } ?: "Preparing secure download…",
                                    fontSize = 12.sp,
                                    color = CloudGalleryMuted
                                )
                                if (previewTotalBytes > 0L) {
                                    Text(
                                        "${formatCloudBytes(previewDownloadedBytes)} / ${formatCloudBytes(previewTotalBytes)} transferred",
                                        fontSize = 11.sp,
                                        color = CloudGalleryMuted
                                    )
                                }
                                Text(
                                    "Original file: ${formatCloudBytes(selected.originalSizeBytes)}",
                                    fontSize = 11.sp,
                                    color = CloudGalleryMuted
                                )
                            }
                            TextButton(
                                enabled = !vaultImportHandedOff,
                                onClick = { cancelPreviewOperation() }
                            ) { Text(if (vaultImportHandedOff) "Working…" else "Cancel") }
                        }
                    }
                    telegramCloudPreviewUnsupportedReason(selected.displayName, selected.mimeType)?.let {
                        Text(it, color = MaterialTheme.colorScheme.error, fontSize = 12.sp)
                    }
                    previewSuccess?.let { Text(it, color = Color(0xFF16834A), fontSize = 12.sp) }
                    previewError?.let { Text(it, color = MaterialTheme.colorScheme.error, fontSize = 12.sp) }
                }
            },
            confirmButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                    TextButton(
                        enabled = !previewBusy && (sessionAuthenticated || sessionPasswordAvailable || previewPassword.isNotBlank()),
                        onClick = {
                            if (sessionAuthenticated) {
                                startPreview(selected, charArrayOf())
                            } else {
                                val secret = previewPassword.toCharArray()
                                previewPassword = ""
                                startPreview(selected, secret)
                            }
                        }
                    ) {
                        if (previewBusy && previewOperationLabel == "Downloading for preview") CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                        else Text(telegramCloudGalleryPreviewActionLabel(previewError != null))
                    }
                    TextButton(
                        enabled = !previewBusy && (sessionAuthenticated || sessionPasswordAvailable || previewPassword.isNotBlank()),
                        onClick = {
                            val secret = previewPassword.toCharArray()
                            previewPassword = ""
                            startSaveToPhone(selected, secret)
                        }
                    ) {
                        if (previewBusy && previewOperationLabel == "Saving to phone") CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                        else Text("Save to Phone")
                    }
                    TextButton(
                        enabled = !previewBusy && (sessionAuthenticated || sessionPasswordAvailable || previewPassword.isNotBlank()),
                        onClick = {
                            val secret = TelegramCloudGallerySessionHolder.passwordCopy(selectedAccountId, currentScreenOffGeneration)
                                ?: previewPassword.toCharArray()
                            previewPassword = ""
                            startSaveToVault(selected, secret)
                        }
                    ) {
                        if (previewBusy && previewOperationLabel.contains("Vault", ignoreCase = true)) CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                        else Text("Save to Vault")
                    }
                }
            },
            dismissButton = {
                TextButton(enabled = !previewBusy, onClick = { dismissPreviewDialog() }) { Text("Close") }
            }
        )
    }

    renameEntry?.let { selected ->
        AlertDialog(
            onDismissRequest = {
                renameCancelRequested = true
                renameJob?.cancel()
                renameEntry = null
                renameName = ""
                renamePassword = ""
                renameError = null
            },
            title = { Text("Rename Cloud file") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Only the encrypted catalogue display name will change. The Telegram file and its encrypted contents remain untouched.", fontSize = 12.sp)
                    OutlinedTextField(
                        value = renameName,
                        onValueChange = { renameName = it; renameError = null },
                        label = { Text("New file name") },
                        singleLine = true,
                        enabled = !renameBusy
                    )
                        if (!sessionPasswordAvailable) OutlinedTextField(
                            value = renamePassword,
                            onValueChange = { renamePassword = it; renameError = null },
                            label = { Text("Telegram Cloud password") },
                            singleLine = true,
                            visualTransformation = PasswordVisualTransformation(),
                            enabled = !renameBusy
                        )
                    renameError?.let { Text(it, color = MaterialTheme.colorScheme.error, fontSize = 12.sp) }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = !renameBusy && renameName.isNotBlank() && (sessionPasswordAvailable || renamePassword.isNotBlank()),
                    onClick = {
                        renameBusy = true
                        val screenOffAtStart = screenOffSignal()
                        val secret = TelegramCloudGallerySessionHolder.passwordCopy(selectedAccountId, screenOffAtStart) ?: renamePassword.toCharArray()
                        val renameSessionEpoch = TelegramCloudGallerySessionHolder.captureSessionEpoch(context)
                        renamePassword = ""
                        renameCancelRequested = false
                        renameJob = scope.launch {
                            try {
                                val result = withTimeout(90_000L) {
                                    accessService.renameAccountFile(
                                        accountId = selectedAccountId,
                                        expectedEntry = selected,
                                        newDisplayName = renameName,
                                        password = secret
                                    )
                                }
                                if (screenOffSignal() != screenOffAtStart) {
                                    clearGallerySessionForScreenOff(screenOffAtStart)
                                    return@launch
                                }
                                TelegramCloudGallerySessionHolder.invalidateEntry(selectedAccountId, selected.entryId)
                                if (TelegramCloudGallerySessionHolder.establish(result, screenOffSignal(), renameSessionEpoch)) {
                                    catalog = result
                                    renameEntry = null
                                    renameName = ""
                                    renameError = null
                                } else {
                                    renameError = telegramCloudEpochMismatchRetryMessage("Rename")
                                }
                            } catch (timeout: TimeoutCancellationException) {
                                renameError = "Rename timed out after 90 seconds. No success was confirmed; refresh before retrying."
                            } catch (cancelled: CancellationException) {
                                if (!renameCancelRequested) throw cancelled
                                renameError = "Rename cancelled. Refresh Cloud Gallery before retrying to confirm the current name."
                            } catch (failure: Exception) {
                                TelegramCloudGallerySessionHolder.invalidateAuthenticatedSession(selectedAccountId)
                                renameError = failure.message ?: "Could not rename this Telegram Cloud file."
                            } finally {
                                if (screenOffSignal() != screenOffAtStart) clearGallerySessionForScreenOff(screenOffAtStart)
                                secret.fill('\u0000')
                                renameBusy = false
                                renameJob = null
                                renameCancelRequested = false
                            }
                        }
                    }
                ) {
                    if (renameBusy) CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                    else Text("Save name")
                }
            },
            dismissButton = {
                TextButton(onClick = {
                    if (renameBusy) {
                        renameCancelRequested = true
                        renameJob?.cancel()
                    } else {
                        renameEntry = null
                        renameName = ""
                        renamePassword = ""
                        renameError = null
                    }
                }) { Text("Cancel") }
            }
        )
    }

    deleteEntry?.let { selected ->
        AlertDialog(
            onDismissRequest = {
                if (!deleteBusy) {
                    deleteEntry = null
                    deletePassword = ""
                    deleteError = null
                }
            },
            title = { Text("Delete Telegram Cloud file?") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("This permanently deletes the selected encrypted file message from this Telegram account and removes its catalogue entry. Copies in other Telegram accounts are not affected.", fontSize = 12.sp)
                    Text(selected.displayName, fontWeight = FontWeight.SemiBold, maxLines = 3, overflow = TextOverflow.Ellipsis)
                    if (!sessionPasswordAvailable) OutlinedTextField(
                            value = deletePassword,
                            onValueChange = { deletePassword = it; deleteError = null },
                            label = { Text("Telegram Cloud password") },
                            singleLine = true,
                            visualTransformation = PasswordVisualTransformation(),
                            enabled = !deleteBusy
                        )
                    deleteError?.let { Text(it, color = MaterialTheme.colorScheme.error, fontSize = 12.sp) }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = !deleteBusy && (sessionPasswordAvailable || deletePassword.isNotBlank()),
                    onClick = {
                        deleteBusy = true
                        val screenOffAtStart = screenOffSignal()
                        val secret = TelegramCloudGallerySessionHolder.passwordCopy(selectedAccountId, screenOffAtStart) ?: deletePassword.toCharArray()
                        val deleteSessionEpoch = TelegramCloudGallerySessionHolder.captureSessionEpoch(context)
                        deletePassword = ""
                        deleteCancelRequested = false
                        deleteJob = scope.launch {
                            try {
                                val deletedCatalog = withTimeout(120_000L) {
                                    accessService.deleteAccountFile(
                                        accountId = selectedAccountId,
                                        expectedEntry = selected,
                                        password = secret
                                    )
                                }
                                if (screenOffSignal() != screenOffAtStart) {
                                    clearGallerySessionForScreenOff(screenOffAtStart)
                                    return@launch
                                }
                                TelegramCloudGallerySessionHolder.invalidateEntry(selectedAccountId, selected.entryId)
                                if (TelegramCloudGallerySessionHolder.establish(deletedCatalog, screenOffSignal(), deleteSessionEpoch)) {
                                    catalog = deletedCatalog
                                    deleteEntry = null
                                    deleteError = null
                                } else {
                                    deleteError = telegramCloudEpochMismatchRetryMessage("Delete")
                                }
                            } catch (timeout: TimeoutCancellationException) {
                                deleteError = "Cloud file deletion timed out after 120 seconds. Telegram may already have processed the delete; refresh the gallery before retrying."
                            } catch (cancelled: CancellationException) {
                                if (deleteCancelRequested) {
                                    deleteError = "Delete was cancelled while waiting for Telegram. The remote result may be uncertain; refresh the gallery before retrying."
                                } else throw cancelled
                            } catch (failure: Exception) {
                                TelegramCloudGallerySessionHolder.invalidateAuthenticatedSession(selectedAccountId)
                                deleteError = failure.message ?: "Could not delete this Telegram Cloud file."
                            } finally {
                                if (screenOffSignal() != screenOffAtStart) clearGallerySessionForScreenOff(screenOffAtStart)
                                secret.fill('\u0000')
                                deleteBusy = false
                                deleteJob = null
                                deleteCancelRequested = false
                            }
                        }
                    }
                ) {
                    if (deleteBusy) CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                    else Text("Delete permanently")
                }
            },
            dismissButton = {
                if (deleteBusy) {
                    TextButton(onClick = {
                        deleteCancelRequested = true
                        deleteJob?.cancel()
                    }) { Text("Cancel operation") }
                } else {
                    TextButton(onClick = {
                        deleteEntry = null
                        deletePassword = ""
                        deleteError = null
                    }) { Text("Cancel") }
                }
            }
        )
    }

    previewFile?.let { file ->
        SharedMediaPreviewDialog(
            source = PreviewMediaSource.FileSource(file),
            displayName = previewDisplayName,
            imageCacheKey = previewCacheEntryId?.let { "cloud-gallery:${selectedAccountId}:$it" },
            sourceMimeType = previewDisplayMimeType,
            cachedImageBitmap = previewCacheEntryId?.let { TelegramCloudGallerySessionHolder.imageBitmap(selectedAccountId, it) },
            cachedImageBitmapIsThumbnail = true,
            cachedVideoPoster = previewCacheEntryId?.let { TelegramCloudGallerySessionHolder.videoPoster(selectedAccountId, it) },
            cachedVideoPosterIsThumbnail = true,
            onSaveToPhone = {
                catalog?.snapshot?.entries?.firstOrNull { it.entryId == previewCacheEntryId }?.let { entry ->
                    telegramCloudGalleryRequestSaveToPhone(entry, startSaveToPhone)
                }
            },
            saveInProgress = previewBusy && previewOperationLabel == "Saving to phone",
            saveStatusText = when {
                previewBusy && previewOperationLabel == "Saving to phone" ->
                    previewDownloadPercent?.let { "Saving to Phone: $it%" } ?: "Saving to Phone…"
                previewSuccess != null -> previewSuccess
                previewError != null -> previewError
                else -> null
            },
            onSaveToVault = {
                catalog?.snapshot?.entries?.firstOrNull { it.entryId == previewCacheEntryId }?.let { entry ->
                    telegramCloudGalleryRequestSaveToVault(entry, startSaveToVault)
                }
            },
            saveToVaultInProgress = previewBusy && previewOperationLabel.contains("Vault", ignoreCase = true),
            saveToVaultStatusText = when {
                previewBusy && previewOperationLabel.contains("Vault", ignoreCase = true) ->
                    previewDownloadPercent?.let { "${previewOperationLabel}: $it%" } ?: "${previewOperationLabel}…"
                previewSuccess != null -> previewSuccess
                previewError != null -> previewError
                else -> null
            },
            onDismiss = {
                previewFile?.let(previewService::releasePreviewFile)
                previewFile = null
                previewCacheEntryId = null
                previewEntry = null
            }
        )
    }
}

@Composable
private fun CloudGalleryCategoryCard(
    title: String,
    count: Int,
    isVideo: Boolean,
    modifier: Modifier = Modifier,
    isOther: Boolean = false,
    onClick: () -> Unit
) {
    Card(
        modifier = modifier.clickable(onClick = onClick),
        colors = CardDefaults.cardColors(containerColor = Color.White),
        shape = RoundedCornerShape(14.dp)
    ) {
        Column(
            Modifier.fillMaxWidth().padding(vertical = 10.dp, horizontal = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(3.dp)
        ) {
            Icon(
                when { isOther -> Icons.Default.InsertDriveFile; isVideo -> Icons.Default.VideoLibrary; else -> Icons.Default.Image },
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(24.dp)
            )
            Text(title, color = CloudGalleryInk, fontWeight = FontWeight.SemiBold)
            Text("$count items", color = CloudGalleryMuted, fontSize = 11.sp)
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun CloudGalleryGridCell(
    entry: TelegramCloudCatalogEntry, thumbnail: Bitmap?, videoDuration: String?,
    isPreviewBusy: Boolean = false,
    actionsEnabled: Boolean = true,
    selectionMode: Boolean, selected: Boolean, onClick: () -> Unit, onLongPress: () -> Unit,
    onToggleSelection: (Boolean) -> Unit, onRename: () -> Unit, onDelete: () -> Unit,
    onSaveToPhone: () -> Unit,
    onSaveToVault: () -> Unit
) {
    var menuExpanded by remember(entry.entryId) { mutableStateOf(false) }
    Card(modifier = Modifier.fillMaxWidth().combinedClickable(onClick = onClick, onLongClick = onLongPress),
        colors = CardDefaults.cardColors(containerColor = Color.White), shape = RoundedCornerShape(12.dp)) {
        Box(Modifier.fillMaxWidth().aspectRatio(1f).clip(RoundedCornerShape(10.dp)).background(Color(0xFFE8EEF7))) {
            if (thumbnail != null) {
                androidx.compose.foundation.Image(bitmap = thumbnail.asImageBitmap(), contentDescription = entry.displayName,
                    modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            } else {
                Icon(when { isCloudPhotoEntry(entry) -> Icons.Default.Image; isCloudVideoEntry(entry) -> Icons.Default.VideoLibrary
                    else -> Icons.Default.InsertDriveFile }, contentDescription = null, tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.align(Alignment.Center).size(34.dp))
            }
            if (isCloudVideoEntry(entry)) {
                Icon(Icons.Default.PlayArrow, contentDescription = "Video", tint = Color.White,
                    modifier = Modifier.align(Alignment.Center).size(32.dp).background(Color(0x77000000), RoundedCornerShape(50)).padding(5.dp))
                videoDuration?.let { duration ->
                    Text(duration, color = Color.White, fontSize = 10.sp,
                        modifier = Modifier.align(Alignment.BottomEnd).padding(4.dp).background(Color(0x99000000), RoundedCornerShape(4.dp)).padding(horizontal = 4.dp, vertical = 2.dp))
                }
            }
            if (isPreviewBusy) {
                CircularProgressIndicator(
                    Modifier.align(Alignment.Center).size(30.dp),
                    strokeWidth = 3.dp,
                    color = MaterialTheme.colorScheme.primary
                )
            }
            if (selectionMode) {
                Checkbox(checked = selected, onCheckedChange = onToggleSelection,
                    modifier = Modifier.align(Alignment.TopStart).background(Color(0xAAFFFFFF), RoundedCornerShape(50)))
            } else {
                Box(Modifier.align(Alignment.TopEnd)) {
                    IconButton(onClick = { menuExpanded = true }, modifier = Modifier.size(34.dp)) {
                        Icon(Icons.Default.MoreVert, contentDescription = "File actions", tint = Color.White,
                            modifier = Modifier.background(Color(0x88000000), RoundedCornerShape(50)).padding(4.dp))
                    }
                    DropdownMenu(expanded = menuExpanded, onDismissRequest = { menuExpanded = false }) {
                        DropdownMenuItem(enabled = actionsEnabled, text = { Text("Rename") }, onClick = { menuExpanded = false; onRename() },
                            leadingIcon = { Icon(Icons.Default.Edit, contentDescription = null) })
                        DropdownMenuItem(enabled = actionsEnabled, text = { Text("Delete") }, onClick = { menuExpanded = false; onDelete() },
                            leadingIcon = { Icon(Icons.Default.Delete, contentDescription = null) })
                        DropdownMenuItem(enabled = actionsEnabled, text = { Text("Save to Phone") }, onClick = { menuExpanded = false; onSaveToPhone() },
                            leadingIcon = { Icon(Icons.Default.CloudDownload, contentDescription = null) })
                        DropdownMenuItem(enabled = actionsEnabled, text = { Text("Save to Vault") }, onClick = { menuExpanded = false; onSaveToVault() },
                            leadingIcon = { Icon(Icons.Default.Lock, contentDescription = null) })
                    }
                }
            }
            Text(entry.displayName, color = Color.White, fontSize = 10.sp, maxLines = 2, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.align(Alignment.BottomStart).fillMaxWidth().background(Color(0xAA17243A)).padding(horizontal = 5.dp, vertical = 4.dp))
        }
    }
}
internal fun telegramCloudOtherCategoryVisible(otherFileCount: Int): Boolean = otherFileCount > 0
internal fun <T> telegramCloudRootVisibleEntries(isRoot: Boolean, entries: List<T>): List<T> = if (isRoot) emptyList() else entries
internal fun telegramCloudThumbnailShouldGenerate(hasSessionPassword: Boolean): Boolean = hasSessionPassword
internal fun telegramCloudThumbnailNeedsDownload(hasCachedPreviewFile: Boolean): Boolean = !hasCachedPreviewFile

private fun createCloudGalleryThumbnail(file: File, video: Boolean): Pair<Bitmap, String?>? {
    if (!file.isFile || file.length() <= 0L) return null
    if (video) {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(file.absolutePath)
            val frame = if (Build.VERSION.SDK_INT >= 27) retriever.getScaledFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 256, 256)
                else retriever.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC) ?: return null
            if (frame == null) return null
            val durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
            val duration = durationMs?.takeIf { it > 0L }?.let { val seconds = it / 1000L; "%d:%02d".format(java.util.Locale.US, seconds / 60L, seconds % 60L) }
            val scaled = Bitmap.createScaledBitmap(frame, 256, (frame.height * (256f / frame.width)).toInt().coerceAtLeast(1), true)
            if (scaled !== frame) frame.recycle()
            scaled to duration
        } finally { retriever.release() }
    }
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(file.absolutePath, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
    var sample = 1
    while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= 256) sample *= 2
    val bitmap = BitmapFactory.decodeFile(file.absolutePath, BitmapFactory.Options().apply { inSampleSize = sample; inPreferredConfig = Bitmap.Config.ARGB_8888 }) ?: return null
    val scale = minOf(256f / bitmap.width, 256f / bitmap.height, 1f)
    val scaled = if (scale < 1f) Bitmap.createScaledBitmap(bitmap, (bitmap.width * scale).toInt().coerceAtLeast(1),
        (bitmap.height * scale).toInt().coerceAtLeast(1), true).also { bitmap.recycle() } else bitmap
    return scaled to null
}

private fun isCloudPhotoEntry(entry: TelegramCloudCatalogEntry): Boolean {
    val mimeType = entry.mimeType.substringBefore(";").trim()
    if (mimeType.startsWith("image/", ignoreCase = true)) return true
    val extension = entry.displayName.substringAfterLast('.', "").lowercase(java.util.Locale.ROOT)
    return extension in setOf("jpg", "jpeg", "png", "gif", "webp", "bmp", "heic", "heif", "tif", "tiff", "avif", "raw", "dng")
}

private fun isCloudVideoEntry(entry: TelegramCloudCatalogEntry): Boolean {
    val mimeType = entry.mimeType.substringBefore(";").trim()
    if (mimeType.startsWith("video/", ignoreCase = true)) return true
    val extension = entry.displayName.substringAfterLast('.', "").lowercase(java.util.Locale.ROOT)
    return extension in setOf("mp4", "m4v", "mov", "mkv", "webm", "avi", "wmv", "flv", "3gp", "mpeg", "mpg", "mts", "m2ts")
}

private fun formatCloudBytes(bytes: Long): String {
    if (bytes < 1024L) return "$bytes B"
    val units = listOf("KB", "MB", "GB", "TB")
    var value = bytes.toDouble()
    var unit = "B"
    for (candidate in units) {
        value /= 1024.0
        unit = candidate
        if (value < 1024.0 || candidate == units.last()) break
    }
    return String.format(java.util.Locale.US, "%.1f %s", value, unit)
}
