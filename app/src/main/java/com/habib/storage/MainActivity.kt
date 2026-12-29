package com.habib.storage

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import com.habib.storage.security.AppLockRepository
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import coil.compose.AsyncImage
import android.media.MediaPlayer
import android.widget.VideoView
import android.widget.MediaController
import android.graphics.Bitmap
import android.util.Xml
import org.xmlpull.v1.XmlPullParser
import java.io.ByteArrayInputStream
import java.io.File
import java.util.zip.ZipInputStream
import android.graphics.pdf.PdfRenderer
import androidx.compose.foundation.Image
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.activity.ComponentActivity
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.lifecycleScope
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.habib.storage.cloud.CloudAccount
import com.habib.storage.cloud.CloudConnectionState
import com.habib.storage.cloud.CloudProvider
import com.habib.storage.cloud.BackupDestinationRepository
import com.habib.storage.cloud.BackupSettings
import com.habib.storage.cloud.BackupSettingsRepository
import com.habib.storage.cloud.VaultCloudBackupCredentialStore
import com.habib.storage.cloud.VaultCloudBackupScheduler
import com.habib.storage.cloud.SharedPreferencesCloudAccountRepository
import com.habib.storage.cloud.supportedAutomaticBackupAccounts
import com.habib.storage.cloud.TelegramCloudUploadScheduler
import com.habib.storage.cloud.TelegramCloudUploadNotifications
import com.habib.storage.cloud.AndroidVaultImportServiceFactory
import com.habib.storage.cloud.TelegramAccountDataCleaner
import com.habib.storage.cloud.TelegramAccountDeletionGate
import com.habib.storage.cloud.TelegramCloudGallerySessionHolder
import com.habib.storage.telegram.TelegramAccountScreen
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkQuery

private var Blue by mutableStateOf(Color(0xFF0866E8))
private var DeepBlue by mutableStateOf(Color(0xFF0645B5))
private val Gold = Color(0xFFFFC928)
private val Ink = Color(0xFF17243A)
private val Muted = Color(0xFF5B6B82)
private val MutedIcon = Color(0xFF718096)
private var Pale by mutableStateOf(Color(0xFFF3F7FF))
private val Green = Color(0xFF0B7A55)

@Volatile
private var vaultPreviewCacheCleanedForProcess = false

/**
 * True once this process has either begun an external picker or restored one
 * that it already knew about. A persisted picker session found while this is
 * still false means the previous process died with the picker outstanding:
 * a screen-off during that gap cannot be observed, so the session must be
 * treated as expired instead of trusting its selection.
 */
@Volatile
private var externalPickerKnownToProcess = false

/** Test-only: simulate a fresh process that never saw the persisted picker. */
internal fun resetExternalPickerProcessKnowledgeForTest() {
    externalPickerKnownToProcess = false
}

private fun applyAccentPalette(accent: AppAccent) {
    when (accent) {
        AppAccent.BLUE -> {
            Blue = Color(0xFF0866E8)
            DeepBlue = Color(0xFF0645B5)
            Pale = Color(0xFFF3F7FF)
        }
        AppAccent.PURPLE -> {
            Blue = Color(0xFF7048C8)
            DeepBlue = Color(0xFF4D2B99)
            Pale = Color(0xFFF5F0FF)
        }
        AppAccent.TEAL -> {
            Blue = Color(0xFF00796B)
            DeepBlue = Color(0xFF00574F)
            Pale = Color(0xFFEAF7F5)
        }
    }
}

internal fun externalPickerExpiryMessage(
    itemDescription: String,
    screenOff: Boolean,
    hasSelection: Boolean
): String {
    val selection = if (hasSelection) {
        "Android returned a selection for the $itemDescription, but the expired result was rejected."
    } else {
        "No $itemDescription was selected."
    }
    return if (screenOff) {
        "The phone screen was turned off while choosing the $itemDescription. $selection"
    } else {
        "The $itemDescription picker expired or was interrupted before its result could be accepted. $selection"
    }
}

/** Structured picker-finish evidence: cause only when proven. */
internal data class ExternalPickerFinishResult(
    val expired: Boolean,
    val cause: PickerExpiryCause,
    val startedAtElapsedRealtime: Long,
    val screenOffGenerationAtStart: Int,
    val appUnlockGenerationAtStart: Int,
    val vaultUnlockGenerationAtStart: Int,
    val tokenCurrent: Boolean
)

internal fun launchExternalPickerWithCleanup(
    begin: () -> Unit,
    launch: () -> Unit,
    finish: () -> Unit
): Exception? {
    begin()
    return try {
        launch()
        null
    } catch (failure: Exception) {
        runCatching { finish() }
        failure
    }
}

class MainActivity : FragmentActivity() {
    private var appUnlocked by mutableStateOf(false)
    private var openUploadManagerFromNotification by mutableStateOf(false)
    private var appUnlockGenerationState = 0

    /** Live App Lock state, readable at report-completion time. */
    internal val isAppUnlockedLive: Boolean
        get() = appUnlocked

    /** Increments on every transition into the unlocked state. */
    internal val appUnlockGeneration: Int
        get() = appUnlockGenerationState

    private fun markAppUnlocked() {
        if (!appUnlocked) appUnlockGenerationState++
        appUnlocked = true
    }
    private var lockCheckPending by mutableStateOf(false)
    private var externalPickerInProgress = false
    private var externalPickerStartedAtElapsedRealtime = 0L
    private var externalPickerExpired = false
    private var externalPickerScreenOffGeneration = 0
    private var externalPickerToken = ""
    private var externalPickerKind = ""
    private var externalPickerLauncherId = ""
    private var externalPickerRestoredAfterProcessDeathFlag = false
    private var externalPickerAppUnlockGenerationAtStart =
        VaultSessionSecurityPolicy.UNKNOWN_UNLOCK_GENERATION
    private var externalPickerVaultUnlockGenerationAtStart =
        VaultSessionSecurityPolicy.UNKNOWN_UNLOCK_GENERATION
    private var externalPickerExpiryCause: PickerExpiryCause? = null
    private var externalPickerWatchdogJob: Job? = null
    private val externalPickerPreferences by lazy {
        getSharedPreferences("external_picker_session_v2", Context.MODE_PRIVATE)
    }
    private var screenOffReceiverRegistered = false
    private var backgroundLockCheckJob: Job? = null
    private var activeTaskIdleListener: AutoCloseable? = null
    private var vaultScreenOffGeneration by mutableIntStateOf(0)

    /** Observable screen-off signal for Private Vault, independent of App Lock settings. */
    internal val vaultScreenOffSignal: Int
        get() = vaultScreenOffGeneration

    /** True until Android delivers the picker callback, including after the watchdog expires. */
    internal val isExternalPickerInProgress: Boolean
        get() = externalPickerStartedAtElapsedRealtime > 0L

    companion object {
        const val EXTRA_OPEN_UPLOAD_MANAGER = "com.habib.storage.OPEN_UPLOAD_MANAGER"
    }

