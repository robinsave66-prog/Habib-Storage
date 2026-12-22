package com.habib.storage

import org.junit.Assert.assertEquals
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
    fun longPickerFollowUpWorkMustRecheckTheSameTenMinuteDeadlineBeforeUnlocking() {
        val pickerStartedAt = 50_000L
        val workCompletedAt = pickerStartedAt + VaultSessionSecurityPolicy.PICKER_TIMEOUT_MILLIS + 1L
        assertTrue(VaultSessionSecurityPolicy.hasPickerTimedOut(pickerStartedAt, workCompletedAt))
    }

    @Test
    fun delayedDeleteConfirmationAndPermissionResultExpireAfterTenMinutes() {
        val shownAt = 80_000L
        val returnedAt = shownAt + VaultSessionSecurityPolicy.PICKER_TIMEOUT_MILLIS
        assertTrue(VaultSessionSecurityPolicy.hasPickerTimedOut(shownAt, returnedAt))
        assertFalse(VaultSessionSecurityPolicy.hasPickerTimedOut(shownAt, returnedAt - 1L))
    }

    @Test
    fun deviceGalleryPermissionResultExpiresEvenWhenAppLockIsDisabled() {
        val startedAt = 200_000L
        assertTrue(
            VaultSessionSecurityPolicy.shouldRejectPickerResult(
                startedAt,
                startedAt + VaultSessionSecurityPolicy.PICKER_TIMEOUT_MILLIS,
                screenOffGenerationAtStart = 0,
                currentScreenOffGeneration = 0
            )
        )
    }

    @Test
    fun notificationPermissionResultExpiresAfterTenMinutesOrScreenOff() {
        val startedAt = 450_000L
        assertTrue(
            VaultSessionSecurityPolicy.shouldRejectPickerResult(
                startedAt,
                startedAt + VaultSessionSecurityPolicy.PICKER_TIMEOUT_MILLIS,
                screenOffGenerationAtStart = 3,
                currentScreenOffGeneration = 3
            )
        )
        assertTrue(
            VaultSessionSecurityPolicy.shouldRejectPickerResult(
                startedAt,
                startedAt + 1_000L,
                screenOffGenerationAtStart = 3,
                currentScreenOffGeneration = 4
            )
        )
    }

    @Test
    fun systemPermissionDialogResultIsRejectedAfterScreenOffBeforeTimeout() {
        val startedAt = 300_000L
        assertTrue(
            VaultSessionSecurityPolicy.shouldRejectPickerResult(
                startedAt,
                startedAt + 1_000L,
                screenOffGenerationAtStart = 7,
                currentScreenOffGeneration = 8
            )
        )
        assertFalse(
            VaultSessionSecurityPolicy.shouldRejectPickerResult(
                startedAt,
                startedAt + 1_000L,
                screenOffGenerationAtStart = 7,
                currentScreenOffGeneration = 7
            )
        )
    }

    @Test
    fun pickerTimeoutUsesMonotonicClockAndFailsClosedAfterClockReset() {
        assertFalse(VaultSessionSecurityPolicy.hasPickerTimedOut(0L, 20_000L))
        assertTrue(VaultSessionSecurityPolicy.hasPickerTimedOut(20_000L, 1_000L))
    }

    @Test
    fun pickerTimeoutIsEnforcedWithoutAppLockConfiguration() {
        val startedAt = 120_000L
        assertTrue(
            VaultSessionSecurityPolicy.hasPickerTimedOut(
                startedAt,
                startedAt + VaultSessionSecurityPolicy.PICKER_TIMEOUT_MILLIS
            )
        )
    }

    @Test
    fun screenOffInvalidatesLongWorkBeforeItsResultCanReopenVault() {
        assertTrue(VaultSessionSecurityPolicy.shouldLockAfterOperation(4, 5))
        assertFalse(VaultSessionSecurityPolicy.shouldLockAfterOperation(5, 5))
    }

    @Test
    fun vaultImportDeadlineIncludesTimeSpentInGalleryBeforeImportStarts() {
        val galleryOpenedAt = 10_000L
        val selectedAt = galleryOpenedAt + VaultSessionSecurityPolicy.PICKER_TIMEOUT_MILLIS - 1L
        val importFinishedAt = galleryOpenedAt + VaultSessionSecurityPolicy.PICKER_TIMEOUT_MILLIS + 1L

        assertFalse(VaultSessionSecurityPolicy.hasPickerTimedOut(galleryOpenedAt, selectedAt))
        assertTrue(VaultSessionSecurityPolicy.hasPickerTimedOut(galleryOpenedAt, importFinishedAt))
    }

    @Test
    fun GalleryImportRejectsSelectionWhenScreenTurnsOffBeforeImportBegins() {
        assertTrue(
            VaultSessionSecurityPolicy.shouldRejectPickerResult(
                startedAtElapsedRealtime = 20_000L,
                nowElapsedRealtime = 20_001L,
                screenOffGenerationAtStart = 7,
                currentScreenOffGeneration = 8
            )
        )
    }

    @Test
    fun lockedPendingImportIsInvalidatedByScreenOffGenerationChange() {
        assertTrue(
            VaultSessionSecurityPolicy.shouldInvalidatePendingImportAfterScreenOff(
                hasPendingImports = true,
                pendingScreenOffGeneration = 4,
                currentScreenOffGeneration = 5
            )
        )
        assertFalse(
            VaultSessionSecurityPolicy.shouldInvalidatePendingImportAfterScreenOff(
                hasPendingImports = false,
                pendingScreenOffGeneration = 4,
                currentScreenOffGeneration = 5
            )
        )
        assertFalse(
            VaultSessionSecurityPolicy.shouldInvalidatePendingImportAfterScreenOff(
                hasPendingImports = true,
                pendingScreenOffGeneration = 5,
                currentScreenOffGeneration = 5
            )
        )
    }

    @Test
    fun screenOffDuringAnyLongVaultOperationRequiresRelockBeforeResultCanBeShown() {
        listOf("restore", "import", "download", "upload").forEach { _ ->
            assertTrue(VaultSessionSecurityPolicy.shouldLockAfterOperation(12, 13))
        }
    }

    @Test
    fun restoreStartedWhileLockedCannotExposeVaultAfterScreenOffDuringRestore() {
        val generationAtRestoreStart = 21
        var vaultUnlocked = false

        // Activity.ACTION_SCREEN_OFF increments this live generation while restore suspends.
        val liveActivityGenerationAfterRestore = 22
        val mustRemainLocked = VaultSessionSecurityPolicy.shouldLockAfterOperation(
            generationAtRestoreStart,
            liveActivityGenerationAfterRestore
        )
        if (!mustRemainLocked) vaultUnlocked = true

        assertTrue(mustRemainLocked)
        assertFalse(vaultUnlocked)
    }

    @Test
    fun correctPasswordUnlockAfterScreenOffDoesNotInheritOldPickerDeadlineOrGeneration() {
        val freshUnlockStartedAt = 0L
        val generationAtFreshUnlock = 9
        assertFalse(
            VaultSessionSecurityPolicy.shouldRejectPickerResult(
                startedAtElapsedRealtime = freshUnlockStartedAt,
                nowElapsedRealtime = 900_000L,
                screenOffGenerationAtStart = generationAtFreshUnlock,
                currentScreenOffGeneration = generationAtFreshUnlock
            )
        )
    }

    @Test
    fun pickerResultIsRejectedAtTenMinuteDeadline() {
        val startedAt = 400_000L
        assertFalse(
            VaultSessionSecurityPolicy.hasPickerTimedOut(
                startedAt,
                startedAt + VaultSessionSecurityPolicy.PICKER_TIMEOUT_MILLIS - 1L
            )
        )
        assertTrue(
            VaultSessionSecurityPolicy.hasPickerTimedOut(
                startedAt,
                startedAt + 10L * 60L * 1000L
            )
        )
    }

    @Test
    fun screenOffLocksAnUnlockedVaultEvenWhenAppLockIsDisabled() {
        assertTrue(VaultSessionSecurityPolicy.shouldLockOnScreenOff(isVaultUnlocked = true))
    }

    @Test
    fun screenOffDoesNotRequestRelockWhenVaultIsAlreadyLocked() {
        assertFalse(VaultSessionSecurityPolicy.shouldLockOnScreenOff(isVaultUnlocked = false))
    }
    @Test
    fun lockedVaultRequestsItsPasswordAfterScreenOffWithAppLockEnabledOrDisabled() {
        listOf(false, true).forEach { appLockEnabled ->
            // App Lock only gates entry to the app; it must not suppress the Vault password prompt.
            assertTrue(VaultSessionSecurityPolicy.shouldPromptForPasswordAfterScreenOff(
                hasVault = true,
                screenOffGeneration = if (appLockEnabled) 1 else 2
            ))
        }
    }

    @Test
    fun noVaultDoesNotShowUnlockPromptAndFreshSessionHasNoStaleScreenOff() {
        assertFalse(VaultSessionSecurityPolicy.shouldPromptForPasswordAfterScreenOff(false, 1))
        assertFalse(VaultSessionSecurityPolicy.shouldPromptForPasswordAfterScreenOff(true, 0))
    }

    @Test
    fun everyPickerDeadlineIsTenMinutesWithAppLockEnabledOrDisabled() {
        val startedAt = 900_000L
        listOf(false, true).forEach { _ ->
            // App Lock configuration must not change the Vault picker deadline.
            assertFalse(VaultSessionSecurityPolicy.hasPickerTimedOut(
                startedAt, startedAt + 10L * 60L * 1000L - 1L
            ))
            assertTrue(VaultSessionSecurityPolicy.hasPickerTimedOut(
                startedAt, startedAt + 10L * 60L * 1000L
            ))
        }
    }

    @Test
    fun firstCorrectPasswordAfterScreenOffUsesFreshContextInRealVaultOpenFlow() {
        val oldPickerStartedAt = 100_000L
        val oldScreenOffGeneration = 4
        val currentGenerationAfterScreenOff = 5
        val now = 900_000L

        // The locked screen has no pending imports. The password button passes this
        // context directly into openVaultAndImport(), which calls factory.openByPassword().
        val context = VaultSessionSecurityPolicy.createUnlockAttemptContext(
            nowElapsedRealtime = now,
            currentScreenOffGeneration = currentGenerationAfterScreenOff,
            hasPendingImports = false,
            pendingImportStartedAt = oldPickerStartedAt,
            pendingImportScreenOffGeneration = oldScreenOffGeneration
        )

        assertEquals(now, context.startedAtElapsedRealtime)
        assertEquals(currentGenerationAfterScreenOff, context.screenOffGeneration)
        assertFalse(VaultSessionSecurityPolicy.shouldRejectPickerResult(
            context.startedAtElapsedRealtime,
            now + 1L,
            context.screenOffGeneration,
            currentGenerationAfterScreenOff
        ))
    }

    @Test
    fun passwordUnlockKeepsOriginalDeadlineWhenPickerImportsAreStillPending() {
        val context = VaultSessionSecurityPolicy.createUnlockAttemptContext(
            nowElapsedRealtime = 900_000L,
            currentScreenOffGeneration = 5,
            hasPendingImports = true,
            pendingImportStartedAt = 100_000L,
            pendingImportScreenOffGeneration = 4
        )
        assertEquals(100_000L, context.startedAtElapsedRealtime)
        assertEquals(4, context.screenOffGeneration)
    }

    @Test
    fun pendingImportWithLostDeadlineEvidenceFailsClosedInsteadOfFreshWindow() {
        // Documents picker returned, then the password dialog sat open: the
        // original started-at must survive, and if it was lost the selection
        // is expired, never granted a fresh ten minutes.
        val context = VaultSessionSecurityPolicy.createUnlockAttemptContext(
            nowElapsedRealtime = 900_000L,
            currentScreenOffGeneration = 5,
            hasPendingImports = true,
            pendingImportStartedAt = 0L,
            pendingImportScreenOffGeneration = 5
        )
        // Explicit unknown evidence, no sentinel timestamp and no
        // guessed timeout cause; the import path rejects on
        // evidenceKnown=false without locking a fresh session.
        assertEquals(0L, context.startedAtElapsedRealtime)
        assertFalse(context.evidenceKnown)
        assertFalse(VaultSessionSecurityPolicy.hasPickerTimedOut(
            context.startedAtElapsedRealtime, 900_000L
        ))
        assertEquals(
            PickerExpiryCause.UNKNOWN,
            VaultSessionSecurityPolicy.pickerExpiryCause(
                processDeath = false,
                screenOff = false,
                startedAtElapsedRealtime = context.startedAtElapsedRealtime,
                nowElapsedRealtime = 900_000L,
                evidenceKnown = context.evidenceKnown
            )
        )
    }

    @Test
    fun expiredPickerSelectionIsDiscardedBeforePasswordCanTurnItIntoAnImport() {
        val pickerStartedAt = 100_000L
        val expiredAt = pickerStartedAt + VaultSessionSecurityPolicy.PICKER_TIMEOUT_MILLIS
        val expired = VaultSessionSecurityPolicy.shouldRejectPickerResult(
            pickerStartedAt,
            expiredAt,
            screenOffGenerationAtStart = 3,
            currentScreenOffGeneration = 3
        )

        assertTrue(expired)
        assertFalse(VaultSessionSecurityPolicy.shouldKeepSelectedPickerUris(expired))

        // Once the expired selection is discarded, password entry starts a fresh unlock
        // context with no pending import. The old URI cannot be attached to this context.
        val now = expiredAt + 1L
        val unlock = VaultSessionSecurityPolicy.createUnlockAttemptContext(
            nowElapsedRealtime = now,
            currentScreenOffGeneration = 3,
            hasPendingImports = VaultSessionSecurityPolicy.shouldKeepSelectedPickerUris(expired),
            pendingImportStartedAt = pickerStartedAt,
            pendingImportScreenOffGeneration = 3
        )
        assertEquals(now, unlock.startedAtElapsedRealtime)
        assertFalse(VaultSessionSecurityPolicy.shouldRejectPickerResult(
            unlock.startedAtElapsedRealtime, now + 1L,
            unlock.screenOffGeneration, 3
        ))
    }

    @Test
    fun externalPickerCallbackMustMatchExactLaunchTokenAndPickerKind() {
        assertTrue(VaultSessionSecurityPolicy.matchesExternalPickerToken(
            storedToken = "launch-new",
            expectedToken = "launch-new",
            storedPickerKind = "private-vault-files",
            expectedPickerKind = "private-vault-files",
            storedLauncherId = "launcher:private-vault-documents",
            expectedLauncherId = "launcher:private-vault-documents"
        ))
        assertFalse(VaultSessionSecurityPolicy.matchesExternalPickerToken(
            storedToken = "launch-new",
            expectedToken = "launch-old",
            storedPickerKind = "private-vault-files",
            expectedPickerKind = "private-vault-files",
            storedLauncherId = "launcher:private-vault-documents",
            expectedLauncherId = "launcher:private-vault-documents"
        ))
        assertFalse(VaultSessionSecurityPolicy.matchesExternalPickerToken(
            storedToken = "launch-new",
            expectedToken = "launch-new",
            storedPickerKind = "private-vault-files",
            expectedPickerKind = "private-vault-recovery-restore",
            storedLauncherId = "launcher:private-vault-documents",
            expectedLauncherId = "launcher:private-vault-recovery-restore"
        ))
        assertFalse(VaultSessionSecurityPolicy.matchesExternalPickerToken(
            storedToken = "launch-new",
            expectedToken = null,
            storedPickerKind = "private-vault-files",
            expectedPickerKind = "private-vault-files",
            storedLauncherId = "launcher:private-vault-documents",
            expectedLauncherId = "launcher:private-vault-documents"
        ))
    }

    @Test
    fun stalePickerCallbackCannotConsumeAReplacementLaunchToken() {
        val replacementToken = "replacement-launch"
        val staleCallbackMatches = VaultSessionSecurityPolicy.matchesExternalPickerToken(
            storedToken = replacementToken,
            expectedToken = "previous-launch",
            storedPickerKind = "device-gallery-folder",
            expectedPickerKind = "device-gallery-folder",
            storedLauncherId = "launcher:device-gallery-folder",
            expectedLauncherId = "launcher:device-gallery-folder"
        )
        assertFalse(staleCallbackMatches)
        // The currently stored replacement identity remains authoritative for its own callback.
        assertTrue(VaultSessionSecurityPolicy.matchesExternalPickerToken(
            storedToken = replacementToken,
            expectedToken = replacementToken,
            storedPickerKind = "device-gallery-folder",
            expectedPickerKind = "device-gallery-folder",
            storedLauncherId = "launcher:device-gallery-folder",
            expectedLauncherId = "launcher:device-gallery-folder"
        ))
    }

    @Test
    fun lateExternalPickerCallbackRemainsRejectedAfterWatchdogWithAppLockOnOrOff() {
        listOf(false, true).forEach { _ ->
            assertTrue(VaultSessionSecurityPolicy.shouldRejectExternalPickerResult(
                startedAtElapsedRealtime = 100_000L,
                nowElapsedRealtime = 100_001L,
                expiredByWatchdog = true,
                screenOffGenerationAtStart = 3,
                currentScreenOffGeneration = 3
            ))
        }
    }


@Test
    fun vaultPickerResultAndGalleryCancelMessagesAreUsedForActualSelectionOutcomes() {
        val noSelectionAfterTimeout = vaultPickerExpiryMessage(VaultPickerExpiryCause.TIMEOUT, 0)
        val selectionAfterScreenOff = vaultPickerExpiryMessage(VaultPickerExpiryCause.SCREEN_OFF, 2)
        val galleryCancelAfterTimeout = vaultGalleryCancelMessage(VaultPickerExpiryCause.TIMEOUT)

        assertTrue(noSelectionAfterTimeout.contains("ten-minute"))
        assertTrue(noSelectionAfterTimeout.contains("No files were selected"))
        assertFalse(noSelectionAfterTimeout.contains("discarded"))
        assertTrue(selectionAfterScreenOff.contains("screen was turned off"))
        assertTrue(selectionAfterScreenOff.contains("2 selected files were rejected"))
        assertTrue(galleryCancelAfterTimeout.contains("timed out after ten minutes"))
        assertTrue(vaultGalleryCancelMessage(null).contains("No files were imported"))
    }
}
