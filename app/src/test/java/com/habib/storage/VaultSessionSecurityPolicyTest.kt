package com.habib.storage

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VaultSessionSecurityPolicyTest {
    @Test
    fun delayedPickerCancelRequiresVaultPasswordAtTimeout() {
        val startedAt = 10_000L

        assertFalse(
            VaultSessionSecurityPolicy.hasPickerTimedOut(
                startedAt,
                startedAt + VaultSessionSecurityPolicy.PICKER_TIMEOUT_MILLIS - 1L
            )
        )
        assertTrue(
            VaultSessionSecurityPolicy.hasPickerTimedOut(
                startedAt,
                startedAt + VaultSessionSecurityPolicy.PICKER_TIMEOUT_MILLIS
            )
        )
    }

    @Test
    fun longPickerFollowUpWorkMustRecheckTheSameFiveMinuteDeadlineBeforeUnlocking() {
        val pickerStartedAt = 50_000L
        val workCompletedAt = pickerStartedAt + VaultSessionSecurityPolicy.PICKER_TIMEOUT_MILLIS + 1L
        assertTrue(VaultSessionSecurityPolicy.hasPickerTimedOut(pickerStartedAt, workCompletedAt))
    }

    @Test
    fun delayedDeleteConfirmationAndPermissionResultExpireAfterFiveMinutes() {
        val shownAt = 80_000L
        val returnedAt = shownAt + VaultSessionSecurityPolicy.PICKER_TIMEOUT_MILLIS
        assertTrue(VaultSessionSecurityPolicy.hasPickerTimedOut(shownAt, returnedAt))
        assertFalse(VaultSessionSecurityPolicy.hasPickerTimedOut(shownAt, returnedAt - 1L))
    }

    @Test
    fun pickerTimeoutUsesMonotonicClockAndFailsClosedAfterClockReset() {
        assertFalse(VaultSessionSecurityPolicy.hasPickerTimedOut(0L, 20_000L))
        assertTrue(VaultSessionSecurityPolicy.hasPickerTimedOut(20_000L, 1_000L))
    }

    @Test
    fun screenOffLocksAnUnlockedVaultEvenWhenAppLockIsDisabled() {
        assertTrue(VaultSessionSecurityPolicy.shouldLockOnScreenOff(isVaultUnlocked = true))
    }

    @Test
    fun screenOffDoesNotRequestRelockWhenVaultIsAlreadyLocked() {
        assertFalse(VaultSessionSecurityPolicy.shouldLockOnScreenOff(isVaultUnlocked = false))
    }
}