    private val screenOffReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == Intent.ACTION_SCREEN_OFF) {
                // Persist the monotonic screen-off generation independently of the
                // picker session so process recreation cannot erase a security event.
                vaultScreenOffGeneration = VaultScreenOffGenerationStore(this@MainActivity)
                    .incrementAndGet(vaultScreenOffGeneration)
                if (externalPickerToken.isNotBlank()) {
                    externalPickerExpired = true
                    externalPickerInProgress = false
                    externalPickerExpiryCause = PickerExpiryCause.SCREEN_OFF
                    persistExternalPickerSession()
                }
                if (AppLockRepository(this@MainActivity).isConfigured()) {
                    // A deliberate phone lock always overrides the background grace period and active work.
                    lockApp()
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        CloudGalleryCrashLog.install(this)
        super.onCreate(savedInstanceState)
        // A new process has no in-memory archive ownership leases. Clean only
        // abandoned Vault app-export ZIPs before any restored picker can use them.
        VaultInstalledAppArchiveFiles.cleanupOrphans(cacheDir)
        restoreExternalPickerSession()
        openUploadManagerFromNotification = intent.getBooleanExtra(EXTRA_OPEN_UPLOAD_MANAGER, false)
        // Remove decrypted Vault previews once per process, not on configuration-driven Activity recreation.
        if (!vaultPreviewCacheCleanedForProcess) {
            AndroidVaultImportServiceFactory(this).clearPreviewCache()
            TelegramCloudGallerySessionHolder.clear(this)
            vaultPreviewCacheCleanedForProcess = true
        }
        // Recover any encrypted Telegram uploads left queued by a previous process.
        TelegramCloudUploadScheduler.reconcile(this)
        val screenOffFilter = IntentFilter(Intent.ACTION_SCREEN_OFF)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(screenOffReceiver, screenOffFilter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(screenOffReceiver, screenOffFilter)
        }
        screenOffReceiverRegistered = true
        if (AppLockRepository(this).isDisabledByUser()) markAppUnlocked()
        activeTaskIdleListener = AppLockActiveTaskTracker.addOnIdleListener {
            runOnUiThread {
                if (!isFinishing && !isDestroyed) recheckAppLockAfterActiveWork()
            }
        }
        WorkManager.getInstance(this)
            .getWorkInfosLiveData(WorkQuery.fromStates(listOf(WorkInfo.State.RUNNING)))
            .observe(this) {
                recheckAppLockAfterActiveWork()
            }
        setContent {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                when {
                    lockCheckPending -> CircularProgressIndicator()
                    appUnlocked -> HabibStorageApp(isAppLocked = false, openUploadManagerOnStart = openUploadManagerFromNotification, onUploadManagerNotificationConsumed = {
                        openUploadManagerFromNotification = false
                        intent.removeExtra(EXTRA_OPEN_UPLOAD_MANAGER)
                    }, onAppLockDisabled = { markAppUnlocked() })
                    else -> {
                        // Dispose the previous screen and any open dialogs while App Lock is active.
                        BackHandler(enabled = true) { }
                        AppLockGate(onUnlocked = { markAppUnlocked() })
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getBooleanExtra(EXTRA_OPEN_UPLOAD_MANAGER, false)) {
            openUploadManagerFromNotification = true
        }
    }

    override fun onStart() {
        super.onStart()
        if (externalPickerInProgress) return

        val repository = AppLockRepository(this)
        if (!appUnlocked || !repository.isConfigured()) {
            AppLockBackgroundState(this).clear()
            return
        }

        val backgroundState = AppLockBackgroundState(this)
        val backgroundedAt = backgroundState.getBackgroundedAt() ?: return
        if (!AppLockBackgroundPolicy.hasTimedOut(backgroundedAt, SystemClock.elapsedRealtime())) {
            backgroundState.clear()
            return
        }
        recheckAppLockAfterActiveWork()
    }

    /**
     * If the grace period expired while a long task was running, keep the original
     * background timestamp and re-check when the last UI task or WorkManager job ends.
     */
    private fun recheckAppLockAfterActiveWork() {
        if (externalPickerInProgress || !appUnlocked || !AppLockRepository(this).isConfigured()) return
        val backgroundState = AppLockBackgroundState(this)
        val backgroundedAt = backgroundState.getBackgroundedAt() ?: return
        if (!AppLockBackgroundPolicy.hasTimedOut(backgroundedAt, SystemClock.elapsedRealtime())) return
        if (AppLockActiveTaskTracker.hasActiveTasks()) return

        lockCheckPending = true
        backgroundLockCheckJob?.cancel()
        backgroundLockCheckJob = lifecycleScope.launch {
            val hasActiveWork = runCatching {
                withContext(Dispatchers.IO) {
                    AppLockBackgroundPolicy.hasActiveWork(this@MainActivity)
                }
            }.getOrDefault(false)

            lockCheckPending = false
            val latestBackgroundedAt = backgroundState.getBackgroundedAt()
            if (latestBackgroundedAt != null &&
                AppLockBackgroundPolicy.shouldLockAfterWork(
                    latestBackgroundedAt,
                    SystemClock.elapsedRealtime(),
                    hasActiveWork
                ) &&
                AppLockRepository(this@MainActivity).isConfigured()
            ) {
                backgroundState.clear()
                lockApp()
            }
        }
    }

    override fun onStop() {
        backgroundLockCheckJob?.cancel()
        backgroundLockCheckJob = null
        lockCheckPending = false
        if (appUnlocked && !externalPickerInProgress && AppLockRepository(this).isConfigured()) {
            // Monotonic time avoids wall-clock changes affecting the 10-minute timeout.
            AppLockBackgroundState(this).markBackgrounded(SystemClock.elapsedRealtime())
        }
        super.onStop()
    }

    private fun lockApp() {
        backgroundLockCheckJob?.cancel()
        backgroundLockCheckJob = null
        lockCheckPending = false
        AppLockBackgroundState(this).clear()
        // A screen-off may lock the app while Android's picker is still on top.
        // Keep the start timestamp for rejecting its eventual result, but stop
        // treating the picker as an active app-switch grace period.
        externalPickerInProgress = false
        TelegramCloudGallerySessionHolder.clear(this)
        appUnlocked = false
    }

    override fun onDestroy() {
        backgroundLockCheckJob?.cancel()
        activeTaskIdleListener?.close()
        activeTaskIdleListener = null
        if (screenOffReceiverRegistered) {
            unregisterReceiver(screenOffReceiver)
            screenOffReceiverRegistered = false
        }
        super.onDestroy()
    }

    private fun persistExternalPickerSession() {
        externalPickerPreferences.edit()
            .putString("token", externalPickerToken)
            .putString("kind", externalPickerKind)
            .putString("launcher_id", externalPickerLauncherId)
            .putLong("started_at", externalPickerStartedAtElapsedRealtime)
            .putBoolean("expired", externalPickerExpired)
            .putBoolean("restored_after_process_death", externalPickerRestoredAfterProcessDeathFlag)
            .putInt("screen_off_generation", externalPickerScreenOffGeneration)
            .putInt("app_unlock_generation", externalPickerAppUnlockGenerationAtStart)
            .putInt("vault_unlock_generation", externalPickerVaultUnlockGenerationAtStart)
            .putString("expiry_cause", externalPickerExpiryCause?.name)
            .commit()
    }

    private fun clearExternalPickerSession() {
        externalPickerPreferences.edit().clear().commit()
        externalPickerToken = ""
        externalPickerKind = ""
        externalPickerLauncherId = ""
        externalPickerRestoredAfterProcessDeathFlag = false
        externalPickerStartedAtElapsedRealtime = 0L
        externalPickerExpired = false
        externalPickerInProgress = false
        externalPickerAppUnlockGenerationAtStart =
            VaultSessionSecurityPolicy.UNKNOWN_UNLOCK_GENERATION
        externalPickerVaultUnlockGenerationAtStart =
            VaultSessionSecurityPolicy.UNKNOWN_UNLOCK_GENERATION
        externalPickerExpiryCause = null
        externalPickerWatchdogJob?.cancel()
        externalPickerWatchdogJob = null
    }

    private fun scheduleExternalPickerWatchdog(
        token: String,
        restoredPicker: Boolean = false
    ) {
        // Bind the watchdog to the App AND Vault unlock generations at
        // launch. A restored picker (or unknown evidence) gets an
        // unknown baseline: expiry marks it expired but never locks a
        // fresh unlock.
        val appGenerationAtSchedule =
            VaultSessionSecurityPolicy.watchdogUnlockGenerationBaseline(
                currentUnlockGeneration = externalPickerAppUnlockGenerationAtStart,
                appUnlockedAtSchedule = appUnlocked &&
                    externalPickerAppUnlockGenerationAtStart !=
                    VaultSessionSecurityPolicy.UNKNOWN_UNLOCK_GENERATION,
                restoredPicker = restoredPicker
            )
        val vaultGenerationAtSchedule = if (restoredPicker) {
            VaultSessionSecurityPolicy.UNKNOWN_UNLOCK_GENERATION
        } else externalPickerVaultUnlockGenerationAtStart
        externalPickerWatchdogJob?.cancel()
        val elapsed = SystemClock.elapsedRealtime()
        val remaining = (externalPickerStartedAtElapsedRealtime +
            VaultSessionSecurityPolicy.PICKER_TIMEOUT_MILLIS - elapsed).coerceAtLeast(0L)
        externalPickerWatchdogJob = lifecycleScope.launch {
            delay(remaining)
            if (externalPickerToken == token && externalPickerStartedAtElapsedRealtime > 0L) {
                externalPickerExpired = true
                externalPickerInProgress = false
                externalPickerExpiryCause = PickerExpiryCause.TIMEOUT
                persistExternalPickerSession()
                AppLockBackgroundState(this@MainActivity).clear()
                // Expiry marking above is unconditional; locking is not:
                // a fresh App/Vault unlock since launch must survive, and
                // unknown/restored evidence never locks.
                if (AppLockRepository(this@MainActivity).isConfigured() &&
                    VaultSessionSecurityPolicy.shouldWatchdogLockApp(
                        appGenerationAtSchedule, appUnlockGenerationState,
                        vaultGenerationAtSchedule,
                        VaultUnlockGenerationStore(this@MainActivity).current()
                    )
                ) lockApp()
            }
        }
    }

    /** Restore the exact outstanding picker identity after Activity/process recreation. */
    private fun restoreExternalPickerSession() {
        vaultScreenOffGeneration = VaultScreenOffGenerationStore(this).read()
        externalPickerToken = externalPickerPreferences.getString("token", "").orEmpty()
        externalPickerKind = externalPickerPreferences.getString("kind", "").orEmpty()
        externalPickerLauncherId = externalPickerPreferences.getString("launcher_id", "").orEmpty()
        externalPickerStartedAtElapsedRealtime = externalPickerPreferences.getLong("started_at", 0L)
        externalPickerExpired = externalPickerPreferences.getBoolean("expired", false)
        externalPickerScreenOffGeneration = externalPickerPreferences.getInt("screen_off_generation", 0)
        externalPickerAppUnlockGenerationAtStart = externalPickerPreferences.getInt(
            "app_unlock_generation", VaultSessionSecurityPolicy.UNKNOWN_UNLOCK_GENERATION
        )
        externalPickerVaultUnlockGenerationAtStart = externalPickerPreferences.getInt(
            "vault_unlock_generation", VaultSessionSecurityPolicy.UNKNOWN_UNLOCK_GENERATION
        )
        externalPickerExpiryCause = externalPickerPreferences.getString("expiry_cause", null)
            ?.let { runCatching { PickerExpiryCause.valueOf(it) }.getOrNull() }
        if (externalPickerToken.isBlank() || externalPickerKind.isBlank() ||
            externalPickerLauncherId.isBlank() ||
            externalPickerLauncherId != VaultSessionSecurityPolicy.externalPickerLauncherId(externalPickerKind) ||
            externalPickerStartedAtElapsedRealtime <= 0L
        ) {
            clearExternalPickerSession()
            return
        }
        val now = SystemClock.elapsedRealtime()
        val screenOffWhilePickerWasOutstanding =
            externalPickerScreenOffGeneration != vaultScreenOffGeneration
        // The previous process died with this picker outstanding. A screen-off
        // in that gap was never observed (the receiver died with the process),
        // so fail closed: the restored selection is expired, never accepted.
        // Activity recreation inside a live process does not take this path.
        // Persisted so a later Activity recreation in this process (rotation)
        // cannot turn a reclaimable expired session into a permanently
        // stuck slot when its callback was lost with the old process.
        externalPickerRestoredAfterProcessDeathFlag = !externalPickerKnownToProcess ||
            externalPickerPreferences.getBoolean("restored_after_process_death", false)
        externalPickerKnownToProcess = true
        if (externalPickerRestoredAfterProcessDeathFlag ||
            screenOffWhilePickerWasOutstanding ||
            VaultSessionSecurityPolicy.hasPickerTimedOut(externalPickerStartedAtElapsedRealtime, now)
        ) {
            externalPickerExpired = true
            externalPickerInProgress = false
            if (externalPickerExpiryCause == null) {
                externalPickerExpiryCause = VaultSessionSecurityPolicy.pickerExpiryCause(
                    processDeath = externalPickerRestoredAfterProcessDeathFlag,
                    screenOff = screenOffWhilePickerWasOutstanding,
                    startedAtElapsedRealtime = externalPickerStartedAtElapsedRealtime,
                    nowElapsedRealtime = now
                )
            }
            persistExternalPickerSession()
        } else if (!externalPickerExpired) {
            externalPickerInProgress = true
            scheduleExternalPickerWatchdog(
                externalPickerToken, restoredPicker = true
            )
        }
    }

    /** Keep the active app session while one named Android system picker is open. */
    fun beginExternalPicker(pickerKind: String): String {
        require(pickerKind.isNotBlank())
        val launcherId = VaultSessionSecurityPolicy.externalPickerLauncherId(pickerKind)
            ?: throw IllegalArgumentException("Unknown Android picker launcher: $pickerKind")
        if (externalPickerToken.isNotBlank()) {
            val previousSessionExpired = externalPickerExpired ||
                externalPickerScreenOffGeneration != vaultScreenOffGeneration ||
                VaultSessionSecurityPolicy.hasPickerTimedOut(
                    externalPickerStartedAtElapsedRealtime,
                    SystemClock.elapsedRealtime()
                )
            check(!VaultSessionSecurityPolicy.shouldRejectNewExternalPicker(
                hasOutstandingPicker = true,
                previousSessionExpired = previousSessionExpired,
                previousSessionRestoredAfterProcessDeath = externalPickerRestoredAfterProcessDeathFlag
            )) {
                "The previous Android picker is still active. Its result must finish before another picker can open."
            }
            // Reclaim only an expired session restored after process death. In
            // the same process an expired slot stays owned until its callback
            // arrives, so the late callback cannot consume a new token.
            clearExternalPickerSession()
        }
        externalPickerInProgress = true
        externalPickerExpired = false
        externalPickerStartedAtElapsedRealtime = SystemClock.elapsedRealtime()
        externalPickerScreenOffGeneration = vaultScreenOffGeneration
        externalPickerKind = pickerKind
        externalPickerLauncherId = launcherId
        externalPickerToken = java.util.UUID.randomUUID().toString()
        externalPickerRestoredAfterProcessDeathFlag = false
        externalPickerKnownToProcess = true
        externalPickerAppUnlockGenerationAtStart = if (appUnlocked) {
            appUnlockGenerationState
        } else VaultSessionSecurityPolicy.UNKNOWN_UNLOCK_GENERATION
        externalPickerVaultUnlockGenerationAtStart =
            VaultUnlockGenerationStore(this).current()
        externalPickerExpiryCause = null
        val token = externalPickerToken
        persistExternalPickerSession()
        AppLockBackgroundState(this).clear()
        scheduleExternalPickerWatchdog(token)
        return token
    }

    /** Pass the exact launch identity to the caller for its eventual result callback. */
    fun launchExternalPickerSafelyWithToken(pickerKind: String, launch: (String) -> Unit): Exception? {
        // A previous picker may still own the single Activity result slot. Treat that
        // as a recoverable launch failure instead of letting a stale token crash UI.
        val token = try {
            beginExternalPicker(pickerKind)
        } catch (failure: Exception) {
            return failure
        }
        return try {
            launch(token)
            null
        } catch (failure: Exception) {
            // Do NOT clear the session here: the caller must persist its
            // outcome notice first, then commitFinishExternalPicker.
            failure
        }
    }

    /** The callback must present the persisted token and the picker kind that launched it. */
    fun currentExternalPickerToken(expectedPickerKind: String): String? =
        externalPickerToken.takeIf {
            it.isNotBlank() &&
                externalPickerKind == expectedPickerKind &&
                externalPickerLauncherId == VaultSessionSecurityPolicy.externalPickerLauncherId(expectedPickerKind)
        }

    /** A callback may consume state only when it presents the exact launch token and launcher identity. */
    fun isExternalPickerTokenCurrent(expectedPickerKind: String, expectedPickerToken: String?): Boolean =
        VaultSessionSecurityPolicy.matchesExternalPickerToken(
            storedToken = externalPickerToken,
            expectedToken = expectedPickerToken,
            storedPickerKind = externalPickerKind,
            expectedPickerKind = expectedPickerKind,
            storedLauncherId = externalPickerLauncherId,
            expectedLauncherId = VaultSessionSecurityPolicy.externalPickerLauncherId(expectedPickerKind)
        )

    /** True when this exact outstanding picker was restored after process death. */
    fun externalPickerRestoredAfterProcessDeath(
        expectedPickerKind: String,
        expectedPickerToken: String?
    ): Boolean = externalPickerRestoredAfterProcessDeathFlag &&
        isExternalPickerTokenCurrent(expectedPickerKind, expectedPickerToken)

    /**
     * Read expiry/cause/evidence WITHOUT clearing the session, so the
     * caller can persist its outcome notice before committing. Cause is
     * TIMEOUT only with token-bound started-at proof; unproven expiry
     * is UNKNOWN (neutral wording).
     */
    internal fun peekExternalPickerExpiry(
        expectedPickerKind: String,
        expectedPickerToken: String?
    ): ExternalPickerFinishResult {
        val tokenCurrent = VaultSessionSecurityPolicy.matchesExternalPickerToken(
            storedToken = externalPickerToken,
            expectedToken = expectedPickerToken,
            storedPickerKind = externalPickerKind,
            expectedPickerKind = expectedPickerKind,
            storedLauncherId = externalPickerLauncherId,
            expectedLauncherId = VaultSessionSecurityPolicy.externalPickerLauncherId(expectedPickerKind)
        )
        if (!tokenCurrent) {
            return ExternalPickerFinishResult(
                expired = true,
                cause = PickerExpiryCause.UNKNOWN,
                startedAtElapsedRealtime = 0L,
                screenOffGenerationAtStart = vaultScreenOffGeneration,
                appUnlockGenerationAtStart =
                    VaultSessionSecurityPolicy.UNKNOWN_UNLOCK_GENERATION,
                vaultUnlockGenerationAtStart =
                    VaultSessionSecurityPolicy.UNKNOWN_UNLOCK_GENERATION,
                tokenCurrent = false
            )
        }
        val now = SystemClock.elapsedRealtime()
        val expired = externalPickerStartedAtElapsedRealtime <= 0L ||
            externalPickerExpired ||
            VaultSessionSecurityPolicy.shouldRejectExternalPickerResult(
                startedAtElapsedRealtime = externalPickerStartedAtElapsedRealtime,
                nowElapsedRealtime = now,
                expiredByWatchdog = externalPickerExpired,
                screenOffGenerationAtStart = externalPickerScreenOffGeneration,
                currentScreenOffGeneration = vaultScreenOffGeneration
            )
        val cause = if (!expired) PickerExpiryCause.UNKNOWN else {
            externalPickerExpiryCause ?: VaultSessionSecurityPolicy.pickerExpiryCause(
                processDeath = externalPickerRestoredAfterProcessDeathFlag,
                screenOff = externalPickerScreenOffGeneration != vaultScreenOffGeneration,
                startedAtElapsedRealtime = externalPickerStartedAtElapsedRealtime,
                nowElapsedRealtime = now
            )
        }
        return ExternalPickerFinishResult(
            expired = expired,
            cause = cause,
            startedAtElapsedRealtime = externalPickerStartedAtElapsedRealtime,
            screenOffGenerationAtStart = externalPickerScreenOffGeneration,
            appUnlockGenerationAtStart = externalPickerAppUnlockGenerationAtStart,
            vaultUnlockGenerationAtStart = externalPickerVaultUnlockGenerationAtStart,
            tokenCurrent = true
        )
    }

    /** Clear the session only for its exact token, after notice persist. */
    fun commitFinishExternalPicker(
        expectedPickerKind: String,
        expectedPickerToken: String?
    ): Boolean {
        if (!VaultSessionSecurityPolicy.matchesExternalPickerToken(
                storedToken = externalPickerToken,
                expectedToken = expectedPickerToken,
                storedPickerKind = externalPickerKind,
                expectedPickerKind = expectedPickerKind,
                storedLauncherId = externalPickerLauncherId,
                expectedLauncherId = VaultSessionSecurityPolicy.externalPickerLauncherId(expectedPickerKind)
            )
        ) return false
        clearExternalPickerSession()
        AppLockBackgroundState(this).clear()
        return true
    }

    /**
     * Legacy one-step finish for cleanup paths with no outcome notice
     * to persist first. Report paths must peek, persist, then commit.
     * Returns true when the result must be rejected as expired/stale.
     */
    fun finishExternalPicker(expectedPickerKind: String, expectedPickerToken: String?): Boolean {
        val peek = peekExternalPickerExpiry(expectedPickerKind, expectedPickerToken)
        if (!peek.tokenCurrent) return true
        commitFinishExternalPicker(expectedPickerKind, expectedPickerToken)
        // The watchdog already enforced App Lock at the original expiry. A user may
        // have unlocked while Android kept the picker result pending; never re-lock
        // that fresh session when the stale callback finally arrives.
        return peek.expired
    }

}

@Composable
private fun AppLockGate(onUnlocked: () -> Unit) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val repository = remember(context) { AppLockRepository(context) }
    val activity = context as? FragmentActivity
    var configured by remember(repository) { mutableStateOf(repository.isConfigured()) }
    var recoveryMode by remember { mutableStateOf(false) }
    var password by remember { mutableStateOf("") }
    var confirmation by remember { mutableStateOf("") }
    var showAppPassword by remember { mutableStateOf(false) }
    var showConfirmationPassword by remember { mutableStateOf(false) }
    var recoveryInput by remember { mutableStateOf("") }
    var issuedRecoveryCode by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var biometricPromptStarted by remember { mutableStateOf(false) }
    val biometricEnabled = remember(repository) { repository.isBiometricEnabled() }
    val scope = rememberCoroutineScope()

    LaunchedEffect(configured, recoveryMode, biometricEnabled) {
        if (configured && biometricEnabled && activity != null && !recoveryMode && !biometricPromptStarted) {
            biometricPromptStarted = true
            val status = BiometricManager.from(context).canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_STRONG)
            if (status != BiometricManager.BIOMETRIC_SUCCESS) {
                error = "Fingerprint authentication is unavailable. Use your App Lock password."
            } else {
                val prompt = BiometricPrompt(activity, ContextCompat.getMainExecutor(context),
                    object : BiometricPrompt.AuthenticationCallback() {
                        override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                            onUnlocked()
                        }
                        override fun onAuthenticationError(code: Int, errString: CharSequence) {
                            error = errString.toString()
                        }
                    })
                val info = BiometricPrompt.PromptInfo.Builder()
                    .setTitle("Unlock Habib Storage")
                    .setSubtitle("Authenticate to enter the app. Private Vault still requires its own password.")
                    .setNegativeButtonText("Use App Password")
                    .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG)
                    .build()
                prompt.authenticate(info)
            }
        }
    }

    val selectedAccent = remember(context) { AppUserPreferences(context).getAccent() }
    LaunchedEffect(selectedAccent) { applyAccentPalette(selectedAccent) }
    HabibStorageTheme(selectedAccent) {
        Box(
            Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(Color(0xFF09295F), Color(0xFF03163B)))).padding(16.dp).imePadding().verticalScroll(rememberScrollState()),
            contentAlignment = Alignment.Center
        ) {
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(24.dp),
                colors = CardDefaults.cardColors(containerColor = Color.White)
            ) {
                Column(
                    Modifier.fillMaxWidth().padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Icon(Icons.Default.Lock, contentDescription = null, tint = Blue, modifier = Modifier.size(48.dp))
                    Spacer(Modifier.height(14.dp))
                    if (issuedRecoveryCode != null) {
                        Text("Save Your Recovery Code", color = Ink, fontSize = 22.sp, fontWeight = FontWeight.Bold)
                        Text(
                            "This code is shown only once. Keep it somewhere private and offline. It recovers App Lock only; it cannot unlock or recover your Private Vault.",
                            color = Muted, fontSize = 12.sp, textAlign = TextAlign.Center
                        )
                        Spacer(Modifier.height(16.dp))
                        Surface(color = Pale, shape = RoundedCornerShape(12.dp)) {
                            Text(
                                issuedRecoveryCode!!.chunked(4).joinToString(" "),
                                modifier = Modifier.fillMaxWidth().padding(14.dp),
                                color = Ink, fontSize = 13.sp, fontWeight = FontWeight.Bold,
                                fontFamily = FontFamily.Monospace, textAlign = TextAlign.Center
                            )
                        }
                        TextButton(onClick = {
                            clipboard.setText(AnnotatedString(issuedRecoveryCode!!))
                        }) { Text("Copy Recovery Code") }
                        Spacer(Modifier.height(16.dp))
                        Button(
                            onClick = {
                                issuedRecoveryCode = null
                                recoveryMode = false
                                configured = true
                                onUnlocked()
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) { Text("I've saved the recovery code — Continue") }
                    } else {
                        Text(
                            when {
                                recoveryMode -> "Recover App Lock"
                                configured -> "Unlock Habib Storage"
                                else -> "Set Up App Lock"
                            },
                            color = Ink, fontSize = 22.sp, fontWeight = FontWeight.Bold
                        )
                        Text(
                            when {
                                recoveryMode -> "Enter your recovery code and create a new App Lock password. This does not recover or change Private Vault passwords."
                                configured -> "Enter your App Lock password to continue."
                                else -> "Create a separate password to protect access to this app. Use at least 6 characters."
                            },
                            color = Muted, fontSize = 12.sp, textAlign = TextAlign.Center
                        )
                        Spacer(Modifier.height(18.dp))
                        if (recoveryMode) {
                            OutlinedTextField(
                                value = recoveryInput,
                                onValueChange = { recoveryInput = it.uppercase().filter { ch -> ch in "0123456789ABCDEF" }.take(64); error = null },
                                modifier = Modifier.fillMaxWidth(),
                                label = { Text("64-character recovery code") },
                                singleLine = true,
                                enabled = !busy
                            )
                        }
                        OutlinedTextField(
                            value = password,
                            onValueChange = { password = it; error = null },
                            modifier = Modifier.fillMaxWidth(),
                            label = {
                                Text(
                                    when {
                                        recoveryMode -> "New App Lock password"
                                        configured -> "App Lock password"
                                        else -> "Create password"
                                    }
                                )
                            },
                            singleLine = true,
                            visualTransformation = if (showAppPassword) VisualTransformation.None else PasswordVisualTransformation(),
                            trailingIcon = {
                                IconButton(onClick = { showAppPassword = !showAppPassword }) {
                                    Icon(if (showAppPassword) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                                        contentDescription = if (showAppPassword) "Hide password" else "Show password")
                                }
                            },
                            enabled = !busy
                        )
                        if (!configured || recoveryMode) {
                            Spacer(Modifier.height(10.dp))
                            OutlinedTextField(
                                value = confirmation,
                                onValueChange = { confirmation = it; error = null },
                                modifier = Modifier.fillMaxWidth(),
                                label = { Text("Confirm password") },
                                singleLine = true,
                                visualTransformation = if (showConfirmationPassword) VisualTransformation.None else PasswordVisualTransformation(),
                                trailingIcon = {
                                    IconButton(onClick = { showConfirmationPassword = !showConfirmationPassword }) {
                                        Icon(if (showConfirmationPassword) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                                            contentDescription = if (showConfirmationPassword) "Hide password" else "Show password")
                                    }
                                },
                                enabled = !busy
                            )
                        }
                        if (error != null) {
                            Spacer(Modifier.height(10.dp))
                            Text(error!!, color = MaterialTheme.colorScheme.error, fontSize = 12.sp)
                        }
                        Spacer(Modifier.height(18.dp))
                        Button(
                            onClick = {
                                if (busy) return@Button
                                busy = true
                                error = null
                                val entered = password
                                val repeated = confirmation
                                val recovery = recoveryInput
                                scope.launch {
                                    val result = withContext(kotlinx.coroutines.Dispatchers.IO) {
                                        runCatching {
                                            when {
                                                recoveryMode -> repository.recover(
                                                    recovery.toCharArray(),
                                                    entered.toCharArray(),
                                                    repeated.toCharArray()
                                                )
                                                configured -> {
                                                    if (repository.verify(entered.toCharArray())) "UNLOCKED" else null
                                                }
                                                else -> repository.setup(entered.toCharArray(), repeated.toCharArray())
                                            }
                                        }
                                    }
                                    busy = false
                                    password = ""
                                    confirmation = ""
                                    recoveryInput = ""
                                    result.onSuccess { value ->
                                        when {
                                            value == null -> error = if (repository.isTemporarilyLockedOut()) "Too many incorrect attempts. Try again in ${kotlin.math.ceil(repository.remainingLockoutMillis() / 1000.0).toInt()} seconds." else "Incorrect password. Try again."
                                            value == "UNLOCKED" -> onUnlocked()
                                            else -> {
                                                configured = true
                                                issuedRecoveryCode = value
                                            }
                                        }
                                    }.onFailure { failure ->
                                        error = failure.message ?: "Unable to recover or verify App Lock."
                                    }
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                            enabled = !busy &&
                                password.isNotEmpty() &&
                                confirmation.isNotEmpty().let { hasConfirmation -> (configured && !recoveryMode) || hasConfirmation } &&
                                (!recoveryMode || recoveryInput.length == 64)
                        ) {
                            if (busy) {
                                CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp, color = Color.White)
                            } else {
                                Text(
                                    when {
                                        recoveryMode -> "Recover App Lock"
                                        configured -> "Unlock"
                                        else -> "Create App Lock"
                                    }
                                )
                            }
                        }
                        if (configured && biometricEnabled && activity != null && !recoveryMode) {
                            TextButton(enabled = !busy, onClick = {
                                val status = BiometricManager.from(context).canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_STRONG)
                                if (status != BiometricManager.BIOMETRIC_SUCCESS) {
                                    error = "Fingerprint authentication is unavailable. Use your App Lock password."
                                } else {
                                    val prompt = BiometricPrompt(activity, ContextCompat.getMainExecutor(context),
                                        object : BiometricPrompt.AuthenticationCallback() {
                                            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                                                onUnlocked()
                                            }
                                            override fun onAuthenticationError(code: Int, errString: CharSequence) {
                                                error = errString.toString()
                                            }
                                        })
                                    val info = BiometricPrompt.PromptInfo.Builder()
                                        .setTitle("Unlock Habib Storage")
                                        .setSubtitle("Authenticate to enter the app. Private Vault still requires its own password.")
                                        .setNegativeButtonText("Use App Password")
                                        .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG)
                                        .build()
                                    prompt.authenticate(info)
                                }
                            }) { Text("Use Fingerprint") }
                        }
                        if (configured) {
                            TextButton(
                                onClick = {
                                    recoveryMode = !recoveryMode
                                    password = ""
                                    confirmation = ""
                                    recoveryInput = ""
                                    error = null
                                },
                                enabled = !busy
                            ) {
                                Text(if (recoveryMode) "Back to password unlock" else "Forgot App Lock password?")
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun HabibStorageApp(isAppLocked: Boolean = false, openUploadManagerOnStart: Boolean = false, onUploadManagerNotificationConsumed: () -> Unit = {}, onAppLockDisabled: () -> Unit = {}) {
    val initialPage = if (openUploadManagerOnStart) "Upload Manager" else "Home"
    val backStack = remember { mutableStateListOf(initialPage) }
    var page by remember { mutableStateOf(initialPage) }
    LaunchedEffect(openUploadManagerOnStart) {
        if (openUploadManagerOnStart) {
            backStack.clear()
            backStack.add("Upload Manager")
            page = "Upload Manager"
            onUploadManagerNotificationConsumed()
        }
    }
    var galleryInitialTab by rememberSaveable { mutableStateOf("Photos") }
    // Gallery-origin account scope is process-local, not saveable. A fresh process
    // must always reopen the ordinary Upload Manager with all connected accounts.
    val uploadTargetSession = remember { TelegramCloudUploadTargetSession() }
    val uploadTargetAccountId = uploadTargetSession.accountId
    var uploadPickerTab by remember { mutableStateOf("Photos") }
    var tab by remember { mutableIntStateOf(0) }
    var pendingUploadUris by remember { mutableStateOf(emptyList<Uri>()) }
    val activityContext = LocalContext.current
    val uploadQueuePreferences = remember(activityContext) {
        activityContext.getSharedPreferences("upload_manager_queue", Context.MODE_PRIVATE)
    }
    var retainedUploadUris by remember(uploadQueuePreferences) {
        mutableStateOf(
            uploadQueuePreferences.getStringSet("selected_uris", emptySet())
                .orEmpty()
                .mapNotNull { value -> runCatching { Uri.parse(value) }.getOrNull() }
        )
    }
    var uploadInProgress by remember { mutableStateOf(false) }
    var showUploadNavigationWarning by remember { mutableStateOf(false) }
    val appPreferences = remember(activityContext) { AppUserPreferences(activityContext) }
    var selectedAccent by remember(appPreferences) { mutableStateOf(appPreferences.getAccent()) }
    var homeTitle by remember(appPreferences) { mutableStateOf(appPreferences.getHomeTitle()) }
    // Keep the last Home storage snapshot while HomeScreen is temporarily disposed during navigation.
    var retainedHomePhoneStorage by remember { mutableStateOf<DeviceStorageOverview?>(null) }
    var showHomeTitleDialog by remember { mutableStateOf(false) }
    var homeTitleDraft by remember { mutableStateOf(homeTitle) }
    var homeTitleError by remember { mutableStateOf<String?>(null) }
    val openHomeTitleEditor: () -> Unit = {
        homeTitleDraft = homeTitle
        homeTitleError = null
        showHomeTitleDialog = true
    }
    var homeHeaderImageVersion by remember(appPreferences) {
        mutableIntStateOf(appPreferences.getHomeHeaderImageVersion())
    }
    var pendingHomeHeaderImageUri by remember { mutableStateOf<Uri?>(null) }
    var homeHeaderImageError by remember { mutableStateOf<String?>(null) }
    val homeHeaderImageScope = rememberCoroutineScope()
    val homeHeaderImagePicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        if (uri != null) {
            pendingHomeHeaderImageUri = uri
            homeHeaderImageError = null
        }
    }
    val chooseHomeHeaderImage: () -> Unit = {
        homeHeaderImagePicker.launch(
            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
        )
    }
    val removeHomeHeaderImage: () -> Unit = {
        runCatching { HomeHeaderImageStore.remove(activityContext) }
            .onSuccess {
                homeHeaderImageVersion = appPreferences.setHomeHeaderImagePresent(false)
                homeHeaderImageError = null
            }
            .onFailure { homeHeaderImageError = "Could not remove the Home header image." }
    }
    LaunchedEffect(selectedAccent) {
        applyAccentPalette(selectedAccent)
        appPreferences.setAccent(selectedAccent)
    }
    val navigateToTab: (String) -> Unit = { destination ->
        if (UploadNavigationPolicy.shouldShowNavigationWarning(uploadInProgress)) {
            // Keep Upload Manager composed until its current file is safely finished.
            showUploadNavigationWarning = true
        } else {
            // Leaving a Gallery-launched Upload Manager clears its account-only route.
            uploadTargetSession.onNavigate(destination)
            uploadPickerTab = "Photos"
            // Bottom tabs are roots, not a history stack. Repeated taps never add entries.
            backStack.clear()
            backStack.add(destination)
            page = destination
            if (destination == "Gallery") galleryInitialTab = "Photos"
            tab = when (destination) {
                "Home" -> 0
                "Gallery" -> 1
                "Folders" -> 2
                "Backup" -> 3
                "Settings" -> 4
                else -> tab
            }
        }
    }
    val navigateTo: (String) -> Unit = { destination ->
        if (destination != "Upload Manager") {
            uploadTargetSession.onNavigate(destination)
            uploadPickerTab = "Photos"
        }
        if (destination == "Home") {
            // Home is the navigation root: discard visited-page history so Back exits the app.
            backStack.clear()
            backStack.add("Home")
            page = "Home"
            tab = 0
        } else if (destination != page) {
            backStack.add(destination)
            page = destination
            tab = when (destination) {
                "Gallery" -> 1
                "Folders" -> 2
                "Backup" -> 3
                "Settings" -> 4
                else -> tab
            }
        }
    }
    // Both entry points into Cloud Gallery share one account/category routing callback.
    val onCloudGalleryAddMedia = telegramCloudGalleryCreateAddMediaHandler(
        selectTargetAccount = uploadTargetSession::select,
        setPickerTab = { uploadPickerTab = it },
        navigateTo = navigateTo
    )
    HabibStorageTheme(selectedAccent) {
        BackHandler {
            if (UploadNavigationPolicy.shouldShowNavigationWarning(uploadInProgress)) {
                showUploadNavigationWarning = true
            } else if (backStack.size > 1) {
                backStack.removeAt(backStack.lastIndex)
                val destination = backStack.last()
                uploadTargetSession.onNavigate(destination)
                if (destination != "Upload Manager") uploadPickerTab = "Photos"
                page = destination
                tab = when (page) {
                    "Home" -> 0
                    "Gallery" -> 1
                    "Folders" -> 2
                    "Backup" -> 3
                    "Settings" -> 4
                    else -> tab
                }
            } else {
                // Only Back from the root Home screen exits the app.
                (activityContext as? ComponentActivity)?.finish()
            }
        }
        if (showUploadNavigationWarning) {
            AlertDialog(
                onDismissRequest = { showUploadNavigationWarning = false },
                title = { Text("Upload is in progress") },
                text = { Text("Stay in Upload Manager until the current file finishes, or use the Upload Manager Back confirmation to stop safely and keep the remaining selected files.") },
                confirmButton = {
                    TextButton(onClick = { showUploadNavigationWarning = false }) { Text("Stay") }
                }
            )
        }
        pendingHomeHeaderImageUri?.let { selectedUri ->
            HomeHeaderCropDialog(
                uri = selectedUri,
                errorMessage = homeHeaderImageError,
                onCancel = {
                    pendingHomeHeaderImageUri = null
                    homeHeaderImageError = null
                },
                onSave = { crop ->
                    homeHeaderImageScope.launch {
                        runCatching {
                            withContext(Dispatchers.IO) {
                                HomeHeaderImageStore.saveCropped(activityContext, selectedUri, crop)
                            }
                        }.onSuccess {
                            homeHeaderImageVersion = appPreferences.setHomeHeaderImagePresent(true)
                            pendingHomeHeaderImageUri = null
                            homeHeaderImageError = null
                        }.onFailure {
                            homeHeaderImageError = "Could not save this photo. Choose another image or try again."
                        }
                    }
                }
            )
        }
        Scaffold(
            containerColor = MaterialTheme.colorScheme.background,
            bottomBar = {
                // Private Vault is a secure full-screen area. Do not expose the
                // app-wide navigation while the user is inside the Vault.
                if (page != "Private Vault") {
                    NavigationBar(containerColor = Color(0xFF0A1F44), tonalElevation = 0.dp) {
                        val names = listOf("Home", "Gallery", "Folders", "Backup", "Settings")
                        val icons = listOf(Icons.Default.Home, Icons.Default.Photo, Icons.Default.Folder, Icons.Default.CloudUpload, Icons.Default.Settings)
                        names.forEachIndexed { i, name ->
                            NavigationBarItem(
                                selected = if (i == 0) page == "Home" else tab == i,
                                onClick = { navigateToTab(name) },
                                icon = { Icon(icons[i], contentDescription = name) },
                                label = { Text(name, fontSize = 11.sp, fontWeight = FontWeight.SemiBold) },
                                colors = NavigationBarItemDefaults.colors(
                                    selectedIconColor = Color(0xFF22D3EE),
                                    selectedTextColor = Color(0xFF22D3EE),
                                    indicatorColor = Color(0xFF22D3EE).copy(alpha = 0.18f),
                                    unselectedIconColor = Color(0xFF94A3B8),
                                    unselectedTextColor = Color(0xFFCBD5E1)
                                )
                            )
                        }
                    }
                }
            },
            floatingActionButton = {
                if (page == "Home" || page == "Gallery" || page == "Folders") {
                    FloatingActionButton(onClick = { navigateTo(if (page == "Home") "Upload Gallery" else "Upload Manager") }, shape = RoundedCornerShape(18.dp), containerColor = Blue, contentColor = Color.White, elevation = FloatingActionButtonDefaults.elevation(defaultElevation = 8.dp, pressedElevation = 10.dp)) {
                        Icon(Icons.Default.Add, contentDescription = "Upload")
                    }
                }
            }
        ) { padding ->
            Box(Modifier.fillMaxSize().padding(padding)) {
                when {
                    page == "Home" -> HomeScreen(
                        phoneStorage = retainedHomePhoneStorage,
                        onPhoneStorageChanged = { retainedHomePhoneStorage = it },
                        homeHeaderImageVersion = homeHeaderImageVersion,
                        hasHomeHeaderImage = appPreferences.hasHomeHeaderImage(),
                        onChooseHeaderImage = chooseHomeHeaderImage,
                        onRemoveHeaderImage = removeHomeHeaderImage,
                        homeTitle = homeTitle,
                        onEditHomeTitle = openHomeTitleEditor
                    ) { destination ->
                        when {
                            destination.startsWith("Gallery:") -> {
                                galleryInitialTab = destination.substringAfter("Gallery:")
                                navigateTo("Gallery")
                            }
                            destination == "Gallery" -> {
                                galleryInitialTab = "Photos"
                                navigateTo("Gallery")
                            }
                            else -> navigateTo(destination)
                        }
                    }
                    page == "Upload Gallery" -> GalleryScreen(
                        startInSelectionMode = true,
                        isAppLocked = isAppLocked,
                        onUploadSelected = { uris ->
                            pendingUploadUris = uris
                            navigateTo("Upload Manager")
                        }
                    )
                    page == "Gallery" -> GalleryScreen(
                        initialTab = galleryInitialTab,
                        isAppLocked = isAppLocked,
                        onUploadSelected = { uris ->
                            pendingUploadUris = uris
                            navigateTo("Upload Manager")
                        }
                    )
                    page == "Documents" -> DocumentsScreen()
                    page == "Folders" -> FoldersScreen(
                        isAppLocked = isAppLocked,
                        onUploadSelected = { uris ->
                            pendingUploadUris = uris
                            navigateTo("Upload Manager")
                        }
                    )
                    page == "Backup" -> BackupScreen { navigateTo(it) }
                    page == "Settings" -> SettingsScreen { navigateTo(it) }
                    page == "Storage Management" -> StorageManagementScreen()
                    page == "Notifications" -> NotificationsSettingsScreen()
                    page == "Appearance" -> AppearanceSettingsScreen(
                        selectedAccent = selectedAccent,
                        onAccentChange = { selectedAccent = it },
                        hasHomeHeaderImage = appPreferences.hasHomeHeaderImage(),
                        homeHeaderImageVersion = homeHeaderImageVersion,
                        onChooseHomeHeaderImage = chooseHomeHeaderImage,
                        onRemoveHomeHeaderImage = removeHomeHeaderImage,
                        imageError = homeHeaderImageError,
                        homeTitle = homeTitle,
                        onEditHomeTitle = openHomeTitleEditor
                    )
                    page == "Installed App Backup" -> InstalledAppBackupScreen()
                    page == "Security & Privacy" -> SecuritySettingsScreen(onAppLockDisabled)
                    page == "Cloud Accounts" -> CloudAccountsScreen(onOpenTelegram = { accountId -> navigateTo("Telegram Account:$accountId") })
                    page.startsWith("Telegram Account:") -> TelegramAccountScreen(
                        accountId = page.substringAfter("Telegram Account:"),
                        onBack = {
                            if (backStack.size > 1) {
                                backStack.removeAt(backStack.lastIndex)
                                page = backStack.last()
                            } else navigateTo("Cloud Accounts")
                        },
                        onOpenCloudGallery = {
                            navigateTo("Telegram Cloud Gallery:" + page.substringAfter("Telegram Account:"))
                        }
                    )
                    page.startsWith("Telegram Cloud Gallery:") -> TelegramCloudGalleryScreen(
                        accountId = page.substringAfter("Telegram Cloud Gallery:"),
                        screenOffSignal = { (activityContext as? MainActivity)?.vaultScreenOffSignal ?: 0 },
                        onBack = {
                            if (backStack.size > 1) {
                                backStack.removeAt(backStack.lastIndex)
                                page = backStack.last()
                            } else navigateTo("Cloud Accounts")
                        },
                        onAddMedia = onCloudGalleryAddMedia
                    )
                    page == "Cloud Download Location" -> CloudDownloadLocationScreen()
                    page == "Upload Manager" -> TelegramCloudUploadScreen(
                        initialFileUris = if (uploadTargetAccountId != null) pendingUploadUris else pendingUploadUris + retainedUploadUris,
                        lockedAccountId = uploadTargetAccountId,
                        initialPickerTab = uploadPickerTab,
                        openPickerOnStart = uploadTargetAccountId != null,
                        onInitialFilesConsumed = { pendingUploadUris = emptyList() },
                        onPendingFilesChanged = { uris ->
                            retainedUploadUris = uris.distinct()
                            uploadQueuePreferences.edit()
                                .putStringSet("selected_uris", retainedUploadUris.map { it.toString() }.toSet())
                                .apply()
                        },
                        onUploadStateChanged = { uploadInProgress = it },
                        onBack = {
                            uploadTargetSession.clear()
                            uploadPickerTab = "Photos"
                            if (backStack.size > 1) {
                                backStack.removeAt(backStack.lastIndex)
                                page = backStack.last()
                            } else (activityContext as? ComponentActivity)?.finish()
                        }
                    )
                    page == "Private Vault" -> VaultScreen(onAddMedia = onCloudGalleryAddMedia)
                    else -> HomeScreen(
                        phoneStorage = retainedHomePhoneStorage,
                        onPhoneStorageChanged = { retainedHomePhoneStorage = it },
                        homeHeaderImageVersion = homeHeaderImageVersion,
                        hasHomeHeaderImage = appPreferences.hasHomeHeaderImage(),
                        onChooseHeaderImage = chooseHomeHeaderImage,
                        onRemoveHeaderImage = removeHomeHeaderImage,
                        homeTitle = homeTitle,
                        onEditHomeTitle = openHomeTitleEditor
                    ) { navigateTo(it) }
                }
            }
        }
    }
    if (showHomeTitleDialog) {
        HomeTitleEditorDialog(
            title = homeTitleDraft,
            error = homeTitleError,
            onTitleChange = {
                homeTitleDraft = it
                homeTitleError = null
            },
            onDismiss = { showHomeTitleDialog = false },
            onSave = {
                val validationError = HomeTitlePolicy.validationError(homeTitleDraft)
                if (validationError == null) {
                    val normalized = homeTitleDraft.trim()
                    runCatching { appPreferences.setHomeTitle(normalized) }
                        .onSuccess {
                            homeTitle = normalized
                            showHomeTitleDialog = false
                            homeTitleError = null
                        }
                        .onFailure { homeTitleError = "Could not save your Home title. Please try again." }
                } else {
                    homeTitleError = validationError
                }
            },
            onReset = {
                runCatching { appPreferences.resetHomeTitle() }
                    .onSuccess {
                        homeTitle = AppUserPreferences.DEFAULT_HOME_TITLE
                        homeTitleDraft = homeTitle
                        homeTitleError = null
                        showHomeTitleDialog = false
                    }
                    .onFailure { homeTitleError = "Could not reset your Home title. Please try again." }
            }
        )
    }

}

@Composable
private fun HomeScreen(
    phoneStorage: DeviceStorageOverview?,
    onPhoneStorageChanged: (DeviceStorageOverview) -> Unit,
    homeHeaderImageVersion: Int,
    hasHomeHeaderImage: Boolean,
    onChooseHeaderImage: () -> Unit,
    onRemoveHeaderImage: () -> Unit,
    homeTitle: String,
    onEditHomeTitle: () -> Unit,
    navigate: (String) -> Unit
) {
    var showHeaderImageOptions by remember { mutableStateOf(false) }
    val context = LocalContext.current
    val accountRepository = remember(context) { SharedPreferencesCloudAccountRepository(context) }
    val backupSettingsRepository = remember(context) { BackupSettingsRepository(context) }
    val backupDestinationRepository = remember(context) { BackupDestinationRepository(context) }
    var accounts by remember { mutableStateOf(emptyList<CloudAccount>()) }
    var backupStatus by remember { mutableStateOf("Checking backup settings…") }
    var vaultStatus by remember { mutableStateOf("Checking Vault…") }

    LaunchedEffect(context) {
        val snapshot = withContext(kotlinx.coroutines.Dispatchers.IO) {
            val currentAccounts = accountRepository.getAccounts()
            val settings = backupSettingsRepository.getSettings()
            val selectedIds = backupDestinationRepository.getSelectedAccountIds()
            val supportedSelectedIds = selectedIds.intersect(
                supportedAutomaticBackupAccounts(currentAccounts).map { it.id }.toSet()
            )
            val selectedConnected = supportedAutomaticBackupAccounts(currentAccounts).filter {
                it.id in supportedSelectedIds && it.enabled && it.connectionState == CloudConnectionState.CONNECTED
            }
            val status = when {
                !settings.automaticBackupEnabled -> "Manual backup only"
                supportedSelectedIds.isEmpty() -> "Select Telegram backup destination"
                selectedConnected.isEmpty() -> "Connect Telegram backup destination"
                !VaultCloudBackupCredentialStore(context).hasCredential() -> "Unlock Vault to enable"
                else -> "Automatic backup enabled"
            }
            val vaultReady = AndroidVaultImportServiceFactory(context).hasVault()
            val deviceStorage = queryPhoneStorageOverview(context)
            Triple(currentAccounts, status to vaultReady, deviceStorage)
        }
        accounts = snapshot.first
        backupStatus = snapshot.second.first
        vaultStatus = if (snapshot.second.second) "Vault ready" else "Create Vault"
        onPhoneStorageChanged(snapshot.third)
    }

    val pageBackground = Color(0xFFDCE7F5)
    val borderColor = Color(0xFFC7D8F0)
    val secondaryLine = Color(0xFFE8EEF7)
    val cyanAccent = Color(0xFF22C3EE)
    val greenAccent = Color(0xFF22C55E)
    val darkNavy = Color(DeepBlue.red * 0.30f, DeepBlue.green * 0.30f, DeepBlue.blue * 0.30f)
    val headerBright = Color(
        Blue.red + (1f - Blue.red) * 0.12f,
        Blue.green + (1f - Blue.green) * 0.12f,
        Blue.blue + (1f - Blue.blue) * 0.12f
    )
    val progressBrush = Brush.horizontalGradient(listOf(Blue, cyanAccent))

    Column(Modifier.fillMaxSize().background(pageBackground).verticalScroll(rememberScrollState())) {
        Box(
            Modifier.fillMaxWidth()
                .clip(RoundedCornerShape(bottomStart = 28.dp, bottomEnd = 28.dp))
                .background(Brush.verticalGradient(listOf(darkNavy, DeepBlue, headerBright)))
                .padding(start = 20.dp, end = 20.dp, top = 10.dp, bottom = 24.dp)
        ) {
            Box(Modifier.matchParentSize()) {
                Box(Modifier.align(Alignment.TopEnd).offset(x = 46.dp, y = 8.dp).size(176.dp).clip(CircleShape).background(Color.White.copy(alpha = 0.055f)))
                Box(Modifier.align(Alignment.BottomEnd).offset(x = 12.dp, y = 50.dp).size(112.dp).clip(CircleShape).background(cyanAccent.copy(alpha = 0.10f)))
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                val headerImageFile = remember(homeHeaderImageVersion, hasHomeHeaderImage) {
                    if (hasHomeHeaderImage) HomeHeaderImageStore.existingFile(context) else null
                }
                Box(
                    Modifier.size(48.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(Color.White)
                        .clickable { if (hasHomeHeaderImage) showHeaderImageOptions = true else onChooseHeaderImage() },
                    contentAlignment = Alignment.Center
                ) {
                    if (headerImageFile != null) {
                        AsyncImage(
                            model = coil.request.ImageRequest.Builder(context)
                                .data(headerImageFile)
                                .memoryCacheKey("home-header-image-$homeHeaderImageVersion")
                                .diskCacheKey("home-header-image-$homeHeaderImageVersion")
                                .crossfade(false)
                                .build(),
                            contentDescription = "Change Home header image",
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize()
                        )
                    } else {
                        Icon(Icons.Default.Cloud, contentDescription = "Choose Home header image", tint = Blue, modifier = Modifier.size(25.dp))
                    }
                }
                Spacer(Modifier.width(13.dp))
                Column(
                    Modifier.weight(1f).pointerInput(homeTitle) {
                        detectTapGestures(onLongPress = { onEditHomeTitle() })
                    }
                ) {
                    Text(homeTitle, color = Color.White, fontSize = 24.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text("Your Data, Always Safe", color = Color.White.copy(alpha = 0.85f), fontSize = 13.sp)
                }
            }
        }

        Card(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp).offset(y = (-12).dp),
            shape = RoundedCornerShape(24.dp),
            colors = CardDefaults.cardColors(containerColor = Color(0xFFF7FAFF)),
            border = androidx.compose.foundation.BorderStroke(1.dp, borderColor),
            elevation = CardDefaults.cardElevation(defaultElevation = 5.dp)
        ) {
            Column(Modifier.fillMaxWidth().padding(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(32.dp).clip(RoundedCornerShape(11.dp)).background(Pale), contentAlignment = Alignment.Center) {
                        Icon(Icons.Default.Smartphone, null, tint = Blue, modifier = Modifier.size(23.dp))
                    }
                    Spacer(Modifier.width(10.dp))
                    Text("Phone Storage", color = Ink, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                    Spacer(Modifier.weight(1f))
                    Row(Modifier.clip(CircleShape).background(Pale).padding(horizontal = 8.dp, vertical = 5.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.VerifiedUser, null, tint = Blue, modifier = Modifier.size(14.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("On Device", color = Blue, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                    }
                }

                val storage = phoneStorage
                if (storage == null) {
                    Spacer(Modifier.height(16.dp))
                    Text("Checking phone storage…", color = Muted, fontSize = 13.sp)
                } else {
                    val total = storage.totalBytes.coerceAtLeast(0L)
                    val used = storage.usedBytes.coerceAtLeast(0L)
                    val progress = if (total > 0L) (used.toDouble() / total.toDouble()).toFloat().coerceIn(0f, 1f) else 0f
                    val percent = if (total > 0L) ((used.toDouble() / total.toDouble()) * 100.0).toInt().coerceIn(0, 100) else 0
                    BoxWithConstraints(Modifier.fillMaxWidth().padding(top = 8.dp)) {
                        val stackRing = maxWidth < 280.dp
                        @Composable
                        fun StorageSummary() {
                            Column(Modifier.fillMaxWidth()) {
                                Text(formatFileSize(storage.usedBytes), color = Ink, fontSize = 26.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text("used of " + formatFileSize(storage.totalBytes), color = Muted, fontSize = 13.sp)
                                Spacer(Modifier.height(6.dp))
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Box(Modifier.size(8.dp).clip(CircleShape).background(greenAccent))
                                    Spacer(Modifier.width(6.dp))
                                    Icon(Icons.Default.Check, null, tint = greenAccent, modifier = Modifier.size(14.dp))
                                    Spacer(Modifier.width(3.dp))
                                    Text(formatFileSize(storage.freeBytes) + " available", color = Ink, fontSize = 13.sp)
                                }
                                Spacer(Modifier.height(8.dp))
                                Box(Modifier.fillMaxWidth().height(8.dp).clip(CircleShape).background(Pale)) {
                                    Box(Modifier.fillMaxWidth(progress).fillMaxHeight().clip(CircleShape).background(progressBrush))
                                }
                            }
                        }
                        @Composable
                        fun StorageRing() {
                            Box(Modifier.size(84.dp), contentAlignment = Alignment.Center) {
                                Canvas(Modifier.fillMaxSize()) {
                                    val stroke = 10.dp.toPx()
                                    drawArc(color = Color(0xFFE8F1FE), startAngle = -90f, sweepAngle = 360f, useCenter = false,
                                        style = androidx.compose.ui.graphics.drawscope.Stroke(width = stroke, cap = androidx.compose.ui.graphics.StrokeCap.Round))
                                    if (progress > 0f) {
                                        drawArc(brush = Brush.sweepGradient(listOf(Blue, cyanAccent, Blue)), startAngle = -90f, sweepAngle = 360f * progress, useCenter = false,
                                            style = androidx.compose.ui.graphics.drawscope.Stroke(width = stroke, cap = androidx.compose.ui.graphics.StrokeCap.Round))
                                    }
                                }
                                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                    Text("$percent%", color = Ink, fontSize = 20.sp, fontWeight = FontWeight.Bold)
                                    Text("Used", color = Muted, fontSize = 12.sp)
                                }
                            }
                        }
                        if (stackRing) {
                            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                                StorageSummary()
                                Spacer(Modifier.height(10.dp))
                                StorageRing()
                            }
                        } else {
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Box(Modifier.weight(1f)) { StorageSummary() }
                                Spacer(Modifier.width(12.dp))
                                StorageRing()
                            }
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    Box(Modifier.fillMaxWidth().height(1.dp).background(secondaryLine))
                    Spacer(Modifier.height(8.dp))
                    Text("Media on this phone", color = Ink, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                    Spacer(Modifier.height(2.dp))
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    StorageCategoryRow("Photos", storage.photoBytes, Icons.Default.Photo, Color(0xFF2F7CF6), Color(0xFFE3EEFF)) { navigate("Gallery:Photos") }
                    StorageCategoryRow("Videos", storage.videoBytes, Icons.Default.PlayCircle, Color(0xFFF43F5E), Color(0xFFFFE7EC)) { navigate("Gallery:Videos") }
                    StorageCategoryRow("Audio", storage.audioBytes, Icons.Default.MusicNote, Color(0xFF8B5CF6), Color(0xFFEFE7FF)) { navigate("Gallery:Audio") }
                    StorageCategoryRow("Documents", storage.documentBytes, Icons.Default.Description, Color(0xFFF59E0B), Color(0xFFFFF3D6)) { navigate("Documents") }
                    }
                    if (!storage.hasFullMediaAccess) {
                        Spacer(Modifier.height(5.dp))
                        Text("Media totals may be incomplete. Allow full access in Gallery.", color = Muted, fontSize = 11.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                }

                Spacer(Modifier.height(10.dp))
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("Device figures exclude cloud storage.", color = Muted, fontSize = 11.sp, modifier = Modifier.weight(1f))
                    Icon(Icons.Default.CloudUpload, null, tint = Muted, modifier = Modifier.size(18.dp))
                }
                Spacer(Modifier.height(8.dp))
                Box(
                    Modifier.fillMaxWidth().heightIn(min = 40.dp).clip(CircleShape)
                        .background(Brush.horizontalGradient(listOf(headerBright, DeepBlue)))
                        .clickable { navigate("Cloud Accounts") }.padding(horizontal = 14.dp, vertical = 8.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text("Manage Accounts", color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                    Box(Modifier.align(Alignment.CenterEnd).size(32.dp).clip(CircleShape).background(Color.White.copy(alpha = 0.20f)), contentAlignment = Alignment.Center) {
                        Icon(Icons.Default.ArrowForward, null, tint = Color.White, modifier = Modifier.size(18.dp))
                    }
                }
            }
        }

        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
            Spacer(Modifier.height(10.dp))
            val shortcuts = listOf(
                Triple("Gallery", "Browse device media", Icons.Default.Photo),
                Triple("Folders", "Browse local files", Icons.Default.Folder),
                Triple("Backup", backupStatus, Icons.Default.VerifiedUser),
                Triple("Private Vault", vaultStatus, Icons.Default.Lock)
            )
            shortcuts.chunked(2).forEach { pair ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    pair.forEach { item ->
                        val iconBackground = when (item.first) {
                            "Gallery" -> Color(0xFFE3EEFF)
                            "Folders" -> Color(0xFFE0F2FE)
                            "Backup" -> Color(0xFFE6F7EE)
                            else -> Color(0xFFFFF1E0)
                        }
                        val iconTint = when (item.first) {
                            "Gallery" -> Blue
                            "Folders" -> Color(0xFF0284C7)
                            "Backup" -> Color(0xFF16A34A)
                            else -> Color(0xFFF97316)
                        }
                        Card(
                            Modifier.weight(1f).heightIn(min = 76.dp).clickable { navigate(item.first) },
                            shape = RoundedCornerShape(22.dp), colors = CardDefaults.cardColors(containerColor = Color(0xFFF7FAFF)),
                            border = androidx.compose.foundation.BorderStroke(1.dp, borderColor),
                            elevation = CardDefaults.cardElevation(defaultElevation = 3.dp)
                        ) {
                            Column(Modifier.fillMaxWidth().padding(10.dp), horizontalAlignment = Alignment.Start) {
                                Box(Modifier.size(38.dp).clip(RoundedCornerShape(12.dp)).background(iconBackground), contentAlignment = Alignment.Center) {
                                    Icon(item.third, null, tint = iconTint, modifier = Modifier.size(22.dp))
                                }
                                Spacer(Modifier.height(8.dp))
                                Text(item.first, color = Ink, fontWeight = FontWeight.Bold, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(item.second, color = Muted, fontSize = 12.sp, maxLines = 3, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                }
                Spacer(Modifier.height(14.dp))
            }

            Card(
                Modifier.fillMaxWidth(), shape = RoundedCornerShape(22.dp),
                colors = CardDefaults.cardColors(containerColor = Color(0xFFF7FAFF)),
                border = androidx.compose.foundation.BorderStroke(1.dp, borderColor),
                elevation = CardDefaults.cardElevation(defaultElevation = 3.dp)
            ) {
                Column(Modifier.fillMaxWidth().padding(16.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text("Cloud Accounts", color = Ink, fontWeight = FontWeight.Bold, fontSize = 17.sp)
                        TextButton(onClick = { navigate("Cloud Accounts") }) { Text("Manage", color = Blue, fontSize = 12.sp) }
                    }
                    if (accounts.isEmpty()) {
                        Text("No accounts added yet", color = Muted, fontSize = 13.sp)
                    } else {
                        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                            accounts.forEach { account ->
                                val brand = when (account.provider) {
                                    CloudProvider.TELEGRAM -> "telegram"
                                    CloudProvider.GOOGLE_DRIVE -> "drive"
                                    CloudProvider.DROPBOX -> "dropbox"
                                    CloudProvider.ONE_DRIVE -> "onedrive"
                                }
                                Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.width(84.dp)) {
                                    BrandIcon(brand, Modifier.size(36.dp))
                                    Spacer(Modifier.height(6.dp))
                                    Text(account.displayName, fontSize = 11.sp, color = Ink, textAlign = TextAlign.Center, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                    Text(
                                        when (account.connectionState) {
                                            CloudConnectionState.CONNECTED -> "Connected"
                                            CloudConnectionState.NEEDS_REAUTHENTICATION -> "Sign-in needed"
                                            CloudConnectionState.ERROR -> "Error"
                                            CloudConnectionState.DISCONNECTED -> "Not connected"
                                        },
                                        fontSize = 10.sp, color = if (account.connectionState == CloudConnectionState.CONNECTED) Green else Muted,
                                        textAlign = TextAlign.Center, maxLines = 2, overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
        }
    }
    if (showHeaderImageOptions) {
        AlertDialog(
            onDismissRequest = { showHeaderImageOptions = false },
            title = { Text("Home header image") },
            text = { Text("Change the photo, or remove it to bring back the default cloud icon.") },
            confirmButton = {
                TextButton(onClick = {
                    showHeaderImageOptions = false
                    onChooseHeaderImage()
                }) { Text("Change photo") }
            },
            dismissButton = {
                Row {
                    TextButton(onClick = {
                        showHeaderImageOptions = false
                        onRemoveHeaderImage()
                    }) { Text("Remove photo") }
                    TextButton(onClick = { showHeaderImageOptions = false }) { Text("Cancel") }
                }
            }
        )
    }
}

@Composable
private fun StorageCategoryRow(label: String, bytes: Long, icon: ImageVector, accentColor: Color, iconBackground: Color, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().height(38.dp).clickable(onClick = onClick), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(32.dp).clip(RoundedCornerShape(10.dp)).background(iconBackground), contentAlignment = Alignment.Center) {
            Icon(icon, contentDescription = null, tint = accentColor, modifier = Modifier.size(22.dp))
        }
        Spacer(Modifier.width(10.dp))
        Text(label, color = Ink, fontSize = 15.sp, modifier = Modifier.weight(1f))
        Text(formatFileSize(bytes), color = Ink, fontSize = 15.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.End)
    }
}

@Composable
private fun PageHeader(title: String, subtitle: String) {
    Column(Modifier.fillMaxWidth().background(Color.White).padding(horizontal = 20.dp, vertical = 18.dp)) {
        Text(title, fontSize = 24.sp, fontWeight = FontWeight.Bold, color = Ink)
        Text(subtitle, color = Muted, fontSize = 12.sp)
    }
}

@Composable
private fun GalleryScreen(
    initialTab: String = "Photos",
    startInSelectionMode: Boolean = false,
    isAppLocked: Boolean = false,
    onUploadSelected: ((List<Uri>) -> Unit)? = null
) = DeviceGalleryScreen(
    initialTab = initialTab,
    startInSelectionMode = startInSelectionMode,
    isAppLocked = isAppLocked,
    onUploadSelected = onUploadSelected
)

@Composable
private fun FoldersScreen(
    isAppLocked: Boolean = false,
    onUploadSelected: ((List<Uri>) -> Unit)? = null
) {
    var showManualFolders by remember { mutableStateOf(false) }
    BackHandler(enabled = showManualFolders) {
        showManualFolders = false
    }
    if (showManualFolders) {
        Column(Modifier.fillMaxSize()) {
            Row(
                Modifier.fillMaxWidth().background(Color.White).padding(horizontal = 12.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Device storage", color = Ink, fontWeight = FontWeight.SemiBold, fontSize = 15.sp, modifier = Modifier.weight(1f))
                TextButton(onClick = { showManualFolders = false }) {
                    Text("Media folders", color = Blue, fontSize = 11.sp)
                }
            }
            ManualFoldersScreen()
        }
    } else {
        DeviceGalleryScreen(
            startInAlbums = true,
            onBrowseStorage = { showManualFolders = true },
            isAppLocked = isAppLocked,
            onUploadSelected = onUploadSelected
        )
    }
}

@Composable
private fun ManualFoldersScreen() {
    val context = LocalContext.current
    val preferences = remember(context) { context.getSharedPreferences("device_folder_browser", android.content.Context.MODE_PRIVATE) }
    var treeUri by remember { mutableStateOf(preferences.getString("tree_uri", null)?.let(Uri::parse)) }
    val rootDocumentId = remember(treeUri) {
        treeUri?.let { runCatching { android.provider.DocumentsContract.getTreeDocumentId(it) }.getOrNull() }
    }
    var currentDocumentId by remember(treeUri) { mutableStateOf(rootDocumentId) }
    var documentHistory by remember(treeUri) {
        mutableStateOf(rootDocumentId?.let { listOf(it) }.orEmpty())
    }
    var entries by remember { mutableStateOf<List<DeviceDocumentEntry>>(emptyList()) }
    var folderSearch by remember { mutableStateOf("") }
    var folderSort by remember { mutableStateOf("Name A–Z") }
    var folderName by remember { mutableStateOf("") }
    var showCreateDialog by remember { mutableStateOf(false) }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    var refresh by remember { mutableIntStateOf(0) }
    var previewEntry by remember { mutableStateOf<DeviceDocumentEntry?>(null) }
    var folderPickerScreenOffAtStart by remember {
        mutableIntStateOf((context as? MainActivity)?.vaultScreenOffSignal ?: 0)
    }
    var folderPickerToken by rememberSaveable { mutableStateOf<String?>(null) }
    fun reportDeviceFolderExpiredNotice(report: String, token: String? = null): Boolean {
        val store = PendingExpiredNoticeStore(context)
        val already = store.hasReportedToken(
            PendingExpiredNoticeStore.KEY_DEVICE_FOLDER, token
        )
        val saved = store.appendNoticeOnce(
            PendingExpiredNoticeStore.KEY_DEVICE_FOLDER, token, report
        )
        // Live lock state at completion: while locked the saved notice
        // stays for entry after unlock instead of being shown+removed.
        if ((context as? MainActivity)?.isAppUnlockedLive != true) {
            if (!saved) {
                errorMessage = joinGalleryMessages(
                    errorMessage, if (already) null else report,
                    "This outcome could not be saved to show again later."
                )
            }
            return saved
        }
        errorMessage = joinGalleryMessages(
            errorMessage, if (already) null else report,
            if (!saved) "This outcome could not be saved to show again later." else null
        )
        if (saved && !already) {
            store.removeNoticeForDisplay(
                PendingExpiredNoticeStore.KEY_DEVICE_FOLDER, report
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
                    PendingExpiredNoticeStore.KEY_DEVICE_FOLDER
                )
                else -> store.acknowledgeShownOrWarn(
                    PendingExpiredNoticeStore.KEY_DEVICE_FOLDER
                )
            }
        }
    }
    LaunchedEffect(Unit) {
        val noticeStore = PendingExpiredNoticeStore(context)
        noticeStore.consumeNoticeForDisplay(PendingExpiredNoticeStore.KEY_DEVICE_FOLDER)
            ?.let {
                errorMessage = joinGalleryMessages(
                    errorMessage, it,
                    if (noticeStore.read(
                            PendingExpiredNoticeStore.KEY_DEVICE_FOLDER
                        ) != null
                    ) {
                        "This outcome could not be removed from the saved notices and may be shown again."
                    } else null
                )
            }
    }

    val folderPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        val activity = context as? MainActivity
        val callbackToken = folderPickerToken
            ?: activity?.currentExternalPickerToken("device-folder-browser")
        if (activity == null ||
            !activity.isExternalPickerTokenCurrent("device-folder-browser", callbackToken)
        ) {
            // Stale callback: joined message + persisted notice, never
            // silent, and newer state is not touched.
            reportDeviceFolderExpiredNotice(
                "An expired folder result was discarded because it no longer matched the current request. The previous folder was kept; choose again.",
                callbackToken
            )
            return@rememberLauncherForActivityResult
        }
        val processDeath = activity.externalPickerRestoredAfterProcessDeath(
            "device-folder-browser", callbackToken
        )
        val pickerExpired = activity.peekExternalPickerExpiry(
            "device-folder-browser", callbackToken
        ).expired
        val screenOffAtStart = PendingPickerLaunchEvidenceStore(context)
            .screenOffGeneration("device-folder-browser", callbackToken)
            ?: folderPickerScreenOffAtStart
        val screenOff = activity.vaultScreenOffSignal != screenOffAtStart
        if (pickerExpired) {
            val noticeSaved = reportDeviceFolderExpiredNotice(
                if (processDeath) {
                    "The app was restarted while choosing the folder, so the selection was discarded. Choose it again."
                } else {
                    externalPickerExpiryMessage(
                        itemDescription = "folder",
                        screenOff = screenOff,
                        hasSelection = uri != null
                    ) + " Choose it again."
                },
                callbackToken
            )
            if (noticeSaved) {
                activity.commitFinishExternalPicker(
                    "device-folder-browser", callbackToken
                )
                PendingPickerLaunchEvidenceStore(context)
                    .clearIfToken("device-folder-browser", callbackToken)
                folderPickerToken = null
            }
        } else if (uri == null) {
            activity.commitFinishExternalPicker(
                "device-folder-browser", callbackToken
            )
            PendingPickerLaunchEvidenceStore(context)
                .clearIfToken("device-folder-browser", callbackToken)
            folderPickerToken = null
        } else if (uri != null) {
            activity.commitFinishExternalPicker(
                "device-folder-browser", callbackToken
            )
            PendingPickerLaunchEvidenceStore(context)
                .clearIfToken("device-folder-browser", callbackToken)
            folderPickerToken = null
            runCatching {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            }
            treeUri = uri
            preferences.edit().putString("tree_uri", uri.toString()).apply()
            val selectedRoot = runCatching { android.provider.DocumentsContract.getTreeDocumentId(uri) }.getOrNull()
            currentDocumentId = selectedRoot
            documentHistory = selectedRoot?.let { listOf(it) }.orEmpty()
            folderSearch = ""
            errorMessage = null
        }
    }

    LaunchedEffect(treeUri, currentDocumentId, refresh) {
        val uri = treeUri
        val parentId = currentDocumentId
        entries = if (uri != null && parentId != null) {
            withContext(kotlinx.coroutines.Dispatchers.IO) {
                runCatching {
                    val childrenUri = android.provider.DocumentsContract.buildChildDocumentsUriUsingTree(uri, parentId)
                    val projection = arrayOf(
                        android.provider.DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                        android.provider.DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                        android.provider.DocumentsContract.Document.COLUMN_MIME_TYPE,
                        android.provider.DocumentsContract.Document.COLUMN_SIZE
                    )
                    val found = mutableListOf<DeviceDocumentEntry>()
                    context.contentResolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
                        val idCol = cursor.getColumnIndex(android.provider.DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                        val nameCol = cursor.getColumnIndex(android.provider.DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                        val mimeCol = cursor.getColumnIndex(android.provider.DocumentsContract.Document.COLUMN_MIME_TYPE)
                        val sizeCol = cursor.getColumnIndex(android.provider.DocumentsContract.Document.COLUMN_SIZE)
                        while (cursor.moveToNext()) {
                            val id = cursor.getString(idCol)
                            val name = cursor.getString(nameCol) ?: "Untitled"
                            val mime = cursor.getString(mimeCol) ?: ""
                            val size = if (sizeCol >= 0 && !cursor.isNull(sizeCol)) cursor.getLong(sizeCol) else 0L
                            found += DeviceDocumentEntry(id, name, mime == android.provider.DocumentsContract.Document.MIME_TYPE_DIR, size)
                        }
                    }
                    found.sortedWith(compareByDescending<DeviceDocumentEntry> { it.isDirectory }.thenBy { it.name.lowercase() })
                }.getOrElse {
                    errorMessage = "Unable to read this folder. Check its access permission."
                    emptyList()
                }
            }
        } else emptyList()
    }

    BackHandler(
        enabled = folderSearch.isNotBlank() || documentHistory.size > 1
    ) {
        if (folderSearch.isNotBlank()) {
            folderSearch = ""
        } else if (documentHistory.size > 1) {
            documentHistory = documentHistory.dropLast(1)
            currentDocumentId = documentHistory.lastOrNull()
        }
    }

    val visibleEntries = entries.filter { it.name.contains(folderSearch.trim(), ignoreCase = true) }
        .sortedWith(
            compareByDescending<DeviceDocumentEntry> { it.isDirectory }
                .thenComparator { first, second ->
                    when (folderSort) {
                        "Name Z–A" -> second.name.compareTo(first.name, ignoreCase = true)
                        "Largest first" -> second.sizeBytes.compareTo(first.sizeBytes)
                        else -> first.name.compareTo(second.name, ignoreCase = true)
                    }
                }
        )

    Column(Modifier.fillMaxSize()) {
        PageHeader("Folders", "Browse files in a folder you choose")
        if (treeUri == null) {
            Column(Modifier.fillMaxSize().padding(26.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                Icon(Icons.Default.FolderOpen, null, tint = Blue, modifier = Modifier.size(54.dp))
                Text("Choose a device folder", color = Ink, fontWeight = FontWeight.Bold)
                Text("Select a folder such as Downloads or Documents. Habib Storage will show its real contents; nothing is uploaded.", color = Muted, fontSize = 12.sp, textAlign = TextAlign.Center)
                Spacer(Modifier.height(14.dp))
                Button(onClick = {
                    val activity = context as? MainActivity
                    var launchedToken: String? = null
                    val failure = if (activity != null) {
                        activity.launchExternalPickerSafelyWithToken("device-folder-browser") { token ->
                            launchedToken = token
                            folderPickerScreenOffAtStart = activity.vaultScreenOffSignal
                            PendingPickerLaunchEvidenceStore(context).save(
                                "device-folder-browser",
                                activity.vaultScreenOffSignal,
                                android.os.SystemClock.elapsedRealtime(),
                                token = token
                            )
                            folderPickerToken = token
                            folderPicker.launch(null)
                        }
                    } else {
                        IllegalStateException("The folder picker needs the main app screen. Nothing was opened.")
                    }
                    if (failure != null) {
                        val noticeSaved = reportDeviceFolderExpiredNotice(
                            "Could not open the folder picker: ${failure.message ?: "Unknown error"}",
                            launchedToken
                        )
                        if (launchedToken != null && noticeSaved) {
                            activity?.commitFinishExternalPicker(
                                "device-folder-browser", launchedToken
                            )
                            PendingPickerLaunchEvidenceStore(context)
                                .clearIfToken("device-folder-browser", launchedToken)
                            if (folderPickerToken == launchedToken) {
                                folderPickerToken = null
                            }
                        }
                    }
                }) { Text("Choose Folder") }
            }
        } else {
            Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = {
                    val root = runCatching { android.provider.DocumentsContract.getTreeDocumentId(treeUri!!) }.getOrNull()
                    if (currentDocumentId != root) {
                        currentDocumentId = root
                        documentHistory = root?.let { listOf(it) }.orEmpty()
                        folderSearch = ""
                    } else {
                        treeUri = null
                        currentDocumentId = null
                        documentHistory = emptyList()
                        folderSearch = ""
                        preferences.edit().remove("tree_uri").apply()
                    }
                }) { Text("Root / Change folder") }
                Spacer(Modifier.weight(1f))
                TextButton(onClick = { refresh++ }) { Text("Refresh") }
            }
            errorMessage?.let { Text(it, color = MaterialTheme.colorScheme.error, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 16.dp)) }
            OutlinedTextField(
                value = folderSearch,
                onValueChange = { folderSearch = it },
                modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp),
                singleLine = true,
                placeholder = { Text("Search files and folders", maxLines = 1, overflow = TextOverflow.Ellipsis) }
            )
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 14.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Sort:", color = Muted, fontSize = 12.sp)
                Spacer(Modifier.width(8.dp))
                TextButton(onClick = {
                    folderSort = when (folderSort) {
                        "Name A–Z" -> "Name Z–A"
                        "Name Z–A" -> "Largest first"
                        else -> "Name A–Z"
                    }
                }) { Text(folderSort, color = Blue) }
            }
            if (entries.isEmpty() && errorMessage == null) {
                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    Text("This folder is empty", color = Muted)
                }
            } else if (visibleEntries.isEmpty()) {
                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    Text("No matching files or folders", color = Muted)
                }
            } else {
                androidx.compose.foundation.lazy.LazyColumn(
                    modifier = Modifier.weight(1f).fillMaxWidth().padding(horizontal = 12.dp),
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(bottom = 12.dp)
                ) {
                    items(visibleEntries, key = { it.documentId }) { entry ->
                        Card(
                            Modifier.fillMaxWidth().padding(vertical = 4.dp).clickable {
                                if (entry.isDirectory) {
                                    currentDocumentId = entry.documentId
                                    documentHistory = documentHistory + entry.documentId
                                    folderSearch = ""
                                    errorMessage = null
                                } else {
                                    previewEntry = entry
                                    errorMessage = null
                                }
                            },
                            colors = CardDefaults.cardColors(containerColor = Color.White),
                            shape = RoundedCornerShape(14.dp)
                        ) {
                            Row(Modifier.fillMaxWidth().padding(13.dp), verticalAlignment = Alignment.CenterVertically) {
                                Icon(if (entry.isDirectory) Icons.Default.Folder else Icons.Default.InsertDriveFile, null, tint = Blue)
                                Column(Modifier.weight(1f).padding(start = 12.dp)) {
                                    Text(entry.name, color = Ink, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text(if (entry.isDirectory) "Folder" else formatDocumentSize(entry.sizeBytes), color = Muted, fontSize = 11.sp)
                                }
                                if (entry.isDirectory) Icon(Icons.Default.ChevronRight, null, tint = MutedIcon)
                            }
                        }
                    }
                }
            }
            OutlinedButton(
                onClick = { showCreateDialog = true },
                modifier = Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 8.dp)
            ) {
                Icon(Icons.Default.CreateNewFolder, null); Spacer(Modifier.width(6.dp)); Text("Create New Folder")
            }
        }
    }

    previewEntry?.let { entry ->
        val selectedTree = treeUri
        val documentUri = remember(selectedTree, entry.documentId) {
            selectedTree?.let { android.provider.DocumentsContract.buildDocumentUriUsingTree(it, entry.documentId) }
        }
        val mimeType = remember(documentUri) {
            documentUri?.let { context.contentResolver.getType(it) } ?: "*/*"
        }
        Dialog(
            onDismissRequest = { previewEntry = null },
            properties = DialogProperties(usePlatformDefaultWidth = false)
        ) {
            Column(Modifier.fillMaxSize().background(Color(0xFF101318))) {
                Row(
                    Modifier.fillMaxWidth().background(Color(0xFF202630)).padding(horizontal = 8.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(onClick = { previewEntry = null }) {
                        Icon(Icons.Default.ArrowBack, contentDescription = "Back", tint = Color.White)
                    }
                    Text(entry.name, Modifier.weight(1f), color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    TextButton(onClick = {
                        val uri = documentUri
                        if (uri != null) runCatching {
                            val intent = android.content.Intent(android.content.Intent.ACTION_VIEW).apply {
                                setDataAndType(uri, mimeType)
                                addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            }
                            context.startActivity(android.content.Intent.createChooser(intent, "Open with another app"))
                        }.onFailure {
                            errorMessage = "No compatible external app is available for this file."
                        }
                    }) { Text("Open with", color = MaterialTheme.colorScheme.primary) }
                }
                errorMessage?.let { Text(it, color = Color(0xFFFFB4AB), fontSize = 12.sp, modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) }
                when {
                    mimeType.startsWith("image/") && documentUri != null -> {
                        AsyncImage(
                            model = documentUri,
                            contentDescription = entry.name,
                            modifier = Modifier.fillMaxSize().weight(1f),
                            contentScale = ContentScale.Fit
                        )
                    }
                    mimeType.startsWith("video/") && documentUri != null -> {
                        var folderVideoView by remember(documentUri) { mutableStateOf<VideoView?>(null) }
                        Box(Modifier.fillMaxSize().weight(1f)) {
                            AndroidView(
                                modifier = Modifier.fillMaxSize().pointerInput(documentUri) {
                                    detectTapGestures(
                                        onDoubleTap = { offset ->
                                            val player = folderVideoView
                                            if (player != null && player.duration > 0) {
                                                val delta = if (offset.x < size.width / 2f) -5_000 else 5_000
                                                player.seekTo((player.currentPosition + delta).coerceIn(0, player.duration))
                                            }
                                        }
                                    )
                                },
                                factory = { viewContext ->
                                    VideoView(viewContext).apply {
                                        folderVideoView = this
                                        val controller = MediaController(viewContext)
                                        controller.setAnchorView(this)
                                        setMediaController(controller)
                                        setVideoURI(documentUri)
                                        setOnPreparedListener { start() }
                                    }
                                },
                                onRelease = {
                                    it.stopPlayback()
                                    folderVideoView = null
                                }
                            )
                            Text(
                                "Double-tap left/right to seek 5 seconds",
                                color = Color.White,
                                fontSize = 11.sp,
                                modifier = Modifier.align(Alignment.BottomCenter)
                                    .padding(12.dp)
                                    .background(Color.Black.copy(alpha = 0.55f), RoundedCornerShape(8.dp))
                                    .padding(horizontal = 10.dp, vertical = 6.dp)
                            )
                        }
                    }
                    (mimeType == "application/zip" || entry.name.substringAfterLast('.', "").equals("zip", ignoreCase = true)) && documentUri != null -> {
                        ArchiveDocumentPreview(uri = documentUri, modifier = Modifier.weight(1f).fillMaxWidth())
                    }
                    (mimeType.startsWith("audio/") || entry.name.substringAfterLast('.', "").lowercase() in setOf("mp3", "m4a", "aac", "wav", "ogg", "oga", "opus", "flac", "amr", "3gp")) && documentUri != null -> {
                        AudioDocumentPreview(uri = documentUri, modifier = Modifier.weight(1f).fillMaxWidth())
                    }
                    (mimeType == "application/pdf" || entry.name.substringAfterLast('.', "").equals("pdf", ignoreCase = true)) && documentUri != null -> {
                        PdfDocumentPreview(uri = documentUri)
                    }
                    entry.name.substringAfterLast('.', "").lowercase() in setOf("doc", "docx", "xls", "xlsx", "ppt", "pptx", "rtf") && documentUri != null -> {
                        OfficeDocumentPreview(uri = documentUri, extension = entry.name.substringAfterLast('.', "").lowercase(), modifier = Modifier.weight(1f).fillMaxWidth())
                    }
                    (mimeType.startsWith("text/") || mimeType == "application/json" ||
                        entry.name.substringAfterLast('.', "").lowercase() in setOf("txt", "csv", "log", "json", "xml", "md")) && documentUri != null -> {
                        val textContent by produceState<String?>(initialValue = null, documentUri) {
                            value = withContext(kotlinx.coroutines.Dispatchers.IO) {
                                runCatching {
                                    context.contentResolver.openInputStream(documentUri)?.bufferedReader()?.use { reader ->
                                        val buffer = CharArray(256 * 1024)
                                        val count = reader.read(buffer)
                                        if (count < 0) "" else String(buffer, 0, count)
                                    }
                                }.getOrNull()
                            }
                        }
                        if (textContent == null) {
                            Box(Modifier.fillMaxSize().weight(1f), contentAlignment = Alignment.Center) {
                                CircularProgressIndicator(color = Color.White)
                            }
                        } else {
                            Text(
                                textContent!!.ifBlank { "This file is empty." },
                                color = Color.White,
                                modifier = Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp)
                            )
                        }
                    }
                    else -> {
                        Column(
                            Modifier.weight(1f).fillMaxWidth().padding(24.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center
                        ) {
                            Icon(Icons.Default.InsertDriveFile, null, tint = Color.White, modifier = Modifier.size(52.dp))
                            Spacer(Modifier.height(12.dp))
                            Text("An in-app viewer for this file type is coming in the next viewer update.", color = Color.White, textAlign = TextAlign.Center)
                            Text(mimeType, color = Color.LightGray, fontSize = 11.sp)
                            Spacer(Modifier.height(12.dp))
                            Text("You can use Open with to view it in another installed app.", color = Color.LightGray, textAlign = TextAlign.Center)
                        }
                    }
                }
            }
        }
    }

    if (showCreateDialog) {
        AlertDialog(
            onDismissRequest = { showCreateDialog = false },
            title = { Text("Create folder") },
            text = { OutlinedTextField(value = folderName, onValueChange = { folderName = it }, label = { Text("Folder name") }, singleLine = true) },
            confirmButton = {
                TextButton(enabled = folderName.isNotBlank(), onClick = {
                    val uri = treeUri
                    val parent = currentDocumentId
                    val name = folderName.trim()
                    if (uri != null && parent != null && name.isNotEmpty()) {
                        val parentUri = android.provider.DocumentsContract.buildDocumentUriUsingTree(uri, parent)
                        val created = runCatching {
                            android.provider.DocumentsContract.createDocument(
                                context.contentResolver, parentUri,
                                android.provider.DocumentsContract.Document.MIME_TYPE_DIR, name
                            )
                        }.getOrNull()
                        if (created == null) errorMessage = "Folder could not be created. Check write access."
                        else { folderName = ""; refresh++ }
                    }
                    showCreateDialog = false
                }) { Text("Create") }
            },
            dismissButton = { TextButton(onClick = { showCreateDialog = false }) { Text("Cancel") } }
        )
    }
}

@Composable
private fun PdfDocumentPreview(uri: Uri) {
    val context = LocalContext.current
    val pageCount by produceState(initialValue = 0, uri) {
        value = withContext(kotlinx.coroutines.Dispatchers.IO) {
            runCatching {
                context.contentResolver.openFileDescriptor(uri, "r")?.use { descriptor ->
                    PdfRenderer(descriptor).use { renderer -> renderer.pageCount }
                } ?: 0
            }.getOrDefault(-1)
        }
    }
    when {
        pageCount == 0 -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            CircularProgressIndicator(color = Color.White)
        }
        pageCount < 0 -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text("Unable to read this PDF. Try Open with another app.", color = Color.White, textAlign = TextAlign.Center)
        }
        else -> LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(10.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            items(pageCount) { pageIndex ->
                var zoom by remember(uri, pageIndex) { mutableFloatStateOf(1f) }
                val bitmap by produceState<Bitmap?>(initialValue = null, uri, pageIndex) {
                    value = withContext(kotlinx.coroutines.Dispatchers.IO) {
                        runCatching {
                            context.contentResolver.openFileDescriptor(uri, "r")?.use { descriptor ->
                                PdfRenderer(descriptor).use { renderer ->
                                    renderer.openPage(pageIndex).use { page ->
                                        val targetWidth = 1400
                                        val ratio = targetWidth.toFloat() / page.width.toFloat()
                                        val targetHeight = (page.height * ratio).toInt().coerceAtLeast(1)
                                        Bitmap.createBitmap(targetWidth, targetHeight, Bitmap.Config.ARGB_8888).also { output ->
                                            page.render(output, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                                        }
                                    }
                                }
                            }
                        }.getOrNull()
                    }
                }
                Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                    if (bitmap == null) {
                        Box(Modifier.fillMaxWidth().height(180.dp), contentAlignment = Alignment.Center) {
                            CircularProgressIndicator(color = Color.White)
                        }
                    } else {
                        Image(
                            bitmap = bitmap!!.asImageBitmap(),
                            contentDescription = "PDF page ${pageIndex + 1}",
                            modifier = Modifier.fillMaxWidth()
                                .graphicsLayer(scaleX = zoom, scaleY = zoom)
                                .pointerInput(uri, pageIndex) {
                                    detectTransformGestures { _, _, zoomChange, _ ->
                                        zoom = (zoom * zoomChange).coerceIn(1f, 4f)
                                    }
                                }
                        )
                    }
                    Text("Page ${pageIndex + 1} of $pageCount", color = Color.LightGray, fontSize = 11.sp)
                }
            }
        }
    }
}

private data class DeviceDocumentEntry(
    val documentId: String,
    val name: String,
    val isDirectory: Boolean,
    val sizeBytes: Long
)

private fun formatDocumentSize(bytes: Long): String {
    if (bytes <= 0L) return "Size unavailable"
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

@Composable
private fun BrandIcon(brand: String, modifier: Modifier = Modifier) {
    Canvas(modifier) {
        val w = size.width
        val h = size.height
        when (brand) {
            "telegram" -> {
                drawCircle(Color(0xFF229ED9))
                val plane = Path().apply {
                    moveTo(w*.20f,h*.48f); lineTo(w*.80f,h*.24f); lineTo(w*.62f,h*.78f)
                    lineTo(w*.47f,h*.61f); lineTo(w*.37f,h*.70f); lineTo(w*.39f,h*.54f); close()
                }
                drawPath(plane, Color.White)
                val fold = Path().apply { moveTo(w*.39f,h*.54f); lineTo(w*.80f,h*.24f); lineTo(w*.47f,h*.61f); close() }
                drawPath(fold, Color(0xFFD7F2FF))
            }
            "drive" -> {
                val top=Path().apply { moveTo(w*.38f,h*.10f); lineTo(w*.58f,h*.10f); lineTo(w*.94f,h*.76f); lineTo(w*.74f,h*.76f); close() }
                val left=Path().apply { moveTo(w*.38f,h*.10f); lineTo(w*.58f,h*.10f); lineTo(w*.23f,h*.76f); lineTo(w*.03f,h*.76f); close() }
                val base=Path().apply { moveTo(w*.23f,h*.76f); lineTo(w*.94f,h*.76f); lineTo(w*.84f,h*.93f); lineTo(w*.13f,h*.93f); close() }
                drawPath(top,Color(0xFFFFBA00)); drawPath(left,Color(0xFF2684FC)); drawPath(base,Color(0xFF00AC47))
            }
            "dropbox" -> {
                val blue=Color(0xFF0061FF)
                fun diamond(x:Float,y:Float)=Path().apply { moveTo(x,y-h*.13f); lineTo(x+w*.17f,y); lineTo(x,y+h*.13f); lineTo(x-w*.17f,y); close() }
                drawPath(diamond(w*.32f,h*.35f),blue); drawPath(diamond(w*.68f,h*.35f),blue)
                drawPath(diamond(w*.32f,h*.66f),blue); drawPath(diamond(w*.68f,h*.66f),blue)
            }
            else -> {
                val cloud=Path().apply {
                    moveTo(w*.20f,h*.72f); cubicTo(w*.04f,h*.72f,w*.04f,h*.46f,w*.25f,h*.42f)
                    cubicTo(w*.29f,h*.16f,w*.68f,h*.12f,w*.78f,h*.42f)
                    cubicTo(w*.99f,h*.45f,w*.99f,h*.73f,w*.78f,h*.73f); close()
                }
                drawPath(cloud,Color(0xFF0078D4))
                drawCircle(Color.White,w*.045f,androidx.compose.ui.geometry.Offset(w*.40f,h*.57f))
                drawCircle(Color.White,w*.045f,androidx.compose.ui.geometry.Offset(w*.60f,h*.57f))
                drawLine(Color.White,androidx.compose.ui.geometry.Offset(w*.38f,h*.65f),androidx.compose.ui.geometry.Offset(w*.62f,h*.65f),w*.045f)
            }
        }
    }
}

@Composable
private fun CloudAccountsScreen(onOpenTelegram: (String) -> Unit) {
    val context = LocalContext.current
    val repository = remember(context) { SharedPreferencesCloudAccountRepository(context) }
    var accounts by remember { mutableStateOf(repository.getAccounts()) }
    var pendingDeleteAccount by remember { mutableStateOf<CloudAccount?>(null) }
    var deletingAccountId by remember { mutableStateOf<String?>(null) }
    var accountActionError by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    fun addAccount(provider: CloudProvider) {
        val number = accounts.count { it.provider == provider } + 1
        val label = when (provider) {
            CloudProvider.TELEGRAM -> "Telegram Account %02d".format(number)
            CloudProvider.GOOGLE_DRIVE -> if (number == 1) "Google Drive" else "Google Drive %02d".format(number)
            CloudProvider.DROPBOX -> if (number == 1) "Dropbox" else "Dropbox %02d".format(number)
            CloudProvider.ONE_DRIVE -> if (number == 1) "OneDrive" else "OneDrive %02d".format(number)
        }
        val account = CloudAccount.new(provider, label)
        repository.saveAccount(account)
        accounts = repository.getAccounts()
    }

    fun providerLabel(provider: CloudProvider): String = when (provider) {
        CloudProvider.TELEGRAM -> "Telegram"
        CloudProvider.GOOGLE_DRIVE -> "Google Drive"
        CloudProvider.DROPBOX -> "Dropbox"
        CloudProvider.ONE_DRIVE -> "OneDrive"
    }

    fun providerBrand(provider: CloudProvider): String = when (provider) {
        CloudProvider.TELEGRAM -> "telegram"
        CloudProvider.GOOGLE_DRIVE -> "drive"
        CloudProvider.DROPBOX -> "dropbox"
        CloudProvider.ONE_DRIVE -> "onedrive"
    }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        PageHeader("Cloud Accounts", "Manage multiple storage destinations independently")
        Column(Modifier.padding(16.dp)) {
            Text("Add Storage Account", color = Ink, fontWeight = FontWeight.Bold)
            Text("You can add more than one account from the same provider.", color = Muted, fontSize = 12.sp)
            Spacer(Modifier.height(10.dp))
            OutlinedButton(onClick = { addAccount(CloudProvider.TELEGRAM) }, modifier = Modifier.fillMaxWidth().padding(bottom = 6.dp)) {
                Icon(Icons.Default.Add, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text("Add Telegram Account")
            }
            listOf("Google Drive", "Dropbox", "OneDrive").forEach { providerName ->
                Card(modifier = Modifier.fillMaxWidth().padding(bottom = 6.dp), colors = CardDefaults.cardColors(containerColor = Color(0xFFF2F5FA))) {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.Cloud, contentDescription = null, tint = Muted)
                        Spacer(Modifier.width(8.dp))
                        Text(providerName, color = Ink, modifier = Modifier.weight(1f), fontWeight = FontWeight.SemiBold)
                        Text("Coming soon", color = Blue, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
            HorizontalDivider(Modifier.padding(vertical = 12.dp))
            Text("Your Accounts (${accounts.size})", color = Ink, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(8.dp))
            if (accounts.isEmpty()) {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = Color.White),
                    shape = RoundedCornerShape(16.dp)
                ) {
                    Column(
                        Modifier.fillMaxWidth().padding(20.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Icon(Icons.Default.CloudOff, null, tint = Muted, modifier = Modifier.size(34.dp))
                        Spacer(Modifier.height(8.dp))
                        Text("No accounts added", color = Ink, fontWeight = FontWeight.SemiBold)
                        Text(
                            "No accounts are connected yet. Add Telegram and complete sign-in to connect an account. Other cloud providers are not available yet.",
                            color = Muted,
                            fontSize = 12.sp,
                            textAlign = TextAlign.Center
                        )
                    }
                }
            } else {
                accounts.forEach { account ->
                    Card(
                        Modifier.fillMaxWidth().padding(bottom = 8.dp),
                        colors = CardDefaults.cardColors(containerColor = Color.White),
                        shape = RoundedCornerShape(16.dp)
                    ) {
                        Column(
                            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp)
                        ) {
                            Row(
                                Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                BrandIcon(providerBrand(account.provider), Modifier.size(42.dp))
                                Spacer(Modifier.width(10.dp))
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        account.displayName,
                                        color = Ink,
                                        fontWeight = FontWeight.Bold,
                                        fontSize = 13.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    val status = if (account.provider != CloudProvider.TELEGRAM) "Coming soon" else when (account.connectionState) {
                                        CloudConnectionState.CONNECTED -> "Connected"
                                        CloudConnectionState.NEEDS_REAUTHENTICATION -> "Sign-in required"
                                        CloudConnectionState.ERROR -> "Connection error"
                                        CloudConnectionState.DISCONNECTED -> "Not connected yet"
                                    }
                                    Text(
                                        if (account.provider == CloudProvider.TELEGRAM) "$status · ${if (account.enabled) "Destination enabled" else "Destination disabled"}" else status,
                                        color = if (account.connectionState == CloudConnectionState.CONNECTED) Green else Muted,
                                        fontSize = 11.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.End,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                if (account.provider == CloudProvider.TELEGRAM) {
                                    TextButton(onClick = { onOpenTelegram(account.id) }) {
                                        Text(if (account.connectionState == CloudConnectionState.CONNECTED) "Manage" else "Sign in")
                                    }
                                } else {
                                    Text("Coming soon", color = Blue, fontSize = 11.sp, modifier = Modifier.padding(horizontal = 8.dp))
                                }
                                Switch(
                                    enabled = account.provider == CloudProvider.TELEGRAM,
                                    checked = account.enabled,
                                    onCheckedChange = { enabled ->
                                        repository.setEnabled(account.id, enabled)
                                        accounts = repository.getAccounts()
                                    }
                                )
                                IconButton(onClick = { pendingDeleteAccount = account }) {
                                    Icon(Icons.Default.DeleteOutline, contentDescription = "Remove account", tint = Muted)
                                }
                            }
                        }
                    }
                }
            }
            accountActionError?.let { Text(it, color = MaterialTheme.colorScheme.error, fontSize = 12.sp) }
            pendingDeleteAccount?.let { accountToDelete ->
                AlertDialog(
                    onDismissRequest = { if (deletingAccountId == null) pendingDeleteAccount = null },
                    title = { Text("Delete account?") },
                    text = {
                        Text(
                            "Delete \"${accountToDelete.displayName}\" and clear its local Telegram session, encryption key, channel/recovery details and pending uploads? Files already uploaded to Telegram remain in your Telegram cloud account."
                        )
                    },
                    confirmButton = {
                        TextButton(
                            enabled = deletingAccountId == null,
                            onClick = {
                                if (deletingAccountId != null) return@TextButton
                                deletingAccountId = accountToDelete.id
                                accountActionError = null
                                scope.launch {
                                    try {
                                        if (accountToDelete.provider == CloudProvider.TELEGRAM) {
                                            // Do not remove the visible account record unless every
                                            // local cleanup step, including TDLib shutdown, succeeded.
                                            withContext(kotlinx.coroutines.Dispatchers.IO) {
                                                TelegramAccountDataCleaner(context).deleteAccount(accountToDelete.id)
                                            }
                                        }
                                        check(repository.removeAccount(accountToDelete.id)) {
                                            "The account record could not be removed. Its deletion barrier remains active; retry deletion."
                                        }
                                        if (accountToDelete.provider == CloudProvider.TELEGRAM) {
                                            TelegramAccountDeletionGate.complete(context, accountToDelete.id)
                                        }
                                        accounts = repository.getAccounts()
                                        pendingDeleteAccount = null
                                    } catch (failure: Exception) {
                                        accountActionError = failure.message ?: "Could not completely delete this account."
                                    } finally {
                                        deletingAccountId = null
                                    }
                                }
                            }
                        ) {
                            Text(if (deletingAccountId == accountToDelete.id) "Deleting…" else "Delete", color = MaterialTheme.colorScheme.error)
                        }
                    },
                    dismissButton = {
                        TextButton(onClick = { if (deletingAccountId == null) pendingDeleteAccount = null }) {
                            Text("Cancel")
                        }
                    }
                )
            }
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer),
                shape = RoundedCornerShape(16.dp)
            ) {
                Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.Security, null, tint = MaterialTheme.colorScheme.primary)
                    Spacer(Modifier.width(10.dp))
                    Text(
                        "Telegram sign-in is verified when its session is ready. The encrypted Telegram session is managed on this device; connected status is updated from the actual authorization state.",
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                        fontSize = 12.sp
                    )
                }
            }
        }
    }
}

@Composable
private fun BackupScreen(navigate: (String) -> Unit) {
    val context = LocalContext.current
    val accountRepository = remember(context) { SharedPreferencesCloudAccountRepository(context) }
    val destinationRepository = remember(context) { BackupDestinationRepository(context) }
    val settingsRepository = remember(context) { BackupSettingsRepository(context) }
    val accounts = remember(context) { supportedAutomaticBackupAccounts(accountRepository.getAccounts()) }
    var selectedIds by remember {
        mutableStateOf(destinationRepository.getSelectedAccountIds())
    }
    val initialSettings = remember(context) { settingsRepository.getSettings() }
    var mode by remember { mutableStateOf(initialSettings.mode) }
    var wifi by remember { mutableStateOf(initialSettings.wifiEnabled) }
    var charging by remember { mutableStateOf(initialSettings.chargingRequired) }
    var mobile by remember { mutableStateOf(initialSettings.mobileDataEnabled) }
    var saved by remember { mutableStateOf(false) }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        PageHeader("Backup Settings", "Choose how Private Vault files are uploaded")
        Column(Modifier.padding(18.dp)) {
            Text("When files are added to Private Vault", color = Ink, fontWeight = FontWeight.Bold)
            listOf("Manual Backup Only", "Automatic Backup Only", "Manual + Automatic Backup").forEach { option ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(selected = mode == option, onClick = { mode = option })
                    Text(option, color = Ink, fontSize = 13.sp)
                }
            }
            Text(
                when (mode) {
                    "Manual Backup Only" -> "Files stay in the vault until you manually choose connected upload destinations."
                    "Automatic Backup Only" -> "New vault files are queued for every enabled, connected account selected below."
                    else -> "New vault files can upload automatically to the selected accounts; you can also start a separate manual upload."
                },
                color = Muted,
                fontSize = 12.sp
            )
            HorizontalDivider(Modifier.padding(vertical = 10.dp))
            Text("Backup Conditions", color = Ink, fontWeight = FontWeight.Bold)
            listOf("Backup on Wi-Fi" to wifi, "Backup while Charging" to charging, "Backup on Mobile Data" to mobile).forEachIndexed { index, pair ->
                val checked = when (index) { 0 -> wifi; 1 -> charging; else -> mobile }
                Row(Modifier.fillMaxWidth().toggleable(value = checked, role = Role.Checkbox) { value ->
                    if (index == 0) wifi = value else if (index == 1) charging = value else mobile = value
                    saved = false
                }, verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = checked, onCheckedChange = null)
                    Text(pair.first, color = Ink, fontSize = 13.sp)
                }
            }
            HorizontalDivider(Modifier.padding(vertical = 10.dp))
            Text("Automatic Backup Destinations", color = Ink, fontWeight = FontWeight.Bold)
            Text(
                "Select the connected accounts that receive automatic uploads. Each selected account gets its own upload task and status.",
                color = Muted,
                fontSize = 12.sp
            )
            Spacer(Modifier.height(8.dp))
            if (accounts.isEmpty()) {
                Text(
                    "No accounts added yet. Add storage accounts in Cloud Accounts first.",
                    color = Muted,
                    fontSize = 12.sp
                )
            } else {
                accounts.forEach { account ->
                    val providerName = when (account.provider) {
                        CloudProvider.TELEGRAM -> "Telegram"
                        CloudProvider.GOOGLE_DRIVE -> "Google Drive"
                        CloudProvider.DROPBOX -> "Dropbox"
                        CloudProvider.ONE_DRIVE -> "OneDrive"
                    }
                    val isConnected = account.connectionState == CloudConnectionState.CONNECTED
                    val destinationSelected = account.id in selectedIds
                    val destinationEnabled = account.enabled && isConnected
                    Row(Modifier.fillMaxWidth().toggleable(value = destinationSelected, enabled = destinationEnabled, role = Role.Checkbox) { checked ->
                        selectedIds = if (checked) selectedIds + account.id else selectedIds - account.id
                        saved = false
                    }, verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = destinationSelected, onCheckedChange = null, enabled = destinationEnabled)
                        Column(Modifier.weight(1f)) {
                            Text(account.displayName, color = Ink, fontSize = 13.sp)
                            Text(
                                if (!account.enabled) "Destination disabled"
                                else if (isConnected) providerName
                                else "Connect this account before selecting it",
                                color = Muted,
                                fontSize = 10.sp
                            )
                        }
                    }
                }
            }
            Button(
                onClick = {
                    destinationRepository.saveSelectedAccountIds(
                        selectedIds.filter { id ->
                            accounts.any { it.id == id && it.enabled && it.connectionState == CloudConnectionState.CONNECTED }
                        }.toSet()
                    )
                    val updatedSettings = BackupSettings(
                        mode = mode,
                        wifiEnabled = wifi,
                        chargingRequired = charging,
                        mobileDataEnabled = mobile
                    )
                    settingsRepository.saveSettings(updatedSettings)
                    if (updatedSettings.automaticBackupEnabled) {
                        VaultCloudBackupScheduler.enqueue(context)
                    } else {
                        VaultCloudBackupScheduler.disable(context)
                    }
                    saved = true
                },
                modifier = Modifier.fillMaxWidth()
            ) { Text("Save Settings") }
            if (saved) {
                Text(
                    if (mode == BackupSettings.MODE_MANUAL_ONLY) {
                        "Backup mode and destinations saved. Automatic backup is off."
                    } else if (!wifi && !mobile) {
                        "Settings saved. Automatic backup is paused until Wi-Fi or Mobile Data is enabled."
                    } else if (VaultCloudBackupCredentialStore(context).hasCredential()) {
                        "Backup mode and destinations saved. Automatic backup is queued when network is available."
                    } else {
                        "Settings saved. Unlock the Original Vault once to securely enable background uploads."
                    },
                    color = Green,
                    fontSize = 12.sp
                )
            }
            Spacer(Modifier.height(8.dp))
            TextButton(onClick = { navigate("Cloud Accounts") }, modifier = Modifier.fillMaxWidth()) {
                Text("Manage Cloud Accounts")
            }
        }
    }
}

private fun formatFileSize(bytes: Long): String {
    if (bytes < 1024L) return "$bytes B"
    val units = listOf("KB", "MB", "GB", "TB")
    var value = bytes.toDouble()
    var unitIndex = -1
    do {
        value /= 1024.0
        unitIndex++
    } while (value >= 1024.0 && unitIndex < units.lastIndex)
    return String.format(java.util.Locale.US, "%.1f %s", value, units[unitIndex])
}

@Composable
private fun StorageManagementScreen() {
    val context = LocalContext.current
    val accounts = remember(context) { SharedPreferencesCloudAccountRepository(context).getAccounts() }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        PageHeader("Storage Management", "Provider usage and available capacity")
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Card(colors = CardDefaults.cardColors(containerColor = Color.White)) {
                Column(Modifier.fillMaxWidth().padding(16.dp)) {
                    Text("Phone Storage", color = Ink, fontWeight = FontWeight.Bold)
                    Text("Current device usage is shown on the Home dashboard and is measured from Android storage APIs.", color = Muted, fontSize = 12.sp)
                }
            }
            CloudProvider.values().forEach { provider ->
                val providerAccounts = accounts.filter { it.provider == provider }
                val title = when (provider) {
                    CloudProvider.TELEGRAM -> "Telegram"
                    CloudProvider.GOOGLE_DRIVE -> "Google Drive"
                    CloudProvider.DROPBOX -> "Dropbox"
                    CloudProvider.ONE_DRIVE -> "OneDrive"
                }
                Card(colors = CardDefaults.cardColors(containerColor = Color.White)) {
                    Column(Modifier.fillMaxWidth().padding(16.dp)) {
                        Text(title, color = Ink, fontWeight = FontWeight.Bold)
                        Text("${providerAccounts.count { it.connectionState == CloudConnectionState.CONNECTED }} connected / ${providerAccounts.size} saved accounts", color = Muted, fontSize = 11.sp)
                        Text("Used capacity: Not available", color = Ink, fontSize = 12.sp)
                        Text("Free capacity: Not available", color = Ink, fontSize = 12.sp)
                        Text(
                            if (provider == CloudProvider.TELEGRAM)
                                "Telegram does not expose a total account quota through this integration. The 2 GB standard / 4 GB Premium values are per-file upload limits, not total storage."
                            else
                                "Coming soon. This provider is not connected yet, so storage figures are not available.",
                            color = Muted,
                            fontSize = 11.sp
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun NotificationsSettingsScreen() {
    val context = LocalContext.current
    val preferences = remember(context) { AppUserPreferences(context) }
    var alertsEnabled by remember(preferences) {
        mutableStateOf(preferences.areUploadNotificationAlertsEnabled())
    }
    var systemNotificationStatus by remember(context) {
        mutableStateOf(TelegramCloudUploadNotifications.permissionStatus(context))
    }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        PageHeader("Notifications", "Control upload notification alerts")
        Card(
            modifier = Modifier.fillMaxWidth().padding(16.dp),
            colors = CardDefaults.cardColors(containerColor = Color.White),
            shape = RoundedCornerShape(16.dp)
        ) {
            Column(Modifier.fillMaxWidth().padding(16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Upload notification sound", color = Ink, fontWeight = FontWeight.SemiBold)
                        Text("Play the Android notification sound when upload progress begins and when an upload finishes.", color = Muted, fontSize = 12.sp)
                    }
                    Switch(
                        checked = alertsEnabled,
                        onCheckedChange = {
                            alertsEnabled = it
                            preferences.setUploadNotificationAlertsEnabled(it)
                        }
                    )
                }
                Spacer(Modifier.height(10.dp))
                Text(
                    "Android requires an ongoing foreground-service notification while an upload is running. This setting makes that notification silent; it cannot hide the required system notification. Android 13+ notification permission is requested when Upload Manager is opened.",
                    color = Muted,
                    fontSize = 11.sp
                )
                Spacer(Modifier.height(8.dp))
                Text(systemNotificationStatus, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 11.sp)
            }
        }
    }
}

@Composable
private fun AppearanceSettingsScreen(
    selectedAccent: AppAccent,
    onAccentChange: (AppAccent) -> Unit,
    hasHomeHeaderImage: Boolean,
    homeHeaderImageVersion: Int,
    onChooseHomeHeaderImage: () -> Unit,
    onRemoveHomeHeaderImage: () -> Unit,
    imageError: String?,
    homeTitle: String,
    onEditHomeTitle: () -> Unit
) {
    val context = LocalContext.current
    val headerImageFile = remember(homeHeaderImageVersion, hasHomeHeaderImage) {
        if (hasHomeHeaderImage) HomeHeaderImageStore.existingFile(context) else null
    }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        PageHeader("Appearance", "Choose your app accent theme")
        Card(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            colors = CardDefaults.cardColors(containerColor = Color.White),
            shape = RoundedCornerShape(16.dp)
        ) {
            Column(Modifier.fillMaxWidth().padding(16.dp)) {
                Text("Home title", color = Ink, fontWeight = FontWeight.Bold)
                Text("Change the name shown only on your Home screen. The installed app name stays the same.", color = Muted, fontSize = 12.sp)
                Spacer(Modifier.height(8.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(homeTitle, modifier = Modifier.weight(1f), color = Ink, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    TextButton(onClick = onEditHomeTitle) { Text("Edit") }
                }
            }
        }
        Card(
            modifier = Modifier.fillMaxWidth().padding(16.dp),
            colors = CardDefaults.cardColors(containerColor = Color.White),
            shape = RoundedCornerShape(16.dp)
        ) {
            Column(Modifier.fillMaxWidth().padding(16.dp)) {
                Text("Accent theme", color = Ink, fontWeight = FontWeight.Bold)
                Text("Your selection is saved on this device and applied across the app's blue accent elements.", color = Muted, fontSize = 12.sp)
                listOf(
                    AppAccent.BLUE to "Classic Blue",
                    AppAccent.PURPLE to "Royal Purple",
                    AppAccent.TEAL to "Ocean Teal"
                ).forEach { (accent, label) ->
                    Row(
                        Modifier.fillMaxWidth().clickable { onAccentChange(accent) }.padding(vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        RadioButton(selected = selectedAccent == accent, onClick = { onAccentChange(accent) })
                        Spacer(Modifier.width(8.dp))
                        Text(label, color = Ink, fontWeight = FontWeight.Medium)
                    }
                }
            }
        }
        Card(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            colors = CardDefaults.cardColors(containerColor = Color.White),
            shape = RoundedCornerShape(16.dp)
        ) {
            Column(Modifier.fillMaxWidth().padding(16.dp)) {
                Text("Home header image", color = Ink, fontWeight = FontWeight.Bold)
                Text("Choose a photo for the cloud icon on your Home header.", color = Muted, fontSize = 12.sp)
                Spacer(Modifier.height(12.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(64.dp).clip(RoundedCornerShape(14.dp)).background(Color.White), contentAlignment = Alignment.Center) {
                        if (headerImageFile != null) {
                            AsyncImage(
                                model = coil.request.ImageRequest.Builder(context)
                                    .data(headerImageFile)
                                    .memoryCacheKey("home-header-image-$homeHeaderImageVersion")
                                    .diskCacheKey("home-header-image-$homeHeaderImageVersion")
                                    .crossfade(false)
                                    .build(),
                                contentDescription = "Current Home header image",
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.fillMaxSize()
                            )
                        } else {
                            Icon(Icons.Default.Cloud, null, tint = Blue, modifier = Modifier.size(30.dp))
                        }
                    }
                    Spacer(Modifier.width(14.dp))
                    Column(Modifier.weight(1f)) {
                        Text(if (headerImageFile != null) "Custom photo selected" else "Default cloud icon", color = Ink, fontWeight = FontWeight.Medium)
                        Text("Stored privately on this device", color = Muted, fontSize = 11.sp)
                    }
                }
                Spacer(Modifier.height(12.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = onChooseHomeHeaderImage) { Text("Choose photo") }
                    if (hasHomeHeaderImage) TextButton(onClick = onRemoveHomeHeaderImage) { Text("Remove photo") }
                }
                if (imageError != null) Text(imageError, color = MaterialTheme.colorScheme.error, fontSize = 12.sp)
            }
        }
    }
}

@Composable
private fun HomeTitleEditorDialog(
    title: String,
    error: String?,
    onTitleChange: (String) -> Unit,
    onDismiss: () -> Unit,
    onSave: () -> Unit,
    onReset: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Home title") },
        text = {
            Column {
                OutlinedTextField(
                    value = title,
                    onValueChange = onTitleChange,
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    label = { Text("Title") },
                    supportingText = { Text("${title.length}/24 characters") },
                    isError = error != null
                )
                if (error != null) {
                    Text(error, color = MaterialTheme.colorScheme.error, fontSize = 12.sp)
                }
            }
        },
        confirmButton = { TextButton(onClick = onSave) { Text("Save") } },
        dismissButton = {
            Row {
                TextButton(onClick = onReset) { Text("Reset") }
                TextButton(onClick = onDismiss) { Text("Cancel") }
            }
        }
    )
}

@Composable
private fun SettingsScreen(navigate: (String) -> Unit) {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        PageHeader("Settings", "Personalize your Habib Storage app")
        Column(Modifier.padding(16.dp)) {
            Card(colors = CardDefaults.cardColors(containerColor = Color.White), shape = RoundedCornerShape(18.dp)) {
                Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Surface(color = MaterialTheme.colorScheme.primaryContainer, shape = CircleShape) { Icon(Icons.Default.AccountCircle, null, tint = Blue, modifier = Modifier.padding(11.dp).size(30.dp)) }
                    Spacer(Modifier.width(12.dp))
                    Column { Text("Habib Storage User", color = Ink, fontWeight = FontWeight.Bold); Text("Personal Cloud Space", color = Muted, fontSize = 12.sp) }
                }
            }
            Spacer(Modifier.height(12.dp))
            val rows = listOf(
                "Storage Management" to Icons.Default.Storage,
                "Cloud Download Location" to Icons.Default.FolderOpen,
                "Backup & Sync" to Icons.Default.CloudUpload,
                "Cloud Accounts" to Icons.Default.Cloud,
                "Security & Privacy" to Icons.Default.Security,
                "Notifications" to Icons.Default.Notifications,
                "Appearance" to Icons.Default.Palette,
                "Installed App Backup" to Icons.Default.Apps,
                "Private Vault" to Icons.Default.Lock
            )
            rows.forEach { item ->
                Card(Modifier.fillMaxWidth().padding(bottom = 8.dp).clickable {
                    navigate(when (item.first) {
                        "Storage Management" -> "Storage Management"
                        "Cloud Download Location" -> "Cloud Download Location"
                        "Backup & Sync" -> "Backup"
                        "Cloud Accounts" -> "Cloud Accounts"
                        "Security & Privacy" -> "Security & Privacy"
                        "Notifications" -> "Notifications"
                        "Appearance" -> "Appearance"
                        "Installed App Backup" -> "Installed App Backup"
                        "Private Vault" -> "Private Vault"
                        else -> "Settings"
                    })
                }, colors = CardDefaults.cardColors(containerColor = Color.White), shape = RoundedCornerShape(14.dp)) {
                    Row(Modifier.padding(15.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(item.second, null, tint = Blue); Spacer(Modifier.width(12.dp))
                        Text(item.first, Modifier.weight(1f), color = Ink, fontWeight = FontWeight.Medium)
                        Icon(Icons.Default.ChevronRight, null, tint = Muted)
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
            Text("About Habib Storage • Version ${BuildConfig.VERSION_NAME}", color = Muted, fontSize = 11.sp, modifier = Modifier.fillMaxWidth(), textAlign = TextAlign.Center)
            Spacer(Modifier.height(18.dp))
            CrashReportSettingsSection()
        }
    }
}

@Composable
private fun CrashReportSettingsSection() {
    val context = LocalContext.current
    val logFile = remember(context) { File(context.noBackupFilesDir, "diagnostics.log") }
    var shareError by remember { mutableStateOf<String?>(null) }
    val hasReport = remember(logFile) { logFile.isFile && logFile.length() > 0L }

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = Color.White),
        shape = RoundedCornerShape(14.dp)
    ) {
        Column(Modifier.fillMaxWidth().padding(15.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.BugReport, contentDescription = null, tint = Blue)
                Spacer(Modifier.width(10.dp))
                Text("Crash Report", color = Ink, fontWeight = FontWeight.SemiBold)
            }
            Spacer(Modifier.height(6.dp))
            Text(
                if (hasReport) "A diagnostic report is saved on this device. You can share it with support."
                else "No crash report is saved yet. If the app crashes, a diagnostic report will be saved automatically.",
                color = Muted,
                fontSize = 12.sp
            )
            TextButton(
                enabled = hasReport,
                onClick = {
                    runCatching {
                        val report = logFile.readText().takeLast(512 * 1024)
                        val shareIntent = Intent(Intent.ACTION_SEND).apply {
                            type = "text/plain"
                            putExtra(Intent.EXTRA_SUBJECT, "Habib Storage Crash Report")
                            putExtra(Intent.EXTRA_TEXT, report)
                        }
                        context.startActivity(Intent.createChooser(shareIntent, "Share Crash Report"))
                        shareError = null
                    }.onFailure { failure ->
                        shareError = failure.message ?: "Could not share the crash report."
                    }
                }
            ) {
                Icon(Icons.Default.Share, contentDescription = null)
                Spacer(Modifier.width(6.dp))
                Text("Share Crash Report")
            }
            shareError?.let { Text(it, color = MaterialTheme.colorScheme.error, fontSize = 11.sp) }
        }
    }
}

@Composable
private fun ArchiveDocumentPreview(uri: Uri, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    var selectedEntry by remember(uri) { mutableStateOf<String?>(null) }
    var entriesError by remember(uri) { mutableStateOf<String?>(null) }
    val entries by produceState<List<Pair<String, Boolean>>?>(initialValue = null, uri) {
        entriesError = null
        value = withContext(kotlinx.coroutines.Dispatchers.IO) {
            runCatching {
                val result = mutableListOf<Pair<String, Boolean>>()
                var expanded = 0L
                context.contentResolver.openInputStream(uri)?.use { source ->
                    ZipInputStream(java.io.BufferedInputStream(source)).use { zip ->
                        var entry = zip.nextEntry
                        while (entry != null && result.size < 2000 && expanded <= 50L * 1024L * 1024L) {
                            val directory = entry.isDirectory || entry.name.endsWith("/")
                            result += entry.name to directory
                            if (!directory) {
                                val buffer = ByteArray(8192)
                                while (true) {
                                    val count = zip.read(buffer)
                                    if (count < 0) break
                                    expanded += count
                                    if (expanded > 50L * 1024L * 1024L) break
                                }
                            }
                            zip.closeEntry()
                            if (expanded > 50L * 1024L * 1024L) break
                            entry = zip.nextEntry
                        }
                    }
                } ?: error("Cannot open ZIP archive")
                result
            }.getOrElse { failure ->
                entriesError = failure.message ?: failure.javaClass.simpleName
                emptyList()
            }
        }
    }
    val selectedBytes by produceState<ByteArray?>(initialValue = null, uri, selectedEntry) {
        value = null
        val target = selectedEntry ?: return@produceState
        value = withContext(kotlinx.coroutines.Dispatchers.IO) {
            runCatching {
                val source = context.contentResolver.openInputStream(uri)
                    ?: error("Cannot open ZIP archive")
                source.use { input ->
                    ZipInputStream(java.io.BufferedInputStream(input)).use { zip ->
                        var entry = zip.nextEntry
                        var extracted: ByteArray? = null
                        while (entry != null) {
                            if (entry.name == target && !entry.isDirectory) {
                                val output = java.io.ByteArrayOutputStream()
                                val buffer = ByteArray(8192)
                                var total = 0
                                while (true) {
                                    val count = zip.read(buffer)
                                    if (count < 0) break
                                    total += count
                                    require(total <= 20 * 1024 * 1024) { "Entry exceeds the 20 MB preview limit" }
                                    output.write(buffer, 0, count)
                                }
                                extracted = output.toByteArray()
                                break
                            }
                            zip.closeEntry()
                            entry = zip.nextEntry
                        }
                        extracted ?: error("ZIP entry not found")
                    }
                }
            }.getOrNull()
        }
    }
    Column(modifier.fillMaxSize()) {
        if (selectedEntry != null) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = { selectedEntry = null }) { Text("← Archive contents", color = MaterialTheme.colorScheme.primary) }
            }
            if (selectedBytes == null) {
                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(color = MaterialTheme.colorScheme.primary)
                }
            } else {
                val extension = selectedEntry!!.substringAfterLast('.', "").lowercase()
                when {
                    extension in setOf("txt", "md", "csv", "log", "json", "xml", "html", "htm") -> {
                        val text = remember(selectedBytes) {
                            runCatching { selectedBytes!!.toString(Charsets.UTF_8) }.getOrDefault("Unable to decode text.")
                        }
                        Text(text.ifBlank { "This file is empty." }, color = Color.White,
                            modifier = Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp))
                    }
                    extension in setOf("png", "jpg", "jpeg", "webp", "gif") -> {
                        val bitmap = remember(selectedBytes) {
                            selectedBytes?.let { android.graphics.BitmapFactory.decodeByteArray(it, 0, it.size) }
                        }
                        if (bitmap != null) {
                            Image(bitmap.asImageBitmap(), contentDescription = selectedEntry,
                                modifier = Modifier.weight(1f).fillMaxWidth(), contentScale = ContentScale.Fit)
                        } else {
                            Text("This image could not be decoded.", color = Color.White, modifier = Modifier.padding(16.dp))
                        }
                    }
                    extension == "pdf" -> {
                        ArchivePdfEntryPreview(selectedBytes!!)
                    }
                    extension in setOf("doc", "docx", "xls", "xlsx", "ppt", "pptx", "rtf") -> {
                        ArchiveOfficeEntryPreview(selectedBytes!!, extension)
                    }
                    extension in setOf("mp3", "m4a", "aac", "wav", "ogg", "oga", "opus", "flac", "amr") -> {
                        ArchiveAudioEntryPreview(selectedBytes!!, extension, selectedEntry!!.substringAfterLast('/'))
                    }
                    extension in setOf("mp4", "3gp", "mkv", "webm") -> {
                        ArchiveVideoEntryPreview(selectedBytes!!, extension)
                    }
                    extension == "zip" -> ArchiveNestedZipEntryPreview(selectedBytes!!, 1)
                    else -> Text("This ZIP entry is selected, but its in-app preview format is not supported yet. Return to the archive or use Open with another app for the original ZIP.",
                        color = Color.White, modifier = Modifier.padding(16.dp))
                }
            }
        } else if (entries == null) {
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(color = MaterialTheme.colorScheme.primary)
            }
        } else if (entriesError != null) {
            Text("Unable to open ZIP archive: $entriesError", color = Color.White, modifier = Modifier.padding(16.dp))
        } else if (entries!!.isEmpty()) {
            Text("This ZIP archive is empty.", color = Color.White, modifier = Modifier.padding(16.dp))
        } else {
            Text("Archive contents • " + entries!!.size + " entries", color = Color.White,
                fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(16.dp))
            LazyColumn(Modifier.weight(1f).fillMaxWidth()) {
                items(entries!!.size, key = { index -> "$index:" + entries!![index].first }) { index ->
                    val item = entries!![index]
                    Row(
                        Modifier.fillMaxWidth()
                            .then(if (item.second) Modifier else Modifier.clickable { selectedEntry = item.first })
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(if (item.second) Icons.Default.Folder else Icons.Default.InsertDriveFile,
                            contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                        Text(item.first, color = Color.White, modifier = Modifier.padding(start = 12.dp).weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (!item.second) Icon(Icons.Default.ChevronRight, contentDescription = "Preview entry", tint = Color.LightGray)
                    }
                    HorizontalDivider(color = Color.White.copy(alpha = 0.12f))
                }
            }
            Text("Tap a text or image file to preview it. Individual entry preview is limited to 20 MB.",
                color = Color.LightGray, fontSize = 11.sp, modifier = Modifier.padding(12.dp))
        }
    }
}

@Composable
private fun ArchiveNestedZipEntryPreview(bytes: ByteArray, depth: Int) {
    var selected by remember(bytes) { mutableStateOf<String?>(null) }
    var entriesError by remember(bytes) { mutableStateOf<String?>(null) }
    val entries by produceState<List<Pair<String, Boolean>>?>(initialValue = null, bytes) {
        entriesError = null
        value = withContext(kotlinx.coroutines.Dispatchers.IO) {
            runCatching {
                val found = mutableListOf<Pair<String, Boolean>>()
                var expanded = 0L
                ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
                    var entry = zip.nextEntry
                    while (entry != null && found.size < 2000 && expanded <= 50L * 1024L * 1024L) {
                        val directory = entry.isDirectory || entry.name.endsWith("/")
                        found += entry.name to directory
                        if (!directory) {
                            val buffer = ByteArray(8192)
                            while (true) {
                                val count = zip.read(buffer)
                                if (count < 0) break
                                expanded += count
                                if (expanded > 50L * 1024L * 1024L) break
                            }
                        }
                        zip.closeEntry()
                        if (expanded > 50L * 1024L * 1024L) break
                        entry = zip.nextEntry
                    }
                }
                found
            }.getOrElse { failure ->
                entriesError = failure.message ?: failure.javaClass.simpleName
                emptyList()
            }
        }
    }
    val selectedBytes by produceState<ByteArray?>(initialValue = null, bytes, selected) {
        value = null
        val target = selected ?: return@produceState
        value = withContext(kotlinx.coroutines.Dispatchers.IO) {
            runCatching {
                ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
                    var entry = zip.nextEntry
                    var result: ByteArray? = null
                    while (entry != null) {
                        if (entry.name == target && !entry.isDirectory) {
                            val output = java.io.ByteArrayOutputStream()
                            val buffer = ByteArray(8192)
                            var size = 0
                            while (true) {
                                val count = zip.read(buffer)
                                if (count < 0) break
                                size += count
                                require(size <= 20 * 1024 * 1024) { "Nested ZIP entry exceeds preview limit" }
                                output.write(buffer, 0, count)
                            }
                            result = output.toByteArray()
                            break
                        }
                        zip.closeEntry()
                        entry = zip.nextEntry
                    }
                    result ?: error("Nested ZIP entry not found")
                }
            }.getOrNull()
        }
    }
    Column(Modifier.fillMaxSize()) {
        if (selected != null) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = { selected = null }) { Text("← Archive contents", color = MaterialTheme.colorScheme.primary) }
            }
            if (selectedBytes == null) {
                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(color = MaterialTheme.colorScheme.primary)
                }
            } else {
                val extension = selected!!.substringAfterLast('.', "").lowercase()
                when {
                    extension in setOf("txt", "md", "csv", "log", "json", "xml", "html", "htm") ->
                        Text(selectedBytes!!.toString(Charsets.UTF_8).ifBlank { "This file is empty." }, color = Color.White,
                            modifier = Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp))
                    extension in setOf("png", "jpg", "jpeg", "webp", "gif") -> {
                        val bitmap = remember(selectedBytes) { android.graphics.BitmapFactory.decodeByteArray(selectedBytes, 0, selectedBytes!!.size) }
                        if (bitmap != null) Image(bitmap.asImageBitmap(), contentDescription = selected,
                            modifier = Modifier.weight(1f).fillMaxWidth(), contentScale = ContentScale.Fit)
                        else Text("This image could not be decoded.", color = Color.White, modifier = Modifier.padding(16.dp))
                    }
                    extension == "pdf" -> ArchivePdfEntryPreview(selectedBytes!!)
                    extension in setOf("doc", "docx", "xls", "xlsx", "ppt", "pptx", "rtf") ->
                        ArchiveOfficeEntryPreview(selectedBytes!!, extension)
                    extension in setOf("mp3", "m4a", "aac", "wav", "ogg", "oga", "opus", "flac", "amr") ->
                        ArchiveAudioEntryPreview(selectedBytes!!, extension, selected!!.substringAfterLast('/'))
                    extension in setOf("mp4", "3gp", "mkv", "webm") -> ArchiveVideoEntryPreview(selectedBytes!!, extension)
                    extension == "zip" && depth < 3 -> ArchiveNestedZipEntryPreview(selectedBytes!!, depth + 1)
                    extension == "zip" -> Text("Nested ZIP preview is limited to 3 archive levels.", color = Color.White, modifier = Modifier.padding(16.dp))
                    else -> Text("In-app preview is not supported for this entry. You can return to the archive and use Open with another app.", color = Color.White, modifier = Modifier.padding(16.dp))
                }
            }
        } else if (entries == null) {
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(color = MaterialTheme.colorScheme.primary)
            }
        } else if (entriesError != null) {
            Text("Unable to open nested ZIP archive: $entriesError", color = Color.White, modifier = Modifier.padding(16.dp))
        } else if (entries!!.isEmpty()) {
            Text("This nested ZIP archive is empty.", color = Color.White, modifier = Modifier.padding(16.dp))
        } else {
            Text("Nested archive • ${entries!!.size} entries", color = Color.White, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(16.dp))
            LazyColumn(Modifier.weight(1f).fillMaxWidth()) {
                items(entries!!) { item ->
                    Row(Modifier.fillMaxWidth().then(if (item.second) Modifier else Modifier.clickable { selected = item.first })
                        .padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(if (item.second) Icons.Default.Folder else Icons.Default.InsertDriveFile, null, tint = MaterialTheme.colorScheme.primary)
                        Text(item.first, color = Color.White, modifier = Modifier.padding(start = 12.dp).weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (!item.second) Icon(Icons.Default.ChevronRight, "Preview entry", tint = Color.LightGray)
                    }
                    HorizontalDivider(color = Color.White.copy(alpha = 0.12f))
                }
            }
            Text("Nested ZIP preview supports up to 3 archive levels; each entry is limited to 20 MB.", color = Color.LightGray,
                fontSize = 11.sp, modifier = Modifier.padding(12.dp))
        }
    }
}

