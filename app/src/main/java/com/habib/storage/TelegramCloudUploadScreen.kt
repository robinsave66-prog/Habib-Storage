package com.habib.storage

import android.content.Context
import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import java.io.File
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.InsertDriveFile
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.foundation.text.selection.SelectionContainer
import com.habib.storage.cloud.TelegramCloudPasswordManager
import com.habib.storage.cloud.PreparedTelegramCloudPassword
import com.habib.storage.cloud.CloudAccount
import com.habib.storage.cloud.CloudConnectionState
import com.habib.storage.cloud.CloudProvider
import com.habib.storage.cloud.SharedPreferencesCloudAccountRepository
import com.habib.storage.cloud.TelegramCloudFileUploadService
import com.habib.storage.cloud.TelegramCloudUploadNotifications
import com.habib.storage.cloud.TelegramCloudUploadQueueStore
import com.habib.storage.cloud.TelegramCloudUploadJob
import com.habib.storage.cloud.TelegramCloudUploadJobState
import com.habib.storage.cloud.TelegramCloudUploadScheduler
import com.habib.storage.cloud.TelegramCloudUploadResult
import com.habib.storage.cloud.TelegramCloudUploadResultStage
import com.habib.storage.cloud.catalogPendingFallbackError
import com.habib.storage.cloud.hasLiveLease
import com.habib.storage.cloud.uploadLeaseBlockedReason
import com.habib.storage.cloud.TelegramCloudChannelCache
import com.habib.storage.TelegramFileLimitPolicy
import kotlinx.coroutines.delay
import com.habib.storage.telegram.TelegramApiCredentials
import com.habib.storage.telegram.TelegramCloudPasswordVerifierCandidate
import com.habib.storage.telegram.TelegramSessionLocation
import com.habib.storage.telegram.TelegramTdLibSessionRegistry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private data class TelegramCloudVerifierCandidateSelection(
    val accountId: String,
    val accountName: String,
    val candidate: TelegramCloudPasswordVerifierCandidate
)

private data class TelegramUploadSelection(
    val uri: Uri,
    val name: String,
    val sizeBytes: Long?
)

internal fun isRecoverableUploadQueueState(state: TelegramCloudUploadJobState): Boolean =
    state in setOf(
        TelegramCloudUploadJobState.FAILED,
        TelegramCloudUploadJobState.CANCELLED,
        TelegramCloudUploadJobState.PAUSED,
        TelegramCloudUploadJobState.QUEUED,
        TelegramCloudUploadJobState.UPLOADING,
        TelegramCloudUploadJobState.CATALOG_PENDING
    )

/** Runs the same guarded deletion sequence used by the Upload screen. */
internal suspend fun deleteTelegramCloudUploadJob(
    jobId: String,
    loadJob: suspend (String) -> TelegramCloudUploadJob?,
    cancelAndAwait: suspend (String) -> Unit,
    releaseCatalogPendingLease: suspend (String) -> Boolean,
    removeAndDelete: suspend (String) -> Boolean
) {
    val latest = loadJob(jobId)
        ?: error("This saved upload task is no longer available. Refresh the upload list.")
    check(!latest.hasLiveLease()) {
        uploadLeaseBlockedReason(latest)
            ?: "An upload worker is still running for this item. Delete is blocked until it stops or its lease expires."
    }

    cancelAndAwait(jobId)

    // Cancellation can change the queue state. Only CATALOG_PENDING owns the
    // catalogue-publisher lease-release protocol; other states are guarded by
    // removeAndDelete itself.
    val stopped = loadJob(jobId)
        ?: error("This saved upload task is no longer available. Refresh the upload list.")
    if (stopped.state == TelegramCloudUploadJobState.CATALOG_PENDING) {
        check(releaseCatalogPendingLease(jobId)) {
            uploadLeaseBlockedReason(stopped)
                ?: "The catalogue publisher lease is still active. Delete was stopped; wait until the lease expires."
        }
    }
    check(removeAndDelete(jobId)) {
        "The saved upload task could not be deleted. Refresh the upload list and try again."
    }
}

