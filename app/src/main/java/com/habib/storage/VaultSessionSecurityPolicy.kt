package com.habib.storage

/**
 * Security rules for an unlocked Vault session.
 *
 * Picker time is measured with elapsedRealtime so wall-clock changes cannot
 * extend the grace period. The timeout is applied to both selection and cancel/back.
 */
internal data class VaultUnlockAttemptContext(
    val startedAtElapsedRealtime: Long,
    val screenOffGeneration: Int,
    /** False when pending-import deadline evidence was lost: the
     * selection is rejected with neutral wording, never a guessed
     * ten-minute cause, and no fresh session is locked for it. */
    val evidenceKnown: Boolean = true
)

/** Truthful picker expiry cause; UNKNOWN when evidence cannot prove one. */
internal enum class PickerExpiryCause { SCREEN_OFF, TIMEOUT, PROCESS_DEATH, UNKNOWN }

internal object VaultSessionSecurityPolicy {
    const val PICKER_TIMEOUT_MILLIS = 10L * 60L * 1000L

    /**
     * Every picker/consent kind used by production code. Each entry is a
     * distinct Android ActivityResult launcher (or a distinct operation on a
     * shared launcher) and must keep its own stable identity so a callback
     * for one operation can never consume another operation's token.
     */
    val externalPickerKinds: Set<String> = setOf(
        "device-folder-browser",
        "device-gallery-permission",
        "device-gallery-trash",
        "device-gallery-rename",
        "device-gallery-vault-move",
        "device-gallery-folder",
        "download-location-folder",
        "installed-app-export",
        "private-vault-files",
        "private-vault-phone-folder",
        "private-vault-recovery-backup",
        "private-vault-recovery-restore",
        "private-vault-local-recovery-folder",
        "private-vault-copy-permission",
        "private-vault-move-permission",
        "private-vault-source-delete",
        "telegram-notification-permission",
        "telegram-upload-files",
        "telegram-recovery-export",
        "telegram-recovery-import"
    )

    /** Stable identity for each distinct Android ActivityResult launcher. */
    fun externalPickerLauncherId(pickerKind: String): String? = when (pickerKind) {
        "device-folder-browser" -> "launcher:device-folder-browser"
        "device-gallery-permission" -> "launcher:device-gallery-permission"
        "device-gallery-trash" -> "launcher:device-gallery-trash"
        "device-gallery-rename" -> "launcher:device-gallery-rename"
        "device-gallery-vault-move" -> "launcher:device-gallery-vault-move"
        "device-gallery-folder" -> "launcher:device-gallery-folder"
        // Legacy kind persisted by older builds; kept only so a restored
        // session is recognised (and rejected as expired) instead of being
        // silently dropped. No production caller launches it any more.
        "device-gallery-consent" -> "launcher:device-gallery-consent-legacy"
        "download-location-folder" -> "launcher:download-location-folder"
        "installed-app-export" -> "launcher:installed-app-export"
        "private-vault-files" -> "launcher:private-vault-documents"
        "private-vault-phone-folder" -> "launcher:private-vault-phone-folder"
        "private-vault-recovery-backup" -> "launcher:private-vault-recovery-backup"
        "private-vault-recovery-restore" -> "launcher:private-vault-recovery-restore"
        "private-vault-local-recovery-folder" -> "launcher:private-vault-local-recovery-folder"
        "private-vault-copy-permission" -> "launcher:private-vault-copy-permission"
        "private-vault-move-permission" -> "launcher:private-vault-move-permission"
        "private-vault-source-delete" -> "launcher:private-vault-source-delete"
        "telegram-notification-permission" -> "launcher:telegram-notification-permission"
        "telegram-upload-files" -> "launcher:telegram-upload-files"
        "telegram-recovery-export" -> "launcher:telegram-recovery-export"
        "telegram-recovery-import" -> "launcher:telegram-recovery-import"
        else -> null
    }