@Composable
private fun ArchiveAudioEntryPreview(bytes: ByteArray, extension: String, displayName: String) {
    val context = LocalContext.current
    val tempFile by produceState<java.io.File?>(initialValue = null, bytes, extension) {
        value = withContext(kotlinx.coroutines.Dispatchers.IO) {
            runCatching {
                java.io.File.createTempFile("habib_zip_audio_", ".$extension", context.cacheDir).also { it.writeBytes(bytes) }
            }.getOrNull()
        }
    }
    DisposableEffect(tempFile) { onDispose { tempFile?.delete() } }
    var player by remember(tempFile) { mutableStateOf<MediaPlayer?>(null) }
    var prepared by remember(tempFile) { mutableStateOf(false) }
    var playing by remember(tempFile) { mutableStateOf(false) }
    var duration by remember(tempFile) { mutableIntStateOf(0) }
    var position by remember(tempFile) { mutableIntStateOf(0) }
    var failed by remember(tempFile) { mutableStateOf(false) }

    DisposableEffect(tempFile) {
        val file = tempFile
        if (file == null) return@DisposableEffect onDispose { }
        val media = MediaPlayer()
        player = media
        try {
            media.setDataSource(file.absolutePath)
            media.setOnPreparedListener { duration = it.duration.coerceAtLeast(0); prepared = true }
            media.setOnCompletionListener { playing = false; position = duration }
            media.setOnErrorListener { _, _, _ -> failed = true; playing = false; true }
            media.prepareAsync()
        } catch (_: Exception) { failed = true }
        onDispose {
            runCatching { if (media.isPlaying) media.stop() }
            media.release()
            player = null
        }
    }
    LaunchedEffect(player, prepared, playing) {
        while (prepared && playing) {
            position = runCatching { player?.currentPosition ?: position }.getOrDefault(position)
            kotlinx.coroutines.delay(400)
        }
    }
    fun time(ms: Int) = String.format(java.util.Locale.US, "%d:%02d", ms.coerceAtLeast(0) / 60000, (ms.coerceAtLeast(0) / 1000) % 60)
    Column(Modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
        Icon(Icons.Default.AudioFile, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(72.dp))
        Spacer(Modifier.height(14.dp))
        Text(displayName, color = Color.White, textAlign = TextAlign.Center, maxLines = 2, overflow = TextOverflow.Ellipsis)
        Spacer(Modifier.height(20.dp))
        when {
            tempFile == null -> CircularProgressIndicator(color = MaterialTheme.colorScheme.primary)
            failed -> Text("Unable to play this audio entry. The format may not be supported by this device.", color = Color(0xFFFFB4AB), textAlign = TextAlign.Center)
            !prepared -> CircularProgressIndicator(color = MaterialTheme.colorScheme.primary)
            else -> {
                Slider(value = position.coerceIn(0, duration.coerceAtLeast(1)).toFloat(), onValueChange = {
                    position = it.toInt()
                    runCatching { player?.seekTo(position) }
                }, valueRange = 0f..duration.coerceAtLeast(1).toFloat(), enabled = duration > 0)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(time(position), color = Color.LightGray, fontSize = 12.sp)
                    Text(time(duration), color = Color.LightGray, fontSize = 12.sp)
                }
                Spacer(Modifier.height(12.dp))
                FilledIconButton(onClick = {
                    runCatching {
                        val active = player ?: return@runCatching
                        if (active.isPlaying) { active.pause(); playing = false }
                        else {
                            if (position >= duration && duration > 0) { active.seekTo(0); position = 0 }
                            active.start(); playing = true
                        }
                    }.onFailure { failed = true }
                }, enabled = prepared, modifier = Modifier.size(60.dp)) {
                    Icon(if (playing) Icons.Default.Pause else Icons.Default.PlayArrow, if (playing) "Pause" else "Play", modifier = Modifier.size(34.dp))
                }
            }
        }
    }
}