@Composable
internal fun TelegramCloudUploadScreen(
    initialFileUris: List<Uri> = emptyList(),
    lockedAccountId: String? = null,
    initialPickerTab: String = "Photos",
    openPickerOnStart: Boolean = false,
    onInitialFilesConsumed: () -> Unit = {},
    onPendingFilesChanged: (List<Uri>) -> Unit = {},
    onUploadStateChanged: (Boolean) -> Unit = {},
    onBack: () -> Unit = {}
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val accountRepository = remember(context) { SharedPreferencesCloudAccountRepository(context) }
    val uploadService = remember(context) { TelegramCloudFileUploadService(context) }
    val uploadQueue = remember(context) { TelegramCloudUploadQueueStore(context) }
    val passwordManager = remember(context) {
        TelegramCloudPasswordManager(File(context.noBackupFilesDir, "telegram_cloud_password"))
    }
    val clipboard = LocalClipboardManager.current
    var passwordConfigured by remember { mutableStateOf(passwordManager.isConfigured()) }
    var pendingPasswordSetup by remember { mutableStateOf<PreparedTelegramCloudPassword?>(null) }
    var recoveryPackageSaved by remember { mutableStateOf(false) }
    var recoveryCodeConfirmed by remember { mutableStateOf(false) }
    var recoveryCodeInput by remember { mutableStateOf("") }
    var accounts by remember { mutableStateOf(accountRepository.getAccounts()) }
    var selectedAccountIds by remember(lockedAccountId) { mutableStateOf(lockedAccountId?.let { setOf(it) } ?: emptySet()) }
    var selectedFiles by remember { mutableStateOf(emptyList<TelegramUploadSelection>()) }
    var showGalleryPicker by remember { mutableStateOf(openPickerOnStart) }
    var folderPath by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var passwordConfirmation by remember { mutableStateOf("") }
    var showPassword by remember { mutableStateOf(false) }
    var uploading by remember { mutableStateOf(false) }
    var showLeaveUploadConfirmation by remember { mutableStateOf(false) }
    var exitAfterUpload by remember { mutableStateOf(false) }
    var uploadPaused by remember { mutableStateOf(false) }
    var cancelAfterCurrentFile by remember { mutableStateOf(false) }
    val userPreferences = remember(context) { AppUserPreferences(context) }
    var premiumAccountIds by remember(context) {
        mutableStateOf(accounts.filter { userPreferences.isTelegramPremiumDeclared(it.id) }.map { it.id }.toSet())
    }
    var notificationPermissionStatus by remember { mutableStateOf<String?>(null) }
    var externalPickerScreenOffAtStart by remember {
        mutableStateOf((context as? MainActivity)?.vaultScreenOffSignal ?: 0)
    }
    var notificationPermissionStartedAt by remember { mutableStateOf(0L) }
    var notificationPermissionPickerToken by rememberSaveable { mutableStateOf<String?>(null) }
    var uploadFilesPickerToken by rememberSaveable { mutableStateOf<String?>(null) }
    var recoveryExportPickerToken by rememberSaveable { mutableStateOf<String?>(null) }
    var recoveryImportPickerToken by rememberSaveable { mutableStateOf<String?>(null) }
    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { _ ->
        val activity = context as? MainActivity
        val callbackToken = notificationPermissionPickerToken
            ?: activity?.currentExternalPickerToken("telegram-notification-permission")
        if (activity == null ||
            !activity.isExternalPickerTokenCurrent(
                "telegram-notification-permission", callbackToken
            )
        ) {
            // No matching launch: generic expired notice, never silent.
            val generic = "An expired notification-permission result was discarded because it no longer matched the current request. No files were changed."
            val already = PendingExpiredNoticeStore(context).hasReportedToken(
                PendingExpiredNoticeStore.KEY_TELEGRAM_UPLOAD, callbackToken
            )
            val saved = PendingExpiredNoticeStore(context).appendNoticeOnce(
                PendingExpiredNoticeStore.KEY_TELEGRAM_UPLOAD, callbackToken, generic
            )
            if ((context as? MainActivity)?.isAppUnlockedLive == true || !saved) {
                notificationPermissionStatus = joinGalleryMessages(
                    notificationPermissionStatus, if (already) null else generic,
                    if (!saved) "This outcome could not be saved to show again later." else null
                )
                if (saved && !already) {
                    PendingExpiredNoticeStore(context).removeNoticeForDisplay(
                        PendingExpiredNoticeStore.KEY_TELEGRAM_UPLOAD, generic
                    )
                }
            }
            return@rememberLauncherForActivityResult
        }
        val processDeath = activity.externalPickerRestoredAfterProcessDeath(
            "telegram-notification-permission", callbackToken
        )
        val evidenceStartedAt = PendingPickerLaunchEvidenceStore(context)
            .startedAtElapsedRealtime(
                "telegram-notification-permission", callbackToken
            )
        val timedOut = VaultSessionSecurityPolicy.hasPickerTimedOut(
            evidenceStartedAt.takeIf { it > 0L } ?: notificationPermissionStartedAt,
            android.os.SystemClock.elapsedRealtime()
        ) && evidenceStartedAt > 0L
        val expired = activity.peekExternalPickerExpiry(
            "telegram-notification-permission", callbackToken
        ).expired || timedOut
        val screenOffAtStart = PendingPickerLaunchEvidenceStore(context)
            .screenOffGeneration("telegram-notification-permission", callbackToken)
            ?: externalPickerScreenOffAtStart
        val screenOff = activity.vaultScreenOffSignal != screenOffAtStart
        val permissionGranted = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        val permissionReport = TelegramCloudUploadNotifications.permissionResultMessage(
            actualStatus = TelegramCloudUploadNotifications.permissionStatus(context),
            permissionGranted = permissionGranted,
            expired = expired,
            screenOff = screenOff,
            processDeath = processDeath,
            timedOut = timedOut
        )
        val noticeSaved = if (expired) {
            // Persist first; show+remove only while live-unlocked, so
            // completion during App Lock keeps the notice for entry.
            val already = PendingExpiredNoticeStore(context).hasReportedToken(
                PendingExpiredNoticeStore.KEY_TELEGRAM_UPLOAD, callbackToken
            )
            val saved = PendingExpiredNoticeStore(context).appendNoticeOnce(
                PendingExpiredNoticeStore.KEY_TELEGRAM_UPLOAD,
                callbackToken, permissionReport
            )
            if ((context as? MainActivity)?.isAppUnlockedLive == true || !saved) {
                notificationPermissionStatus = joinGalleryMessages(
                    if (already) null else permissionReport,
                    if (!saved) "This outcome could not be saved to show again later." else null
                )
                if (saved && !already) {
                    PendingExpiredNoticeStore(context).removeNoticeForDisplay(
                        PendingExpiredNoticeStore.KEY_TELEGRAM_UPLOAD, permissionReport
                    )
                }
            }
            saved
        } else {
            notificationPermissionStatus = permissionReport
            true
        }
        // Session/evidence/token clear only when the notice persisted.
        if (noticeSaved) {
            notificationPermissionStartedAt = 0L
            activity.commitFinishExternalPicker(
                "telegram-notification-permission", callbackToken
            )
            PendingPickerLaunchEvidenceStore(context)
                .clearIfToken("telegram-notification-permission", callbackToken)
            notificationPermissionPickerToken = null
        }
    }
    LaunchedEffect(Unit) {
        notificationPermissionStatus = TelegramCloudUploadNotifications.permissionStatus(context)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            val activity = context as? MainActivity
            var launchedToken: String? = null
            val failure = if (activity != null) {
                activity.launchExternalPickerSafelyWithToken("telegram-notification-permission") { token ->
                    launchedToken = token
                    notificationPermissionStartedAt = android.os.SystemClock.elapsedRealtime()
                    externalPickerScreenOffAtStart = activity.vaultScreenOffSignal
                    PendingPickerLaunchEvidenceStore(context).save(
                        "telegram-notification-permission",
                        activity.vaultScreenOffSignal,
                        notificationPermissionStartedAt,
                        token = token
                    )
                    notificationPermissionPickerToken = token
                    notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                }
            } else {
                IllegalStateException("The notification permission request needs the main app screen. Nothing was opened.")
            }
            if (failure != null) {
                val report =
                    "Could not request notification permission: ${failure.message ?: "Unknown error"}"
                val saved = PendingExpiredNoticeStore(context).appendNoticeOnce(
                    PendingExpiredNoticeStore.KEY_TELEGRAM_UPLOAD,
                    launchedToken, report
                )
                if (launchedToken != null && saved) {
                    notificationPermissionStartedAt = 0L
                    activity?.commitFinishExternalPicker(
                        "telegram-notification-permission", launchedToken
                    )
                    PendingPickerLaunchEvidenceStore(context).clearIfToken(
                        "telegram-notification-permission", launchedToken
                    )
                    if (notificationPermissionPickerToken == launchedToken) {
                        notificationPermissionPickerToken = null
                    }
                }
                notificationPermissionStatus = joinGalleryMessages(
                    report,
                    if (!saved) "This outcome could not be saved to show again later." else null
                )
                if (saved) {
                    PendingExpiredNoticeStore(context).removeNoticeForDisplay(
                        PendingExpiredNoticeStore.KEY_TELEGRAM_UPLOAD, report
                    )
                }
            }
        }
    }
    var progress by remember { mutableStateOf<String?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    fun reportTelegramExpiredNotice(report: String, token: String? = null): Boolean {
        val store = PendingExpiredNoticeStore(context)
        val already = store.hasReportedToken(
            PendingExpiredNoticeStore.KEY_TELEGRAM_UPLOAD, token
        )
        val saved = store.appendNoticeOnce(
            PendingExpiredNoticeStore.KEY_TELEGRAM_UPLOAD, token, report
        )
        if ((context as? MainActivity)?.isAppUnlockedLive != true && saved) {
            return saved
        }
        message = joinGalleryMessages(
            message, if (already) null else report,
            if (!saved) "This outcome could not be saved to show again later." else null
        )
        if (saved && !already) {
            store.removeNoticeForDisplay(
                PendingExpiredNoticeStore.KEY_TELEGRAM_UPLOAD, report
            )
        }
        return saved
    }
    DisposableEffect(Unit) {
        onDispose {
            val store = PendingExpiredNoticeStore(context)
            val activity = context as? MainActivity
            when {
                activity?.isChangingConfigurations == true -> Unit
                activity?.isAppUnlockedLive != true -> store.reappendShownOrWarn(
                    PendingExpiredNoticeStore.KEY_TELEGRAM_UPLOAD
                )
                else -> store.acknowledgeShownOrWarn(
                    PendingExpiredNoticeStore.KEY_TELEGRAM_UPLOAD
                )
            }
        }
    }
    LaunchedEffect(Unit) {
        val noticeStore = PendingExpiredNoticeStore(context)
        noticeStore.consumeNoticeForDisplay(PendingExpiredNoticeStore.KEY_TELEGRAM_UPLOAD)
            ?.let {
                message = joinGalleryMessages(
                    message, it,
                    if (noticeStore.read(
                            PendingExpiredNoticeStore.KEY_TELEGRAM_UPLOAD
                        ) != null
                    ) {
                        "This outcome could not be removed from the saved notices and may be shown again."
                    } else null
                )
            }
    }
    fun launchUploadExternalPicker(
        failureLabel: String,
        pickerKind: String = "telegram-upload-files",
        launch: () -> Unit
    ) {
        val activity = context as? MainActivity
        var launchedToken: String? = null
        val failure = if (activity != null) {
            activity.launchExternalPickerSafelyWithToken(pickerKind) { token ->
                launchedToken = token
                externalPickerScreenOffAtStart = activity.vaultScreenOffSignal
                PendingPickerLaunchEvidenceStore(context).save(
                    pickerKind,
                    activity.vaultScreenOffSignal,
                    android.os.SystemClock.elapsedRealtime(),
                    token = token
                )
                when (pickerKind) {
                    "telegram-upload-files" -> uploadFilesPickerToken = token
                    "telegram-recovery-export" -> recoveryExportPickerToken = token
                    "telegram-recovery-import" -> recoveryImportPickerToken = token
                }
                launch()
            }
        } else {
            IllegalStateException("The picker needs the main app screen. Nothing was opened.")
        }
        if (failure != null) {
            val noticeSaved = reportTelegramExpiredNotice(
                "$failureLabel: ${failure.message ?: "Unknown error"}",
                launchedToken
            )
            if (launchedToken != null && noticeSaved) {
                activity?.commitFinishExternalPicker(pickerKind, launchedToken)
                PendingPickerLaunchEvidenceStore(context)
                    .clearIfToken(pickerKind, launchedToken)
                when (pickerKind) {
                    "telegram-upload-files" ->
                        if (uploadFilesPickerToken == launchedToken) {
                            uploadFilesPickerToken = null
                        }
                    "telegram-recovery-export" ->
                        if (recoveryExportPickerToken == launchedToken) {
                            recoveryExportPickerToken = null
                        }
                    "telegram-recovery-import" ->
                        if (recoveryImportPickerToken == launchedToken) {
                            recoveryImportPickerToken = null
                        }
                }
            }
        }
    }
    var results by remember { mutableStateOf(emptyList<TelegramCloudUploadResult>()) }
    var uploadJobs by remember { mutableStateOf(emptyList<TelegramCloudUploadJob>()) }
    var retryingUploadIds by remember { mutableStateOf(emptySet<String>()) }
    var jobPendingDelete by remember { mutableStateOf<TelegramCloudUploadJob?>(null) }
    var jobPendingCatalogRetry by remember { mutableStateOf<TelegramCloudUploadJob?>(null) }
    var catalogRetryPassword by remember { mutableStateOf("") }
    var catalogRetryBusy by remember { mutableStateOf(false) }
    var verifierCandidates by remember { mutableStateOf(emptyList<TelegramCloudVerifierCandidateSelection>()) }
    var verifierBusy by remember { mutableStateOf(false) }
    var verifierStatus by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(selectedFiles) {
        onPendingFilesChanged(selectedFiles.map { it.uri })
    }
    LaunchedEffect(uploading) {
        onUploadStateChanged(uploading)
    }
    LaunchedEffect(Unit) {
        while (true) {
            val recovered = withContext(Dispatchers.IO) {
                uploadQueue.failVerifiedJobsMissingCatalogMetadata()
                uploadQueue.getAll()
                    .filter { it.state == TelegramCloudUploadJobState.CATALOG_PENDING }
                    .forEach { uploadQueue.verifyPendingCatalogMetadata(it.jobId) }
                uploadQueue.recoverExpiredLeases()
            }
            recovered.filter {
                it.state == TelegramCloudUploadJobState.QUEUED
            }.forEach { job ->
                // Enqueue failure: stay QUEUED with the reason in
                // lastError; the next poll retries the enqueue.
                try {
                    TelegramCloudUploadScheduler.enqueue(context, job.jobId, replaceExisting = true)
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    withContext(Dispatchers.IO) {
                        uploadQueue.recordEnqueueFailure(
                            job.jobId,
                            failure.message ?: "WorkManager enqueue failed."
                        )
                    }
                }
            }
            // Retry enqueue for QUEUED jobs with no live lease (covers
            // a previous enqueue failure); unique-work KEEP prevents
            // duplicate workers.
            val queuedJobs = withContext(Dispatchers.IO) { uploadQueue.getAll() }
            queuedJobs.filter {
                it.state == TelegramCloudUploadJobState.QUEUED && !it.hasLiveLease()
            }.forEach { job ->
                try {
                    TelegramCloudUploadScheduler.enqueue(context, job.jobId)
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    withContext(Dispatchers.IO) {
                        uploadQueue.recordEnqueueFailure(
                            job.jobId,
                            failure.message ?: "WorkManager enqueue failed."
                        )
                    }
                }
            }
            uploadJobs = withContext(Dispatchers.IO) { uploadQueue.getAll() }
            delay(1500)
        }
    }

    BackHandler(enabled = UploadNavigationPolicy.shouldShowLeaveConfirmation(uploading)) { showLeaveUploadConfirmation = true }
    if (showLeaveUploadConfirmation) {
        AlertDialog(
            onDismissRequest = { showLeaveUploadConfirmation = false },
            title = { Text("Upload is in progress") },
            text = { Text("Leave this screen? The current file will finish safely, then the remaining files will stop uploading. If you stay, the upload will continue.") },
            confirmButton = { TextButton(onClick = {
                showLeaveUploadConfirmation = false
                exitAfterUpload = true
                cancelAfterCurrentFile = true
                uploadPaused = false
            }) { Text("Stop after current file & leave") } },
            dismissButton = { TextButton(onClick = { showLeaveUploadConfirmation = false }) { Text("Stay") } }
        )
    }

    jobPendingCatalogRetry?.let { job ->
        AlertDialog(
            onDismissRequest = {
                if (!catalogRetryBusy) {
                    jobPendingCatalogRetry = null
                    catalogRetryPassword = ""
                }
            },
            title = { Text("Retry Cloud catalogue sync?") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        catalogPendingFallbackError(job),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        fontSize = 12.sp
                    )
                    OutlinedTextField(
                        value = catalogRetryPassword,
                        onValueChange = { catalogRetryPassword = it },
                        label = { Text("Telegram Cloud password") },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        enabled = !catalogRetryBusy
                    )
                    if (catalogRetryBusy) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                            Text("Checking metadata and retrying catalogue sync…", fontSize = 11.sp)
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = !catalogRetryBusy && catalogRetryPassword.isNotBlank(),
                    onClick = {
                        val selectedJob = jobPendingCatalogRetry ?: return@TextButton
                        val enteredPassword = catalogRetryPassword.toCharArray()
                        catalogRetryPassword = ""
                        catalogRetryBusy = true
                        scope.launch {
                            try {
                                val latest = withContext(Dispatchers.IO) { uploadQueue.get(selectedJob.jobId) }
                                    ?: error("This pending catalogue item is no longer available. Refresh the upload list before retrying.")
                                check(latest.state == TelegramCloudUploadJobState.CATALOG_PENDING) {
                                    "This pending catalogue item is no longer in the catalogue-sync state. Refresh the upload list before retrying."
                                }
                                check(!latest.hasLiveLease()) {
                                    "A catalogue publisher still owns this item. Retry Sync is blocked until its lease expires; the active publisher has not been interrupted."
                                }
                                TelegramCloudUploadScheduler.cancelAndAwait(context, selectedJob.jobId)
                                val leaseReleased = withContext(Dispatchers.IO) {
                                    uploadQueue.releaseCatalogPendingLeaseAfterWorkerStopped(selectedJob.jobId)
                                }
                                if (!leaseReleased) {
                                    // Truth from the re-read job, never a
                                    // guessed "lease still active".
                                    val reread = withContext(Dispatchers.IO) {
                                        uploadQueue.get(selectedJob.jobId)
                                    }
                                    error(
                                        when {
                                            reread == null ->
                                                "This pending catalogue item is no longer available. Refresh the upload list before retrying."
                                            reread.state != TelegramCloudUploadJobState.CATALOG_PENDING ->
                                                "This item changed to ${reread.state.name} while Retry Sync was preparing, so catalogue sync was not started. Refresh the upload list."
                                            reread.hasLiveLease() ->
                                                "A catalogue publisher claimed this item again and is still running. Retry Sync was stopped; wait until it stops or its lease expires."
                                            else ->
                                                "The catalogue lease could not be released because the saved record changed. Refresh the upload list and try Retry Sync again."
                                        }
                                    )
                                }
                                uploadService.resumePendingUploads(selectedJob.accountId, enteredPassword)
                                val current = withContext(Dispatchers.IO) { uploadQueue.get(selectedJob.jobId) }
                                uploadJobs = withContext(Dispatchers.IO) { uploadQueue.getAll() }
                                message = when {
                                    current == null -> "The pending Cloud catalogue entry was synchronized successfully."
                                    current.state == TelegramCloudUploadJobState.FAILED ->
                                        current.lastError ?: "Catalogue sync stopped because its encrypted metadata could not be verified."
                                    current.hasLiveLease() ->
                                        "A catalogue publisher is still running for this item. Wait for it to finish; Retry Sync and Delete stay disabled until its lease expires."
                                    current.state == TelegramCloudUploadJobState.CATALOG_PENDING ->
                                        catalogPendingFallbackError(current)
                                    else -> current.lastError
                                        ?: "Catalogue sync is still pending. Check the saved reason and retry when ready."
                                }
                            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                                throw cancelled
                            } catch (failure: Exception) {
                                message = failure.message ?: "Could not retry the pending Cloud catalogue sync."
                            } finally {
                                enteredPassword.fill('\u0000')
                                catalogRetryBusy = false
                                jobPendingCatalogRetry = null
                                catalogRetryPassword = ""
                            }
                        }
                    }
                ) { Text("Retry Sync") }
            },
            dismissButton = {
                TextButton(
                    enabled = !catalogRetryBusy,
                    onClick = {
                        jobPendingCatalogRetry = null
                        catalogRetryPassword = ""
                    }
                ) { Text("Cancel") }
            }
        )
    }

    jobPendingDelete?.let { job ->
        AlertDialog(
            onDismissRequest = { jobPendingDelete = null },
            title = { Text("Delete saved upload?") },
            text = { Text("This removes the saved upload task and its encrypted temporary copy from this phone. It does not delete the original phone file or anything already stored in Telegram.") },
            confirmButton = {
                TextButton(
                    enabled = job.jobId !in retryingUploadIds,
                    onClick = {
                    if (job.jobId in retryingUploadIds) return@TextButton
                    jobPendingDelete = null
                    scope.launch {
                        try {
                            deleteTelegramCloudUploadJob(
                                jobId = job.jobId,
                                loadJob = { id -> withContext(Dispatchers.IO) { uploadQueue.get(id) } },
                                cancelAndAwait = { id -> TelegramCloudUploadScheduler.cancelAndAwait(context, id) },
                                releaseCatalogPendingLease = { id ->
                                    withContext(Dispatchers.IO) {
                                        uploadQueue.releaseCatalogPendingLeaseAfterWorkerStopped(id)
                                    }
                                },
                                removeAndDelete = { id ->
                                    withContext(Dispatchers.IO) { uploadQueue.removeAndDelete(id) }
                                }
                            )
                            uploadJobs = withContext(Dispatchers.IO) { uploadQueue.getAll() }
                            message = "Saved upload task deleted. The original phone file was not changed."
                        } catch (cancelled: kotlinx.coroutines.CancellationException) {
                            throw cancelled
                        } catch (error: Exception) {
                            message = error.message ?: "Could not delete the saved upload task."
                        }
                    }
                    }
                ) { Text("Delete") }
            },
            dismissButton = {
                TextButton(onClick = { jobPendingDelete = null }) { Text("Cancel") }
            }
        )
    }

    val availableAccounts = accounts.filter {
        it.provider == CloudProvider.TELEGRAM &&
            it.enabled &&
            it.connectionState == CloudConnectionState.CONNECTED &&
            (lockedAccountId == null || it.id == lockedAccountId)
    }
    val effectiveSelectedAccountIds = resolveTelegramUploadAccountSelection(
        lockedAccountId = lockedAccountId,
        selectedAccountIds = selectedAccountIds,
        availableAccountIds = availableAccounts.map { it.id }.toSet()
    )
    val filePicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        val activity = context as? MainActivity
        val callbackToken = uploadFilesPickerToken
            ?: activity?.currentExternalPickerToken(TELEGRAM_UPLOAD_EXTERNAL_PICKER_KIND)
        if (activity == null ||
            !activity.isExternalPickerTokenCurrent(TELEGRAM_UPLOAD_EXTERNAL_PICKER_KIND, callbackToken)
        ) {
            reportTelegramExpiredNotice(
                "An expired picker result was discarded because it no longer matched the current request. Nothing was changed; choose again.",
                callbackToken
            )
            return@rememberLauncherForActivityResult
        }
        val processDeath = activity.externalPickerRestoredAfterProcessDeath(
            TELEGRAM_UPLOAD_EXTERNAL_PICKER_KIND, callbackToken
        )
        val evidenceStartedAt = PendingPickerLaunchEvidenceStore(context)
            .startedAtElapsedRealtime(TELEGRAM_UPLOAD_EXTERNAL_PICKER_KIND, callbackToken)
        val timedOut = evidenceStartedAt > 0L &&
            VaultSessionSecurityPolicy.hasPickerTimedOut(
                evidenceStartedAt, android.os.SystemClock.elapsedRealtime()
            )
        val pickerExpired = activity.peekExternalPickerExpiry(
            TELEGRAM_UPLOAD_EXTERNAL_PICKER_KIND, callbackToken
        ).expired || timedOut
        val screenOffAtStart = PendingPickerLaunchEvidenceStore(context)
            .screenOffGeneration(TELEGRAM_UPLOAD_EXTERNAL_PICKER_KIND, callbackToken) ?: externalPickerScreenOffAtStart
        val screenOff = activity.vaultScreenOffSignal != screenOffAtStart
        if (pickerExpired) {
            val noticeSaved = reportTelegramExpiredNotice(when {
                processDeath ->
                    "The app was restarted while the file picker was open. The late selection was discarded; no files were selected."
                uris.isEmpty() && screenOff ->
                    "The phone screen was turned off after file selection was cancelled. No files were selected."
                uris.isEmpty() ->
                    "The file picker expired after it was cancelled. No files were selected."
                screenOff ->
                    "The phone screen was turned off while the file picker was open. The late selection was discarded."
                else ->
                    "The file picker expired or was interrupted before its result could be accepted. The late selection was discarded."
            }, callbackToken)
            if (noticeSaved) {
                activity.commitFinishExternalPicker(
                    "telegram-upload-files", callbackToken
                )
                PendingPickerLaunchEvidenceStore(context)
                    .clearIfToken(TELEGRAM_UPLOAD_EXTERNAL_PICKER_KIND, callbackToken)
                uploadFilesPickerToken = null
            }
        } else if (uris.isEmpty()) {
            activity.commitFinishExternalPicker(
                TELEGRAM_UPLOAD_EXTERNAL_PICKER_KIND, callbackToken
            )
            PendingPickerLaunchEvidenceStore(context)
                .clearIfToken("telegram-upload-files", callbackToken)
            uploadFilesPickerToken = null
            message = "File selection was cancelled. No files were added."
        } else {
            activity.commitFinishExternalPicker(
                "telegram-upload-files", callbackToken
            )
            PendingPickerLaunchEvidenceStore(context)
                .clearIfToken("telegram-upload-files", callbackToken)
            uploadFilesPickerToken = null
        val newlySelected = newTelegramUploadUris(selectedFiles.map { it.uri }, uris).map { uri ->
            try {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            } catch (_: Exception) {
                // A provider may grant only a temporary read permission.
            }
            val (name, size) = queryUploadFileMetadata(context, uri)
            TelegramUploadSelection(uri, name, size)
        }
        selectedFiles = (selectedFiles + newlySelected).distinctBy { it.uri }
        message = null
        results = emptyList()
        }
    }

    LaunchedEffect(initialFileUris) {
        if (initialFileUris.isNotEmpty()) {
            val importedFiles = initialFileUris.distinct().map { uri ->
                val (name, size) = queryUploadFileMetadata(context, uri)
                TelegramUploadSelection(uri, name, size)
            }
            selectedFiles = (selectedFiles + importedFiles).distinctBy { it.uri }
            message = null
            results = emptyList()
            onInitialFilesConsumed()
        }
    }

    val recoveryPackageExporter = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { uri ->
        val activity = context as? MainActivity
        val callbackToken = recoveryExportPickerToken
            ?: activity?.currentExternalPickerToken("telegram-recovery-export")
        if (activity == null ||
            !activity.isExternalPickerTokenCurrent("telegram-recovery-export", callbackToken)
        ) {
            reportTelegramExpiredNotice(
                "An expired picker result was discarded because it no longer matched the current request. Nothing was changed; choose again.",
                callbackToken
            )
            return@rememberLauncherForActivityResult
        }
        val processDeath = activity.externalPickerRestoredAfterProcessDeath(
            "telegram-recovery-export", callbackToken
        )
        val evidenceStartedAt = PendingPickerLaunchEvidenceStore(context)
            .startedAtElapsedRealtime("telegram-recovery-export", callbackToken)
        val timedOut = evidenceStartedAt > 0L &&
            VaultSessionSecurityPolicy.hasPickerTimedOut(
                evidenceStartedAt, android.os.SystemClock.elapsedRealtime()
            )
        val pickerExpired = activity.peekExternalPickerExpiry(
            "telegram-recovery-export", callbackToken
        ).expired || timedOut
        val screenOffAtStart = PendingPickerLaunchEvidenceStore(context)
            .screenOffGeneration("telegram-recovery-export", callbackToken) ?: externalPickerScreenOffAtStart
        val screenOff = activity.vaultScreenOffSignal != screenOffAtStart
        if (pickerExpired) {
            val noticeSaved = reportTelegramExpiredNotice(if (processDeath) {
                "The app was restarted while choosing the recovery export location. The late selection was rejected; no package was saved."
            } else if (uri == null) {
                "The recovery export picker expired after cancellation. No package was saved."
            } else if (screenOff) {
                "The phone screen was turned off while choosing the recovery export location. The late selection was rejected."
            } else if (timedOut) {
                "The recovery export picker exceeded ten minutes. The late selection was rejected."
            } else {
                "The recovery export picker expired or was interrupted. The late selection was rejected."
            }, callbackToken)
            if (noticeSaved) {
                activity.commitFinishExternalPicker(
                    "telegram-recovery-export", callbackToken
                )
                PendingPickerLaunchEvidenceStore(context)
                    .clearIfToken("telegram-recovery-export", callbackToken)
                recoveryExportPickerToken = null
            }
        } else if (uri == null) {
            activity.commitFinishExternalPicker(
                "telegram-recovery-export", callbackToken
            )
            PendingPickerLaunchEvidenceStore(context)
                .clearIfToken("telegram-recovery-export", callbackToken)
            recoveryExportPickerToken = null
            message = "Recovery package was not saved."
        } else {
            activity.commitFinishExternalPicker(
                "telegram-recovery-export", callbackToken
            )
            PendingPickerLaunchEvidenceStore(context)
                .clearIfToken("telegram-recovery-export", callbackToken)
            recoveryExportPickerToken = null
            try {
                val payload = pendingPasswordSetup?.portablePackage
                    ?: passwordManager.exportRecoveryPackage()
                context.contentResolver.openOutputStream(uri)?.use { it.write(payload) }
                    ?: error("Could not open the selected recovery backup location.")
                if (pendingPasswordSetup != null) {
                    recoveryPackageSaved = true
                    message = "Recovery package saved. Save the recovery code separately before activation."
                } else {
                    message = "Encrypted Cloud recovery package exported."
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                message = error.message ?: "Could not save the recovery package."
            }
        }
    }
    val recoveryPackageImporter = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        val activity = context as? MainActivity
        val callbackToken = recoveryImportPickerToken
            ?: activity?.currentExternalPickerToken("telegram-recovery-import")
        if (activity == null ||
            !activity.isExternalPickerTokenCurrent("telegram-recovery-import", callbackToken)
        ) {
            reportTelegramExpiredNotice(
                "An expired picker result was discarded because it no longer matched the current request. Nothing was changed; choose again.",
                callbackToken
            )
            return@rememberLauncherForActivityResult
        }
        val processDeath = activity.externalPickerRestoredAfterProcessDeath(
            "telegram-recovery-import", callbackToken
        )
        val evidenceStartedAt = PendingPickerLaunchEvidenceStore(context)
            .startedAtElapsedRealtime("telegram-recovery-import", callbackToken)
        val timedOut = evidenceStartedAt > 0L &&
            VaultSessionSecurityPolicy.hasPickerTimedOut(
                evidenceStartedAt, android.os.SystemClock.elapsedRealtime()
            )
        val pickerExpired = activity.peekExternalPickerExpiry(
            "telegram-recovery-import", callbackToken
        ).expired || timedOut
        val screenOffAtStart = PendingPickerLaunchEvidenceStore(context)
            .screenOffGeneration("telegram-recovery-import", callbackToken) ?: externalPickerScreenOffAtStart
        val screenOff = activity.vaultScreenOffSignal != screenOffAtStart
        if (pickerExpired) {
            val noticeSaved = reportTelegramExpiredNotice(if (processDeath) {
                "The app was restarted while choosing the recovery package. The late selection was rejected; no package was selected."
            } else if (uri == null) {
                "The recovery import picker expired after cancellation. No package was selected."
            } else if (screenOff) {
                "The phone screen was turned off while choosing the recovery package. The late selection was rejected."
            } else if (timedOut) {
                "The recovery import picker exceeded ten minutes. The late selection was rejected."
            } else {
                "The recovery import picker expired or was interrupted. The late selection was rejected."
            }, callbackToken)
            if (noticeSaved) {
                activity.commitFinishExternalPicker(
                    "telegram-recovery-import", callbackToken
                )
                PendingPickerLaunchEvidenceStore(context)
                    .clearIfToken("telegram-recovery-import", callbackToken)
                recoveryImportPickerToken = null
            }
        } else if (uri != null) {
            activity.commitFinishExternalPicker(
                "telegram-recovery-import", callbackToken
            )
            PendingPickerLaunchEvidenceStore(context)
                .clearIfToken("telegram-recovery-import", callbackToken)
            recoveryImportPickerToken = null
            try {
                val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                    ?: error("Could not read the selected recovery package.")
                val restored = passwordManager.restore(bytes, recoveryCodeInput.toCharArray())
                try {
                    password = String(restored)
                    passwordConfigured = true
                    recoveryCodeInput = ""
                    message = "Cloud password restored. Verify it before uploading files."
                } finally {
                    restored.fill('\u0000')
                    bytes.fill(0)
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                message = error.message ?: "Cloud password recovery failed."
            }
        } else {
            activity.commitFinishExternalPicker(
                "telegram-recovery-import", callbackToken
            )
            PendingPickerLaunchEvidenceStore(context)
                .clearIfToken("telegram-recovery-import", callbackToken)
            recoveryImportPickerToken = null
            message = "Recovery package selection was cancelled."
        }
    }

    Box(Modifier.fillMaxSize()) {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        UploadPageHeader("Upload Manager", "Encrypt and upload copies to your Telegram accounts")
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer),
                shape = RoundedCornerShape(16.dp)
            ) {
                Column(Modifier.fillMaxWidth().padding(14.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.CloudUpload, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                        Spacer(Modifier.size(8.dp))
                        Text("Encrypted Cloud Upload", color = MaterialTheme.colorScheme.onSurface, fontWeight = FontWeight.Bold)
                    }
                    Spacer(Modifier.size(6.dp))
                    Text(
                        "The selected source files are read-only. Habib Storage encrypts temporary copies with your separate Cloud Storage password before sending them. Your original files are never moved or deleted.",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        fontSize = 12.sp
                    )
                }
            }

            Spacer(Modifier.size(16.dp))
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Telegram Destinations", color = MaterialTheme.colorScheme.onSurface, fontWeight = FontWeight.Bold)
                TextButton(
                    onClick = {
                        val refreshedAccounts = accountRepository.getAccounts()
                        accounts = refreshedAccounts
                        val connectedIds = refreshedAccounts.filter {
                            it.provider == CloudProvider.TELEGRAM && it.enabled &&
                                it.connectionState == CloudConnectionState.CONNECTED
                        }.map { it.id }.toSet()
                        selectedAccountIds = if (lockedAccountId != null) {
                            setOf(lockedAccountId)
                        } else {
                            selectedAccountIds.intersect(connectedIds)
                        }
                    },
                    enabled = !uploading
                ) {
                    Icon(Icons.Default.Refresh, null, modifier = Modifier.size(16.dp))
                    Text("Refresh")
                }
            }
            if (availableAccounts.isEmpty()) {
                Text(
                    "No enabled, connected Telegram accounts. Connect an account in Cloud Accounts first.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontSize = 12.sp
                )
            } else {
                availableAccounts.forEach { account ->
                    Row(
                        Modifier.fillMaxWidth().clickable(enabled = !uploading && lockedAccountId == null) {
                            selectedAccountIds = if (account.id in selectedAccountIds) {
                                selectedAccountIds - account.id
                            } else {
                                selectedAccountIds + account.id
                            }
                        }.padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Checkbox(
                            checked = account.id in selectedAccountIds,
                            onCheckedChange = { checked ->
                                selectedAccountIds = if (checked) selectedAccountIds + account.id
                                else selectedAccountIds - account.id
                            },
                            enabled = !uploading && lockedAccountId == null
                        )
                        Column(Modifier.weight(1f)) {
                            Text(account.displayName, color = MaterialTheme.colorScheme.onSurface, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(
                                if (lockedAccountId != null) "Fixed destination from Cloud Gallery"
                                else "Connected Telegram account",
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                fontSize = 10.sp
                            )
                        }
                        TextButton(
                            onClick = {
                                val premium = account.id !in premiumAccountIds
                                userPreferences.setTelegramPremiumDeclared(account.id, premium)
                                premiumAccountIds = if (premium) premiumAccountIds + account.id else premiumAccountIds - account.id
                            },
                            enabled = !uploading
                        ) {
                            Text(if (account.id in premiumAccountIds) "Premium plan" else "Standard plan", fontSize = 10.sp)
                        }
                    }
                }
                Text(
                    "Plan selection is user-declared and cannot currently be verified from Telegram. The 2 GB standard / 4 GB Premium per-file limit is checked before any selected destination receives the file.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontSize = 10.sp
                )
            }

            val recoverableJobs = uploadJobs.filter { isRecoverableUploadQueueState(it.state) }
                .sortedByDescending { it.updatedAtEpochMillis }
            if (recoverableJobs.isNotEmpty()) {
                HorizontalDivider(Modifier.padding(vertical = 12.dp))
                Text("Failed, Paused, Queued & Stalled Uploads", color = MaterialTheme.colorScheme.onSurface, fontWeight = FontWeight.Bold)
                Text(
                    "Queued = waiting for Telegram transfer. Cloud catalogue sync pending = Telegram received and verified the encrypted file, but it is not yet published in Cloud Gallery.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontSize = 11.sp
                )
                recoverableJobs.forEach { job ->
                    val accountName = accounts.firstOrNull { it.id == job.accountId }?.displayName
                        ?: "Telegram account"
                    Card(
                        Modifier.fillMaxWidth().padding(top = 7.dp),
                        colors = CardDefaults.cardColors(
                            containerColor = androidx.compose.material3.MaterialTheme.colorScheme.surface
                        ),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Column(Modifier.fillMaxWidth().padding(10.dp)) {
                            Text(
                                "Encrypted upload • ${job.opaqueFileName.take(12)}",
                                color = MaterialTheme.colorScheme.onSurface,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(accountName, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 10.sp)
                            Text(
                                when (job.state) {
                                    TelegramCloudUploadJobState.FAILED -> "Failed after ${job.retryCount} attempts"
                                    TelegramCloudUploadJobState.CANCELLED -> "Stopped"
                                    TelegramCloudUploadJobState.PAUSED -> "Paused"
                                    TelegramCloudUploadJobState.QUEUED -> "Queued"
                                    TelegramCloudUploadJobState.UPLOADING ->
                                        if (!job.hasLiveLease()) "Interrupted — recovering" else "Uploading — worker still active"
                                    TelegramCloudUploadJobState.CATALOG_PENDING -> "Cloud catalogue sync pending"
                                    else -> job.state.name
                                },
                                color = if (job.state == TelegramCloudUploadJobState.FAILED)
                                    androidx.compose.material3.MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                            // CATALOG_PENDING always shows a reason, even
                            // when lastError is empty.
                            val rowError = if (job.state ==
                                TelegramCloudUploadJobState.CATALOG_PENDING
                            ) {
                                catalogPendingFallbackError(job)
                            } else {
                                job.lastError?.takeIf { it.isNotBlank() }
                            }
                            rowError?.let {
                                Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 11.sp)
                            }
                            // Disabled-button reason in EVERY state:
                            // live lease = publisher/worker running,
                            // expired lease = recovering.
                            uploadLeaseBlockedReason(job)?.let { reason ->
                                Text(
                                    reason,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    fontSize = 10.sp
                                )
                            }
                            if (uploading || job.jobId in retryingUploadIds) {
                                Text(
                                    if (job.jobId in retryingUploadIds) {
                                        "Retry cleanup is running for this item; Retry and Delete stay disabled until it finishes."
                                    } else {
                                        "Another upload is running; Retry and Delete stay disabled until it finishes."
                                    },
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    fontSize = 10.sp
                                )
                            }
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                OutlinedButton(
                                    onClick = {
                                        if (job.state == TelegramCloudUploadJobState.CATALOG_PENDING) {
                                            jobPendingCatalogRetry = job
                                            catalogRetryPassword = ""
                                        } else if (job.jobId !in retryingUploadIds) {
                                            retryingUploadIds = retryingUploadIds + job.jobId
                                            scope.launch {
                                                try {
                                                // Stop any queued/paused worker and wait for its lease to be released
                                                // before removing the old Telegram message or changing queue identity.
                                                TelegramCloudUploadScheduler.cancelAndAwait(context, job.jobId)
                                                val current = withContext(Dispatchers.IO) { uploadQueue.get(job.jobId) }
                                                    ?: error("This upload is no longer available to retry.")
                                                check(!current.hasLiveLease()) {
                                                    "The previous upload worker is still running. Wait for it to stop or its lease to expire, then retry again."
                                                }
                                                val account = withContext(Dispatchers.IO) {
                                                    accountRepository.getAccounts().firstOrNull { it.id == current.accountId }
                                                } ?: error("The selected Telegram account is unavailable.")
                                                check(account.provider == CloudProvider.TELEGRAM && account.enabled &&
                                                    account.connectionState == CloudConnectionState.CONNECTED) {
                                                    "Reconnect the selected Telegram account before retrying."
                                                }
                                                check(withContext(Dispatchers.IO) {
                                                    uploadQueue.verifyStagingAndMetadataForManualRetry(current.jobId)
                                                }) {
                                                    "The encrypted retry data could not be verified. Telegram channel files were left untouched."
                                                }
                                                val client = TelegramTdLibSessionRegistry.getOrCreate(context, account.id)
                                                client.start(
                                                    TelegramApiCredentials.fromBuildConfig(),
                                                    TelegramSessionLocation.forAccount(account.id)
                                                )
                                                client.awaitReady()
                                                client.deletePendingEncryptedUpload(
                                                    channelId = current.channelId,
                                                    messageId = current.messageId,
                                                    expectedOpaqueFileName = current.opaqueFileName,
                                                    expectedEncryptedSizeBytes = current.expectedSizeBytes,
                                                    expectedRemoteFileId = current.remoteFileId
                                                )
                                                val retried = withContext(Dispatchers.IO) {
                                                    uploadQueue.retry(current.jobId)
                                                }
                                                check(retried != null) { "This upload is no longer available to retry." }
                                                TelegramCloudUploadScheduler.enqueue(context, current.jobId, replaceExisting = true)
                                                uploadJobs = withContext(Dispatchers.IO) { uploadQueue.getAll() }
                                                message = "Old Telegram upload removed and a fresh encrypted filename queued for retry."
                                                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                                                    throw cancelled
                                                } catch (error: Exception) {
                                                    message = error.message ?: "Could not safely re-key and retry this upload."
                                                } finally {
                                                    retryingUploadIds = retryingUploadIds - job.jobId
                                                }
                                            }
                                        }
                                    },
                                    enabled = !uploading && job.jobId !in retryingUploadIds && !job.hasLiveLease(),
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Icon(Icons.Default.Refresh, null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.size(5.dp))
                                    Text(
                                        when {
                                            job.jobId in retryingUploadIds -> "Cleaning…"
                                            job.state == TelegramCloudUploadJobState.CATALOG_PENDING -> "Retry Sync"
                                            else -> "Re-key & Retry"
                                        }
                                    )
                                }
                                OutlinedButton(
                                    onClick = { jobPendingDelete = job },
                                    enabled = !uploading &&
                                        job.jobId !in retryingUploadIds &&
                                        !job.hasLiveLease(),
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Icon(Icons.Default.DeleteOutline, null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.size(5.dp))
                                    Text("Delete")
                                }
                            }
                        }
                    }
                }
            }

            HorizontalDivider(Modifier.padding(vertical = 12.dp))
            Text("Files", color = MaterialTheme.colorScheme.onSurface, fontWeight = FontWeight.Bold)
            Button(
                onClick = { showGalleryPicker = true },
                enabled = !uploading,
                modifier = Modifier.fillMaxWidth()
            ) {
                Icon(Icons.Default.Add, null)
                Spacer(Modifier.size(8.dp))
                Text(if (selectedFiles.isEmpty()) "Choose Files" else "Add More Files")
            }
            OutlinedButton(
                onClick = {
                    launchUploadExternalPicker("Could not open the Telegram file picker") {
                        filePicker.launch(telegramUploadExternalPickerMimeTypes())
                    }
                },
                enabled = !uploading,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Browse other files")
            }
            if (selectedFiles.isEmpty()) {
                Text("No files selected yet.", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp, modifier = Modifier.padding(vertical = 12.dp))
            } else {
                selectedFiles.forEachIndexed { index, file ->
                    Card(
                        Modifier.fillMaxWidth().padding(top = 7.dp),
                        colors = CardDefaults.cardColors(containerColor = androidx.compose.material3.MaterialTheme.colorScheme.surface),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Row(
                            Modifier.fillMaxWidth().padding(10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(Icons.Default.InsertDriveFile, null, tint = MaterialTheme.colorScheme.primary)
                            Spacer(Modifier.size(8.dp))
                            Column(Modifier.weight(1f)) {
                                Text(file.name, color = MaterialTheme.colorScheme.onSurface, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                Text(file.sizeBytes?.let(::formatUploadFileSize) ?: "Size unavailable", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 10.sp)
                            }
                            IconButton(
                                onClick = { selectedFiles = selectedFiles.filterIndexed { i, _ -> i != index } },
                                enabled = !uploading
                            ) {
                                Icon(Icons.Default.DeleteOutline, "Remove file", tint = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
            }

            OutlinedTextField(
                value = folderPath,
                onValueChange = { folderPath = it },
                enabled = !uploading,
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                label = { Text("Cloud folder (optional)") },
                placeholder = { Text("e.g. Photos/2026 or Work/Documents") }
            )
            Text(
                "Choose where uploaded files appear in Cloud Gallery. Leave empty for the root folder; a new folder path is created automatically.",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                fontSize = 11.sp
            )

            HorizontalDivider(Modifier.padding(vertical = 12.dp))
            Text("Cloud Storage Password", color = MaterialTheme.colorScheme.onSurface, fontWeight = FontWeight.Bold)
            OutlinedTextField(
                value = password,
                onValueChange = { password = it },
                enabled = !uploading,
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                label = { Text("Cloud Storage password") },
                visualTransformation = if (showPassword) VisualTransformation.None else PasswordVisualTransformation(),
                trailingIcon = {
                    TextButton(onClick = { showPassword = !showPassword }, enabled = !uploading) {
                        Text(if (showPassword) "Hide" else "Show")
                    }
                }
            )
            if (!passwordConfigured && pendingPasswordSetup == null) {
                OutlinedTextField(
                    value = passwordConfirmation,
                    onValueChange = { passwordConfirmation = it },
                    enabled = !uploading,
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    label = { Text("Confirm new Cloud Storage password") },
                    visualTransformation = if (showPassword) VisualTransformation.None else PasswordVisualTransformation()
                )
                if (passwordConfirmation.isNotEmpty() && password != passwordConfirmation) {
                    Text(
                        "Passwords do not match. Re-enter the same password in both fields.",
                        color = androidx.compose.material3.MaterialTheme.colorScheme.error,
                        fontSize = 11.sp
                    )
                }
            }
            Text(
                "This password is separate from your Private Vault password. Keep it safe; you will need the same Cloud Storage password to decrypt these files later.",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                fontSize = 11.sp
            )
            Text("Find an Existing Cloud Password", color = MaterialTheme.colorScheme.onSurface, fontWeight = FontWeight.Bold)
            Text(
                "On a new device, scan each connected Telegram account for its encrypted Cloud password marker. A channel name is only a label; the entered password must pass cryptographic verification before the channel is selected.",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                fontSize = 11.sp
            )
            availableAccounts.forEach { account ->
                OutlinedButton(
                    onClick = {
                        if (!verifierBusy) {
                            verifierBusy = true
                            verifierStatus = "Scanning ${account.displayName} for an encrypted Cloud password marker…"
                            scope.launch {
                                try {
                                    val found = withContext(Dispatchers.IO) {
                                        val client = TelegramTdLibSessionRegistry.getOrCreate(context, account.id)
                                        client.start(
                                            TelegramApiCredentials.fromBuildConfig(),
                                            TelegramSessionLocation.forAccount(account.id)
                                        )
                                        client.awaitReady()
                                        client.discoverPrivateCloudPasswordVerifierChannels()
                                    }
                                    verifierCandidates = verifierCandidates.filterNot { it.accountId == account.id } +
                                        found.map { candidate ->
                                            TelegramCloudVerifierCandidateSelection(
                                                accountId = account.id,
                                                accountName = account.displayName,
                                                candidate = candidate
                                            )
                                        }
                                    verifierStatus = if (found.isEmpty()) {
                                        "No encrypted Cloud password marker was found in ${account.displayName}."
                                    } else {
                                        "Found ${found.size} possible Cloud channel(s) in ${account.displayName}. Verify the password before using one."
                                    }
                                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                                    throw cancelled
                                } catch (error: Exception) {
                                    verifierStatus = error.message ?: "Could not scan ${account.displayName}."
                                } finally {
                                    verifierBusy = false
                                }
                            }
                        }
                    },
                    enabled = !uploading && !verifierBusy,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(if (verifierBusy) "Scanning…" else "Scan ${account.displayName}")
                }
            }
            verifierCandidates.forEach { selection ->
                Card(
                    Modifier.fillMaxWidth().padding(top = 6.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Column(Modifier.fillMaxWidth().padding(12.dp)) {
                        Text(selection.accountName, color = MaterialTheme.colorScheme.onSurface, fontWeight = FontWeight.SemiBold)
                        Text("Private channel: ${selection.candidate.title}", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(
                            "Encrypted marker: ${selection.candidate.encryptedVerifierSizeBytes} bytes. The title is not proof of ownership.",
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            fontSize = 10.sp
                        )
                        Button(
                            onClick = {
                                val enteredPassword = password
                                if (enteredPassword.length < 6 || verifierBusy) {
                                    verifierStatus = "Enter the Cloud Storage password before verifying this channel."
                                } else {
                                    verifierBusy = true
                                    verifierStatus = "Revalidating and downloading the encrypted marker…"
                                    scope.launch {
                                        var markerFile: File? = null
                                        var markerBytes: ByteArray? = null
                                        try {
                                            withContext(Dispatchers.IO) {
                                                val client = TelegramTdLibSessionRegistry.getOrCreate(context, selection.accountId)
                                                client.start(
                                                    TelegramApiCredentials.fromBuildConfig(),
                                                    TelegramSessionLocation.forAccount(selection.accountId)
                                                )
                                                client.awaitReady()
                                                client.verifyPrivateCloudPasswordVerifierCandidate(selection.candidate)
                                                val markerDirectory = File(context.cacheDir, "telegram_cloud_verifier")
                                                check(markerDirectory.mkdirs() || markerDirectory.isDirectory) {
                                                    "Could not create a private temporary verifier directory."
                                                }
                                                markerFile = File(
                                                    markerDirectory,
                                                    "verify-${java.util.UUID.randomUUID()}.tmp"
                                                )
                                                client.downloadEncryptedDocument(
                                                    selection.candidate.chatId,
                                                    selection.candidate.verifierMessageId,
                                                    markerFile!!
                                                )
                                                markerBytes = markerFile!!.readBytes()
                                                check(markerBytes!!.size.toLong() ==
                                                    selection.candidate.encryptedVerifierSizeBytes) {
                                                    "Downloaded Cloud password marker size did not match discovery."
                                                }
                                                check(passwordManager.verifyRemoteVerifier(
                                                    markerBytes!!,
                                                    enteredPassword.toCharArray()
                                                )) {
                                                    "Incorrect Cloud Storage password for this Telegram channel."
                                                }
                                                if (passwordConfigured) {
                                                    check(passwordManager.verify(enteredPassword.toCharArray())) {
                                                        "The password matches Telegram but not this device's local recovery package. Import the matching recovery package or resolve the password mismatch before selecting this channel."
                                                    }
                                                }
                                                TelegramCloudChannelCache(context).save(
                                                    selection.accountId,
                                                    selection.candidate.chatId,
                                                    enteredPassword.toCharArray()
                                                )
                                            }
                                            verifierCandidates = verifierCandidates.filterNot {
                                                it.accountId == selection.accountId &&
                                                    it.candidate.chatId == selection.candidate.chatId
                                            }
                                            verifierStatus = if (passwordConfigured) {
                                                "Cloud password verified. ${selection.accountName} is now linked to this private Cloud channel."
                                            } else {
                                                "Cloud password verified and channel linked. This device still needs a local Cloud password setup or the matching recovery package plus recovery code before uploads can start."
                                            }
                                        } catch (cancelled: kotlinx.coroutines.CancellationException) {
                                            throw cancelled
                                        } catch (error: Exception) {
                                            verifierStatus = error.message ?: "Cloud password verification failed."
                                        } finally {
                                            markerBytes?.fill(0)
                                            markerFile?.delete()
                                            password = ""
                                            verifierBusy = false
                                        }
                                    }
                                }
                            },
                            enabled = !uploading && !verifierBusy && password.length >= 6,
                            modifier = Modifier.fillMaxWidth()
                        ) { Text("Verify & Use Channel") }
                    }
                }
            }
            verifierStatus?.let {
                Text(it, color = MaterialTheme.colorScheme.onSurface, fontSize = 12.sp)
            }

            if (!passwordConfigured && pendingPasswordSetup == null) {
                Text(
                    "For older Cloud uploads, enter the exact password previously used. To restore an existing setup on another device, import the encrypted recovery package and enter its separate recovery code. If you know the original password, you may also create a fresh local recovery package after verifying the Telegram marker.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontSize = 11.sp
                )
                Button(
                    onClick = {
                        try {
                            pendingPasswordSetup = passwordManager.prepare(password.toCharArray())
                            password = ""
                            passwordConfirmation = ""
                            recoveryPackageSaved = false
                            recoveryCodeConfirmed = false
                            recoveryCodeInput = ""
                            message = "Save the encrypted recovery package and recovery code before activation."
                        } catch (cancelled: kotlinx.coroutines.CancellationException) {
                            throw cancelled
                        } catch (error: Exception) {
                            message = error.message ?: "Could not prepare Cloud password protection."
                        }
                    },
                    enabled = !uploading && password.length >= 6 && password == passwordConfirmation,
                    modifier = Modifier.fillMaxWidth()
                ) { Text("Create Cloud Password Protection") }
            }

            pendingPasswordSetup?.let { setup ->
                Card(
                    Modifier.fillMaxWidth().padding(top = 10.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Column(Modifier.fillMaxWidth().padding(12.dp)) {
                        Text("Cloud Recovery Code", color = MaterialTheme.colorScheme.onSurface, fontWeight = FontWeight.Bold)
                        Text(
                            "Save this 64-character code separately from the recovery package. Anyone with both can recover your Cloud password.",
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            fontSize = 11.sp
                        )
                        Spacer(Modifier.size(8.dp))
                        SelectionContainer {
                            Text(setup.recoveryCode.chunked(4).joinToString(" "), color = MaterialTheme.colorScheme.onSurface, fontWeight = FontWeight.SemiBold, fontFamily = FontFamily.Monospace)
                        }
                        TextButton(onClick = {
                            clipboard.setText(AnnotatedString(setup.recoveryCode))
                            message = "Recovery code copied. Store it somewhere private."
                        }) { Text("Copy Recovery Code") }
                        OutlinedButton(
                            onClick = {
                                launchUploadExternalPicker("Could not open the Cloud recovery export picker", "telegram-recovery-export") {
                                    recoveryPackageExporter.launch("Habib_Storage_Cloud_Recovery.hcr")
                                }
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(if (recoveryPackageSaved) "Save Again" else "Save Recovery Package")
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(
                                checked = recoveryCodeConfirmed,
                                onCheckedChange = { recoveryCodeConfirmed = it }
                            )
                            Text("I saved the recovery code separately.", color = MaterialTheme.colorScheme.onSurface, fontSize = 11.sp)
                        }
                        Button(
                            onClick = {
                                try {
                                    val restored = passwordManager.restore(
                                        setup.portablePackage,
                                        setup.recoveryCode.toCharArray()
                                    )
                                    password = String(restored)
                                    restored.fill('\u0000')
                                    passwordConfigured = true
                                    pendingPasswordSetup = null
                                    recoveryCodeConfirmed = false
                                    message = "Cloud password protection activated. Verify the password before uploading."
                                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                                    throw cancelled
                                } catch (error: Exception) {
                                    message = error.message ?: "Could not activate Cloud password protection."
                                }
                            },
                            enabled = recoveryPackageSaved && recoveryCodeConfirmed,
                            modifier = Modifier.fillMaxWidth()
                        ) { Text("Activate Cloud Password") }
                    }
                }
            }

            if (passwordConfigured) {
                OutlinedButton(
                    onClick = {
                        launchUploadExternalPicker(
                            "Could not open the Cloud recovery export picker",
                            "telegram-recovery-export"
                        ) {
                            recoveryPackageExporter.launch("Habib_Storage_Cloud_Recovery.hcr")
                        }
                    },
                    enabled = !uploading,
                    modifier = Modifier.fillMaxWidth()
                ) { Text("Export Recovery Package") }
                OutlinedTextField(
                    value = recoveryCodeInput,
                    onValueChange = { recoveryCodeInput = it.filter { c -> c in '0'..'9' || c in 'a'..'f' || c in 'A'..'F' }.uppercase().take(64) },
                    enabled = !uploading,
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    label = { Text("64-character Cloud Recovery Code") }
                )
                OutlinedButton(
                    onClick = {
                        try {
                            val recovered = passwordManager.recover(recoveryCodeInput.toCharArray())
                            password = String(recovered)
                            recovered.fill('\u0000')
                            recoveryCodeInput = ""
                            message = "Cloud password recovered on this device."
                        } catch (cancelled: kotlinx.coroutines.CancellationException) {
                            throw cancelled
                        } catch (error: Exception) {
                            message = error.message ?: "Cloud password recovery failed."
                        }
                    },
                    enabled = !uploading && recoveryCodeInput.length == 64,
                    modifier = Modifier.fillMaxWidth()
                ) { Text("Recover Password") }
            } else if (pendingPasswordSetup == null) {
                OutlinedTextField(
                    value = recoveryCodeInput,
                    onValueChange = { recoveryCodeInput = it.filter { c -> c in '0'..'9' || c in 'a'..'f' || c in 'A'..'F' }.uppercase().take(64) },
                    enabled = !uploading,
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    label = { Text("Recovery Code for Imported Package") }
                )
                OutlinedButton(
                    onClick = {
                        launchUploadExternalPicker("Could not open the Cloud recovery import picker", "telegram-recovery-import") {
                            recoveryPackageImporter.launch(arrayOf("application/octet-stream", "*/*"))
                        }
                    },
                    enabled = !uploading && recoveryCodeInput.length == 64,
                    modifier = Modifier.fillMaxWidth()
                ) { Text("Import & Restore") }
            }
            Spacer(Modifier.size(12.dp))
            notificationPermissionStatus?.let { Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 11.sp) }
            if (uploading) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = {
                            val targetAccounts = selectedAccountIds.toSet()
                            if (uploadPaused) {
                                // Continue only the current batch loop. Existing PAUSED queue items
                                // stay paused until their per-job Re-key & Retry cleanup completes.
                                uploadPaused = false
                                message = "The current batch will continue. Previously paused uploads remain stopped; use Re-key & Retry below to remove old Telegram messages and assign fresh names."
                            } else {
                                uploadPaused = true
                                scope.launch(Dispatchers.IO) { uploadQueue.pauseForAccounts(targetAccounts) }
                            }
                        },
                        enabled = !cancelAfterCurrentFile,
                        modifier = Modifier.weight(1f)
                    ) { Text(if (uploadPaused) "Continue batch" else "Pause after current file") }
                    OutlinedButton(
                        onClick = { cancelAfterCurrentFile = true; uploadPaused = false },
                        modifier = Modifier.weight(1f)
                    ) { Text("Stop after current file") }
                }
                if (uploadPaused) Text("Paused before the next file. The current file is allowed to finish safely.", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 11.sp)
                if (cancelAfterCurrentFile) Text("Stop requested. The current file will finish; remaining files will not start.", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 11.sp)
            }
            Button(
                onClick = {
                    uploading = true
                    uploadPaused = false
                    cancelAfterCurrentFile = false
                    progress = "Preparing encrypted uploads…"
                    message = null
                    results = emptyList()
                    val filesToUpload = selectedFiles.toList()
                    val destinations = effectiveSelectedAccountIds.toSet()
                    val credential = password
                    scope.launch {
                        val collected = mutableListOf<TelegramCloudUploadResult>()
                        val successfullyUploadedUris = mutableSetOf<Uri>()
                        var failure: String? = null
                        try {
                            progress = "Verifying Cloud Storage password…"
                            val passwordValid = withContext(Dispatchers.IO) {
                                passwordManager.verify(credential.toCharArray())
                            }
                            if (!passwordValid) {
                                failure = "Incorrect Cloud Storage password. Use the recovery code if you have forgotten it."
                            } else {
                                for ((index, file) in filesToUpload.withIndex()) {
                                    if (cancelAfterCurrentFile) break
                                    while (uploadPaused && !cancelAfterCurrentFile) delay(250)
                                    if (cancelAfterCurrentFile) break
                                    progress = "Encrypting and queueing file ${index + 1} of ${filesToUpload.size}…"
                                    try {
                                        val fileResults = uploadService.upload(
                                        sourceUri = file.uri,
                                        selectedAccountIds = destinations,
                                        password = credential.toCharArray(),
                                        premiumAccountIds = premiumAccountIds,
                                        folderPath = folderPath,
                                        onProgress = { update ->
                                            scope.launch(Dispatchers.Main) { progress = update }
                                        }
                                    )
                                        collected += fileResults
                                        if (fileResults.isNotEmpty() && fileResults.all { it.success }) {
                                            successfullyUploadedUris += file.uri
                                        }
                                    } catch (cancelled: CancellationException) {
                                        throw cancelled
                                    } catch (error: Exception) {
                                        failure = error.message ?: "Upload could not be completed."
                                        break
                                    }
                                }
                            }
                        } finally {
                            // Do not retain the entered Cloud Storage password after an upload attempt.
                            password = ""
                            progress = null
                            uploading = false
                            uploadPaused = false
                        }
                        if (successfullyUploadedUris.isNotEmpty()) {
                            val remainingFiles = UploadNavigationPolicy.remainingItemsAfterSuccessfulUploads(selectedFiles) { it.uri in successfullyUploadedUris }
                            selectedFiles = remainingFiles
                            // Persist the unfinished queue before leaving or disposing this screen.
                            onPendingFilesChanged(remainingFiles.map { it.uri })
                        } else {
                            onPendingFilesChanged(selectedFiles.map { it.uri })
                        }
                        results = collected
                        message = telegramUploadBatchSummary(
                            results = collected,
                            failure = failure,
                            stoppedAfterCurrentFile = cancelAfterCurrentFile
                        )
                        if (exitAfterUpload) {
                            exitAfterUpload = false
                            onBack()
                        }
                    }
                },
                enabled = !uploading && passwordConfigured && selectedFiles.isNotEmpty() &&
                    effectiveSelectedAccountIds.isNotEmpty() && password.length >= 6,
                modifier = Modifier.fillMaxWidth()
            ) {
                if (uploading) {
                    CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.size(8.dp))
                    Text("Uploading…")
                } else {
                    Icon(Icons.Default.CloudUpload, null)
                    Spacer(Modifier.size(8.dp))
                    Text("Encrypt & Upload")
                }
            }

            progress?.let {
                Spacer(Modifier.size(10.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.size(8.dp))
                    Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 11.sp)
                }
            }
            message?.let {
                Spacer(Modifier.size(10.dp))
                CompactExpandableMessage(
                    text = it,
                    color = if (results.isNotEmpty() && results.all { item -> item.success }) UploadGreen else MaterialTheme.colorScheme.onSurface,
                    maxLines = 3,
                    fontSize = 12.sp
                )
            }
            results.forEach { result ->
                Card(
                    Modifier.fillMaxWidth().padding(top = 7.dp),
                    colors = CardDefaults.cardColors(
                        containerColor = if (result.success) androidx.compose.material3.MaterialTheme.colorScheme.surface
                        else androidx.compose.material3.MaterialTheme.colorScheme.errorContainer
                    )
                ) {
                    Column(Modifier.padding(10.dp)) {
                        Text(
                            "${when (result.stage) {
                                TelegramCloudUploadResultStage.QUEUED -> "Queued"
                                TelegramCloudUploadResultStage.ALREADY_PRESENT -> "Already present"
                                TelegramCloudUploadResultStage.FAILED -> "Not queued"
                            }} • ${result.accountName}",
                            color = MaterialTheme.colorScheme.onSurface,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 12.sp
                        )
                        Text(result.message, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 11.sp)
                    }
                }
            }

            Spacer(Modifier.size(10.dp))
            Text(
                "Cloud Uploads are stored in a separate private Telegram channel and do not appear inside Private Vault recovery. The selected source files remain unchanged on this phone.",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                fontSize = 11.sp
            )
        }
    }
    if (showGalleryPicker) {
        DeviceGalleryScreen(
            initialTab = initialPickerTab,
            startInSelectionMode = true,
            onUploadSelected = { uris ->
                if (uris.isNotEmpty()) {
                    val newlySelected = newTelegramUploadUris(
                        selectedFiles.map { it.uri }, uris
                    ).map { uri ->
                        val (name, size) = queryUploadFileMetadata(context, uri)
                        TelegramUploadSelection(uri, name, size)
                    }
                    if (newlySelected.isNotEmpty()) {
                        selectedFiles = selectedFiles + newlySelected
                        message = null
                        results = emptyList()
                    }
                }
                showGalleryPicker = false
            },
            onCancelUploadSelection = { showGalleryPicker = false }
        )
    }
    }
}

