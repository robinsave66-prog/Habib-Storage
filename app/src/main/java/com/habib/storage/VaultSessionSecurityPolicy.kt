package com.habib.storage

/**
 * Security rules for an unlocked Vault session.
 *
 * Picker time is measured with elapsedRealtime so wall-clock changes cannot
 * extend the grace period. The timeout is applied to both selection and cancel/back.
 */
internal object VaultSessionSecurityPolicy {
    const val PICKER_TIMEOUT_MILLIS = 10L * 60L * 1000L

    fun hasPickerTimedOut(startedAtElapsedRealtime: Long, nowElapsedRealtime: Long): Boolean =
        startedAtElapsedRealtime > 0L &&
            (nowElapsedRealtime < startedAtElapsedRealtime ||
                nowElapsedRealtime - startedAtElapsedRealtime >= PICKER_TIMEOUT_MILLIS)

    fun shouldLockOnScreenOff(isVaultUnlocked: Boolean): Boolean = isVaultUnlocked

    /** A configured Vault must request its own password after any observed screen-off,
     * including when the Activity/App Lock gate recreated the already-locked screen. */
    fun shouldPromptForPasswordAfterScreenOff(hasVault: Boolean, screenOffGeneration: Int): Boolean =
        hasVault && screenOffGeneration > 0

    /** A picker result is stale after its deadline or any screen-off during the dialog. */
    fun shouldRejectPickerResult(
        startedAtElapsedRealtime: Long,
        nowElapsedRealtime: Long,
        screenOffGenerationAtStart: Int,
        currentScreenOffGeneration: Int
    ): Boolean = hasPickerTimedOut(startedAtElapsedRealtime, nowElapsedRealtime) ||
        shouldLockAfterOperation(screenOffGenerationAtStart, currentScreenOffGeneration)

    /** A long operation must not reopen a Vault after the phone screen was turned off. */
    fun shouldLockAfterOperation(
        screenOffGenerationAtStart: Int,
        currentScreenOffGeneration: Int
    ): Boolean = currentScreenOffGeneration != screenOffGenerationAtStart
}