@Composable
private fun ArchiveVideoEntryPreview(bytes: ByteArray, extension: String) {
    val context = LocalContext.current
    val tempFile by produceState<java.io.File?>(initialValue = null, bytes, extension) {
        value = withContext(kotlinx.coroutines.Dispatchers.IO) {
            runCatching {
                java.io.File.createTempFile("habib_zip_video_", ".$extension", context.cacheDir).also { it.writeBytes(bytes) }
            }.getOrNull()
        }
    }
    DisposableEffect(tempFile) { onDispose { tempFile?.delete() } }
    var videoView by remember(tempFile) { mutableStateOf<VideoView?>(null) }
    var seekHint by remember(tempFile) { mutableStateOf("") }
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        if (tempFile == null) {
            CircularProgressIndicator(color = MaterialTheme.colorScheme.primary)
        } else {
            AndroidView(
                modifier = Modifier.fillMaxSize().pointerInput(videoView) {
                    detectTapGestures(onDoubleTap = { point ->
                        val view = videoView ?: return@detectTapGestures
                        val delta = if (point.x < size.width / 2f) -5000 else 5000
                        val target = (view.currentPosition + delta).coerceAtLeast(0)
                        view.seekTo(target)
                        seekHint = if (delta < 0) "−5 seconds" else "+5 seconds"
                    })
                },
                factory = { ctx ->
                    VideoView(ctx).apply {
                        videoView = this
                        val controller = MediaController(ctx)
                        controller.setAnchorView(this)
                        setMediaController(controller)
                        setVideoPath(tempFile!!.absolutePath)
                        setOnPreparedListener { it.isLooping = false; start() }
                        setOnErrorListener { _, _, _ -> seekHint = "Unable to play this video on this device"; true }
                    }
                },
                update = { view -> if (view.tag != tempFile!!.absolutePath) { view.tag = tempFile!!.absolutePath; view.setVideoPath(tempFile!!.absolutePath) } }
            )
            if (seekHint.isNotBlank()) {
                Text(seekHint, color = Color.White, modifier = Modifier.align(Alignment.TopCenter).padding(16.dp)
                    .background(Color.Black.copy(alpha = 0.65f), RoundedCornerShape(10.dp)).padding(horizontal = 12.dp, vertical = 7.dp))
            }
        }
    }
    DisposableEffect(videoView) {
        onDispose { runCatching { videoView?.stopPlayback() }; videoView = null }
    }
}

