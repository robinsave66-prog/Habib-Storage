package com.habib.storage

/**
 * Security rules for an unlocked Vault session.
 *
 * Picker time is measured with elapsedRealtime so wall-clock changes cannot
 * extend the grace period. The timeout is applied to both selection and cancel/back.
 */
internal data class VaultUnlockAttemptContext(
    val startedAtElapsedRealtime: Long,
    val screenOffGeneration: Int
)

internal object VaultSessionSecurityPolicy {
    const val PICKER_TIMEOUT_MILLIS = 10L * 60L * 1000L

    /** Stable identity for each distinct Android ActivityResult launcher. */
    fun externalPickerLauncherId(pickerKind: String): String? = when (pickerKind) {
        "device-folder-browser" -> "launcher:device-folder-browser"
        "private-vault-files" -> "launcher:private-vault-documents"
        "private-vault-phone-folder" -> "launcher:private-vault-phone-folder"
        "private-vault-recovery-backup" -> "launcher:private-vault-recovery-backup"
        "private-vault-recovery-restore" -> "launcher:private-vault-recovery-restore"
        "private-vault-local-recovery-folder" -> "launcher:private-vault-local-recovery-folder"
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

    /** A live picker owns the single ActivityResult slot until its own callback arrives. */
    fun shouldRejectNewExternalPicker(
        hasOutstandingPicker: Boolean,
        previousSessionExpired: Boolean
    ): Boolean = hasOutstandingPicker && !previousSessionExpired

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

    /** A long operation must not reopen a Vault after the phone screen was turned off. */
    fun shouldLockAfterOperation(
        screenOffGenerationAtStart: Int,
        currentScreenOffGeneration: Int
    ): Boolean = currentScreenOffGeneration != screenOffGenerationAtStart
}