    /** Only the exact token, launcher identity and picker kind may consume a result. */
    fun matchesExternalPickerToken(
        storedToken: String?,
        expectedToken: String?,
        storedPickerKind: String?,
        expectedPickerKind: String,
        storedLauncherId: String?,
        expectedLauncherId: String?
    ): Boolean = !storedToken.isNullOrBlank() &&
        storedToken == expectedToken &&
        !expectedPickerKind.isBlank() &&
        storedPickerKind == expectedPickerKind &&
        !expectedLauncherId.isNullOrBlank() &&
        storedLauncherId == expectedLauncherId

    /**
     * An outstanding picker owns the single ActivityResult slot until its own
     * callback arrives. Even an expired session is not reclaimed in the same
     * process: its late callback reads the caller's current token variable,
     * so relaunching first would let the old result consume the new token.
     * The only reclaimable case is an expired session restored after the
     * process died, whose callback was either redelivered on recreation or
     * will never arrive.
     */
    fun shouldRejectNewExternalPicker(
        hasOutstandingPicker: Boolean,
        previousSessionExpired: Boolean,
        previousSessionRestoredAfterProcessDeath: Boolean = false
    ): Boolean = hasOutstandingPicker &&
        !(previousSessionExpired && previousSessionRestoredAfterProcessDeath)

    fun hasPickerTimedOut(startedAtElapsedRealtime: Long, nowElapsedRealtime: Long): Boolean =
        startedAtElapsedRealtime > 0L &&
            (nowElapsedRealtime < startedAtElapsedRealtime ||
                nowElapsedRealtime - startedAtElapsedRealtime >= PICKER_TIMEOUT_MILLIS)

    fun shouldLockOnScreenOff(isVaultUnlocked: Boolean): Boolean = isVaultUnlocked

    /**
     * Build the exact context passed to the real password-open flow. Reuse a picker
     * deadline only while selected imports are still pending; a plain unlock after
     * screen-off must start with a fresh monotonic timestamp and live generation.
     */
    fun createUnlockAttemptContext(
        nowElapsedRealtime: Long,
        currentScreenOffGeneration: Int,
        hasPendingImports: Boolean,
        pendingImportStartedAt: Long,
        pendingImportScreenOffGeneration: Int
    ): VaultUnlockAttemptContext = if (hasPendingImports && pendingImportStartedAt > 0L) {
        VaultUnlockAttemptContext(pendingImportStartedAt, pendingImportScreenOffGeneration)
    } else if (hasPendingImports) {
        // Fail closed without a sentinel timestamp: a pending selection
        // whose original deadline evidence was lost must never receive a
        // fresh ten-minute window, and its cause is explicitly unknown.
        VaultUnlockAttemptContext(
            0L, pendingImportScreenOffGeneration, evidenceKnown = false
        )
    } else {
        VaultUnlockAttemptContext(nowElapsedRealtime, currentScreenOffGeneration)
    }

    /** A configured Vault must request its own password after any observed screen-off,
     * including when the Activity/App Lock gate recreated the already-locked screen. */
    fun shouldPromptForPasswordAfterScreenOff(hasVault: Boolean, screenOffGeneration: Int): Boolean =
        hasVault && screenOffGeneration > 0

    /** Expired picker results must never be carried into a later password submission. */
    fun shouldKeepSelectedPickerUris(expired: Boolean): Boolean = !expired

    /** Locked pending imports must be discarded when their originating screen-off generation changes. */
    fun shouldInvalidatePendingImportAfterScreenOff(
        hasPendingImports: Boolean,
        pendingScreenOffGeneration: Int,
        currentScreenOffGeneration: Int
    ): Boolean = hasPendingImports &&
        shouldLockAfterOperation(pendingScreenOffGeneration, currentScreenOffGeneration)

    /** A picker result is stale after its deadline or any screen-off during the dialog. */
    fun shouldRejectPickerResult(
        startedAtElapsedRealtime: Long,
        nowElapsedRealtime: Long,
        screenOffGenerationAtStart: Int,
        currentScreenOffGeneration: Int
    ): Boolean = hasPickerTimedOut(startedAtElapsedRealtime, nowElapsedRealtime) ||
        shouldLockAfterOperation(screenOffGenerationAtStart, currentScreenOffGeneration)