@Composable
private fun ArchivePdfEntryPreview(bytes: ByteArray) {
    val context = LocalContext.current
    val tempFile by produceState<java.io.File?>(initialValue = null, bytes) {
        value = withContext(kotlinx.coroutines.Dispatchers.IO) {
            runCatching {
                java.io.File.createTempFile("habib_zip_pdf_", ".pdf", context.cacheDir).also { file ->
                    file.writeBytes(bytes)
                }
            }.getOrNull()
        }
    }
    DisposableEffect(tempFile) {
        onDispose { tempFile?.delete() }
    }
    val pageCount by produceState(initialValue = 0, tempFile) {
        value = withContext(kotlinx.coroutines.Dispatchers.IO) {
            val file = tempFile ?: return@withContext 0
            runCatching {
                android.os.ParcelFileDescriptor.open(file, android.os.ParcelFileDescriptor.MODE_READ_ONLY).use { descriptor ->
                    PdfRenderer(descriptor).use { it.pageCount }
                }
            }.getOrDefault(-1)
        }
    }
    when {
        tempFile == null || pageCount == 0 -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            CircularProgressIndicator(color = MaterialTheme.colorScheme.primary)
        }
        pageCount < 0 -> Text("Unable to render this PDF entry. It may be damaged or encrypted.", color = Color.White, modifier = Modifier.padding(16.dp))
        else -> LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            items(pageCount) { pageIndex ->
                val bitmap by produceState<Bitmap?>(initialValue = null, tempFile, pageIndex) {
                    value = withContext(kotlinx.coroutines.Dispatchers.IO) {
                        runCatching {
                            android.os.ParcelFileDescriptor.open(tempFile!!, android.os.ParcelFileDescriptor.MODE_READ_ONLY).use { descriptor ->
                                PdfRenderer(descriptor).use { renderer ->
                                    renderer.openPage(pageIndex).use { page ->
                                        val width = 1200
                                        val height = (page.height * (width.toFloat() / page.width)).toInt().coerceAtLeast(1)
                                        Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also {
                                            page.render(it, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                                        }
                                    }
                                }
                            }
                        }.getOrNull()
                    }
                }
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    bitmap?.let { Image(it.asImageBitmap(), contentDescription = "PDF page ${pageIndex + 1}", modifier = Modifier.fillMaxWidth(), contentScale = ContentScale.Fit) }
                        ?: Box(Modifier.fillMaxWidth().height(160.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator(color = MaterialTheme.colorScheme.primary) }
                    Text("Page ${pageIndex + 1} of $pageCount", color = Color.LightGray, fontSize = 11.sp)
                }
            }
        }
    }
}