private fun queryUploadFileMetadata(context: Context, uri: Uri): Pair<String, Long?> {
    var name = uri.lastPathSegment?.substringAfterLast("/")?.takeIf { it.isNotBlank() } ?: "Selected file"
    var size: Long? = null
    runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (nameIndex >= 0) name = cursor.getString(nameIndex)?.takeIf { it.isNotBlank() } ?: name
                if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) size = cursor.getLong(sizeIndex)
            }
        }
    }.onFailure { size = null }
    return name to size
}

private fun formatUploadFileSize(bytes: Long): String {
    if (bytes < 1024L) return "$bytes B"
    val units = listOf("KB", "MB", "GB", "TB")
    var value = bytes.toDouble()
    var index = -1
    do {
        value /= 1024.0
        index++
    } while (value >= 1024.0 && index < units.lastIndex)
    return String.format(java.util.Locale.US, "%.1f %s", value, units[index])
}


private val UploadGreen = Color(0xFF0B7A55)

@Composable
private fun UploadPageHeader(title: String, subtitle: String) {
    Column(
        Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.primaryContainer).padding(horizontal = 20.dp, vertical = 18.dp)
    ) {
        Text(title, color = MaterialTheme.colorScheme.onSurface, fontSize = 22.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.size(4.dp))
        Text(subtitle, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
    }
}