    /** External Android picker watchdog expiry remains authoritative until its callback. */
    fun shouldRejectExternalPickerResult(
        startedAtElapsedRealtime: Long,
        nowElapsedRealtime: Long,
        expiredByWatchdog: Boolean,
        screenOffGenerationAtStart: Int,
        currentScreenOffGeneration: Int
    ): Boolean = expiredByWatchdog || shouldRejectPickerResult(
        startedAtElapsedRealtime,
        nowElapsedRealtime,
        screenOffGenerationAtStart,
        currentScreenOffGeneration
    )

    /**
     * The picker watchdog always marks its picker expired, but it may
     * lock the app only when no fresh unlock happened since it was
     * scheduled; a user who already unlocked again must not be locked
     * by the stale watchdog.
     */
    fun shouldWatchdogLockApp(
        unlockGenerationAtSchedule: Int,
        currentUnlockGeneration: Int
    ): Boolean = unlockGenerationAtSchedule != UNKNOWN_UNLOCK_GENERATION &&
        unlockGenerationAtSchedule == currentUnlockGeneration

    /** Generation value meaning "evidence unknown": never locks. */
    const val UNKNOWN_UNLOCK_GENERATION = -1

    fun watchdogUnlockGenerationBaseline(
        currentUnlockGeneration: Int,
        appUnlockedAtSchedule: Boolean,
        restoredPicker: Boolean
    ): Int = if (restoredPicker) {
        // A restored picker's watchdog has no trustworthy binding to the
        // session that launched it: expiry marks the picker expired but
        // must never lock the fresh unlock that follows recreation.
        UNKNOWN_UNLOCK_GENERATION
    } else if (!appUnlockedAtSchedule) {
        UNKNOWN_UNLOCK_GENERATION
    } else {
        currentUnlockGeneration
    }

    /**
     * Watchdog may lock only when BOTH the App and Vault unlock
     * generations captured at picker launch still match; unknown or
     * mismatched evidence marks the picker expired without locking a
     * fresh session.
     */
    fun shouldWatchdogLockApp(
        appGenerationAtLaunch: Int,
        currentAppGeneration: Int,
        vaultGenerationAtLaunch: Int,
        currentVaultGeneration: Int
    ): Boolean = appGenerationAtLaunch != UNKNOWN_UNLOCK_GENERATION &&
        vaultGenerationAtLaunch != UNKNOWN_UNLOCK_GENERATION &&
        appGenerationAtLaunch == currentAppGeneration &&
        vaultGenerationAtLaunch == currentVaultGeneration

    /**
     * Cause only from token-bound evidence: TIMEOUT requires a known
     * started-at that actually timed out; anything unproven is UNKNOWN
     * (neutral "expired or was interrupted" wording).
     */
    fun pickerExpiryCause(
        processDeath: Boolean,
        screenOff: Boolean,
        startedAtElapsedRealtime: Long,
        nowElapsedRealtime: Long,
        evidenceKnown: Boolean = true
    ): PickerExpiryCause = when {
        !evidenceKnown -> PickerExpiryCause.UNKNOWN
        processDeath -> PickerExpiryCause.PROCESS_DEATH
        screenOff -> PickerExpiryCause.SCREEN_OFF
        startedAtElapsedRealtime > 0L &&
            hasPickerTimedOut(startedAtElapsedRealtime, nowElapsedRealtime) ->
            PickerExpiryCause.TIMEOUT
        else -> PickerExpiryCause.UNKNOWN
    }

    /** A long operation must not reopen a Vault after the phone screen was turned off. */
    fun shouldLockAfterOperation(
        screenOffGenerationAtStart: Int,
        currentScreenOffGeneration: Int
    ): Boolean = currentScreenOffGeneration != screenOffGenerationAtStart
}