@Composable
private fun ArchiveOfficeEntryPreview(bytes: ByteArray, extension: String) {
    val preview by produceState<String?>(initialValue = null, bytes, extension) {
        value = withContext(kotlinx.coroutines.Dispatchers.IO) {
            runCatching { readArchiveOfficeText(bytes, extension) }
                .getOrElse { "Unable to preview this Office entry. The file may be damaged, encrypted, or unsupported. You can open the original ZIP with another app." }
        }
    }
    if (preview == null) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator(color = MaterialTheme.colorScheme.primary) }
    } else {
        Text(preview!!, color = Color.White, modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp))
    }
}

private fun readArchiveOfficeText(bytes: ByteArray, extension: String): String {
    if (extension in setOf("doc", "xls", "ppt")) {
        val extractor = org.apache.poi.extractor.ExtractorFactory.createExtractor(ByteArrayInputStream(bytes))
        return extractor.use { it.text }.take(1_000_000).ifBlank { "This Office file contains no readable text." }
    }
    if (extension == "rtf") {
        return bytes.toString(Charsets.UTF_8)
            .replace(Regex("(?i)\\\\par[d]?\\\\b"), "\\n")
            .replace(Regex("\\\\'[0-9a-fA-F]{2}"), " ")
            .replace(Regex("\\\\[a-zA-Z]+-?\\\\d* ?"), "")
            .replace(Regex("[{}]"), "").take(1_000_000)
            .ifBlank { "This RTF file contains no readable text." }
    }
    val relevant = mutableListOf<Pair<String, ByteArray>>()
    ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
        var entry = zip.nextEntry
        var total = 0
        while (entry != null && relevant.size < 300) {
            val name = entry.name
            val include = !entry.isDirectory && name.endsWith(".xml") && (
                name == "word/document.xml" || name == "xl/sharedStrings.xml" ||
                name.startsWith("xl/worksheets/sheet") || name.matches(Regex("ppt/slides/slide\\\\d+\\\\.xml"))
            )
            if (include) {
                val output = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                while (true) {
                    val count = zip.read(buffer)
                    if (count < 0) break
                    total += count
                    require(total <= 12 * 1024 * 1024) { "Office XML preview exceeds safety limit" }
                    output.write(buffer, 0, count)
                }
                relevant += name to output.toByteArray()
            }
            zip.closeEntry()
            entry = zip.nextEntry
        }
    }
    require(relevant.isNotEmpty()) { "No supported Office content found" }
    return relevant.sortedBy { it.first }.joinToString("\\n\\n") { (name, xml) ->
        val parser = Xml.newPullParser()
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true)
        parser.setInput(ByteArrayInputStream(xml), "UTF-8")
        val text = StringBuilder()
        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.TEXT) text.append(parser.text ?: "")
            event = parser.next()
        }
        val label = when {
            name == "word/document.xml" -> "WORD DOCUMENT"
            name.startsWith("ppt/slides/") -> name.substringAfterLast("/")
            name.startsWith("xl/worksheets/") -> name.substringAfterLast("/")
            else -> name.substringAfterLast("/")
        }
        "$label\\n${text.toString().trim()}"
    }.take(1_000_000).ifBlank { "This Office file contains no readable text." }
}

@Composable
private fun AudioDocumentPreview(uri: Uri, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    var player by remember(uri) { mutableStateOf<MediaPlayer?>(null) }
    var prepared by remember(uri) { mutableStateOf(false) }
    var isPlaying by remember(uri) { mutableStateOf(false) }
    var duration by remember(uri) { mutableIntStateOf(0) }
    var position by remember(uri) { mutableIntStateOf(0) }
    var playbackError by remember(uri) { mutableStateOf(false) }

    DisposableEffect(uri) {
        val mediaPlayer = MediaPlayer()
        player = mediaPlayer
        try {
            mediaPlayer.setDataSource(context, uri)
            mediaPlayer.setOnPreparedListener {
                duration = it.duration.coerceAtLeast(0)
                prepared = true
            }
            mediaPlayer.setOnCompletionListener {
                isPlaying = false
                position = duration
            }
            mediaPlayer.setOnErrorListener { _, _, _ ->
                playbackError = true
                isPlaying = false
                true
            }
            mediaPlayer.prepareAsync()
        } catch (_: Exception) {
            playbackError = true
        }
        onDispose {
            runCatching { mediaPlayer.stop() }
            mediaPlayer.release()
            player = null
        }
    }

    LaunchedEffect(player, prepared, isPlaying) {
        while (prepared && isPlaying) {
            position = player?.currentPosition?.coerceAtLeast(0) ?: position
            kotlinx.coroutines.delay(400)
        }
    }

    fun timeLabel(milliseconds: Int): String {
        val totalSeconds = (milliseconds / 1000).coerceAtLeast(0)
        return String.format(java.util.Locale.US, "%d:%02d", totalSeconds / 60, totalSeconds % 60)
    }

    Column(
        modifier = modifier.fillMaxSize().padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Icon(Icons.Default.AudioFile, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(76.dp))
        Spacer(Modifier.height(18.dp))
        Text(uri.lastPathSegment?.substringAfterLast('/') ?: "Audio file", color = Color.White, textAlign = TextAlign.Center, maxLines = 2, overflow = TextOverflow.Ellipsis)
        Spacer(Modifier.height(22.dp))
        when {
            playbackError -> Text("Unable to play this audio file. Try Open with another app.", color = Color(0xFFFFB4AB), textAlign = TextAlign.Center)
            !prepared -> CircularProgressIndicator(color = MaterialTheme.colorScheme.primary)
            else -> {
                Slider(
                    value = position.coerceIn(0, duration.coerceAtLeast(1)).toFloat(),
                    onValueChange = { value ->
                        position = value.toInt()
                        player?.seekTo(position)
                    },
                    valueRange = 0f..duration.coerceAtLeast(1).toFloat(),
                    enabled = duration > 0
                )
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(timeLabel(position), color = Color.LightGray, fontSize = 12.sp)
                    Text(timeLabel(duration), color = Color.LightGray, fontSize = 12.sp)
                }
                Spacer(Modifier.height(12.dp))
                FilledIconButton(
                    onClick = {
                        val activePlayer = player ?: return@FilledIconButton
                        runCatching {
                            if (activePlayer.isPlaying) {
                                activePlayer.pause()
                                isPlaying = false
                            } else {
                                if (position >= duration && duration > 0) {
                                    activePlayer.seekTo(0)
                                    position = 0
                                }
                                activePlayer.start()
                                isPlaying = true
                            }
                        }.onFailure { playbackError = true }
                    },
                    enabled = prepared,
                    modifier = Modifier.size(60.dp)
                ) {
                    Icon(
                        if (isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                        contentDescription = if (isPlaying) "Pause audio" else "Play audio",
                        modifier = Modifier.size(34.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun OfficeDocumentPreview(uri: Uri, extension: String, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val preview by produceState<String?>(initialValue = null, uri, extension) {
        value = withContext(kotlinx.coroutines.Dispatchers.IO) {
            runCatching { readOfficeDocumentPreview(context, uri, extension) }
                .getOrElse { "Unable to preview this Office file. The file may be damaged, encrypted, or use an unsupported feature.\\n\\nYou can choose Open with another app to view the original file." }
        }
    }
    if (preview == null) {
        Box(modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            CircularProgressIndicator(color = Color.White)
        }
    } else {
        Text(
            preview!!,
            color = Color.White,
            modifier = modifier.fillMaxWidth()
                .verticalScroll(rememberScrollState()).padding(16.dp)
        )
    }
}

private fun readOfficeDocumentPreview(
    context: android.content.Context,
    uri: Uri,
    extension: String
): String {
    if (extension in setOf("doc", "xls", "ppt")) {
        val source = context.contentResolver.openInputStream(uri)
            ?: error("Cannot open legacy Office file")
        val extracted: String = source.use { raw ->
            java.io.BufferedInputStream(raw).use { input ->
                val extractor: org.apache.poi.extractor.POITextExtractor =
                    org.apache.poi.extractor.ExtractorFactory.createExtractor(input)
                extractor.use { textExtractor -> textExtractor.text }
            }
        }
        return extracted.take(1_000_000)
            .ifBlank { "This Office file contains no readable text." }
    }

    if (extension == "rtf") {
        val raw = context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
            ?: error("Cannot open RTF")
        return raw.replace(Regex("(?i)\\\\par[d]?\\b"), "\\n")
            .replace(Regex("\\\\'[0-9a-fA-F]{2}"), " ")
            .replace(Regex("\\\\[a-zA-Z]+-?\\d* ?"), "")
            .replace(Regex("[{}]"), "")
            .replace(Regex("\\n{3,}"), "\\n\\n")
            .take(1_000_000)
            .ifBlank { "This RTF file contains no readable text." }
    }

    val entries = linkedMapOf<String, ByteArray>()
    context.contentResolver.openInputStream(uri)?.use { input ->
        ZipInputStream(input).use { zip ->
            var item = zip.nextEntry
            while (item != null) {
                if (!item.isDirectory && (
                    item.name == "word/document.xml" ||
                    item.name == "xl/sharedStrings.xml" ||
                    item.name.startsWith("xl/worksheets/sheet") && item.name.endsWith(".xml") ||
                    item.name.matches(Regex("ppt/slides/slide\\d+\\.xml"))
                )) {
                    val output = java.io.ByteArrayOutputStream()
                    val buffer = ByteArray(8192)
                    var total = 0
                    while (true) {
                        val count = zip.read(buffer)
                        if (count <= 0) break
                        total += count
                        if (total > 4 * 1024 * 1024) break
                        output.write(buffer, 0, count)
                    }
                    entries[item.name] = output.toByteArray()
                }
                zip.closeEntry()
                item = zip.nextEntry
            }
        }
    } ?: error("Cannot open Office file")

    fun xmlTexts(bytes: ByteArray, paragraphBreaks: Boolean = true): List<String> {
        val parser = Xml.newPullParser()
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true)
        parser.setInput(ByteArrayInputStream(bytes), "UTF-8")
        val result = mutableListOf<String>()
        val current = StringBuilder()
        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.TEXT -> current.append(parser.text ?: "")
                XmlPullParser.END_TAG -> {
                    val tag = parser.name ?: ""
                    if (paragraphBreaks && (tag == "p" || tag == "row")) {
                        val line = current.toString().trim()
                        if (line.isNotEmpty()) result += line
                        current.clear()
                    }
                }
            }
            event = parser.next()
        }
        val tail = current.toString().trim()
        if (tail.isNotEmpty()) result += tail
        return result
    }

    return when (extension) {
        "docx" -> {
            val bytes = entries["word/document.xml"] ?: error("DOCX document content not found")
            xmlTexts(bytes).joinToString("\\n")
                .ifBlank { "This Word document contains no readable text." }
        }
        "pptx" -> {
            val slides = entries.keys.filter { it.matches(Regex("ppt/slides/slide\\d+\\.xml")) }
                .sortedBy { it.substringAfterLast("slide").substringBefore(".").toIntOrNull() ?: Int.MAX_VALUE }
            if (slides.isEmpty()) error("No PowerPoint slides found")
            slides.mapIndexed { index, name ->
                val text = xmlTexts(entries[name]!!).joinToString("\\n")
                "SLIDE ${index + 1}\\n${text.ifBlank { "(No readable text on this slide)" }}"
            }.joinToString("\\n\\n")
        }
        "xlsx" -> {
            val shared = entries["xl/sharedStrings.xml"]?.let { bytes ->
                val parser = Xml.newPullParser()
                parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true)
                parser.setInput(ByteArrayInputStream(bytes), "UTF-8")
                val strings = mutableListOf<String>()
                val current = StringBuilder()
                var event = parser.eventType
                while (event != XmlPullParser.END_DOCUMENT) {
                    when (event) {
                        XmlPullParser.START_TAG -> if (parser.name == "si") current.clear()
                        XmlPullParser.TEXT -> current.append(parser.text ?: "")
                        XmlPullParser.END_TAG -> if (parser.name == "si") strings += current.toString()
                    }
                    event = parser.next()
                }
                strings
            } ?: emptyList()
            val sheets = entries.keys.filter { it.startsWith("xl/worksheets/sheet") && it.endsWith(".xml") }
                .sortedBy { it.substringAfter("sheet").substringBefore(".").toIntOrNull() ?: Int.MAX_VALUE }
            if (sheets.isEmpty()) error("No spreadsheet worksheets found")
            sheets.mapIndexed { index, name ->
                val parser = Xml.newPullParser()
                parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true)
                parser.setInput(ByteArrayInputStream(entries[name]!!), "UTF-8")
                val lines = mutableListOf<String>()
                val row = mutableListOf<String>()
                var cellType = ""
                var value = ""
                var inValue = false
                var event = parser.eventType
                while (event != XmlPullParser.END_DOCUMENT) {
                    when (event) {
                        XmlPullParser.START_TAG -> when (parser.name) {
                            "row" -> row.clear()
                            "c" -> { cellType = parser.getAttributeValue(null, "t") ?: ""; value = "" }
                            "v", "t" -> inValue = true
                        }
                        XmlPullParser.TEXT -> if (inValue) value += parser.text ?: ""
                        XmlPullParser.END_TAG -> when (parser.name) {
                            "v", "t" -> inValue = false
                            "c" -> {
                                val cell = if (cellType == "s") shared.getOrNull(value.toIntOrNull() ?: -1) ?: "" else value
                                row += cell
                            }
                            "row" -> if (row.any { it.isNotBlank() }) lines += row.joinToString(" | ")
                        }
                    }
                    event = parser.next()
                }
                "SHEET ${index + 1}\\n" + lines.joinToString("\\n").ifBlank { "(No readable cell data)" }
            }.joinToString("\\n\\n")
        }
        else -> error("Unsupported Office format")
    }.take(1_000_000)
}