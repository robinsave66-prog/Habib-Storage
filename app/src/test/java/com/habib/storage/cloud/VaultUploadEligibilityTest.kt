package com.habib.storage.cloud

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import com.habib.storage.vault.VaultCatalogFile

class VaultUploadEligibilityTest {
    @Test
    fun manualFileDoesNotBecomeAutomaticWhenAutomaticModeIsEnabledLater() {
        val manualSettings = BackupSettings(
            mode = BackupSettings.MODE_MANUAL_ONLY,
            automaticEnrollmentGeneration = 4L
        )
        val file = VaultUploadEnrollment.capture("photo-1", 100L, manualSettings)
        val automaticSettings = manualSettings.copy(
            mode = BackupSettings.MODE_AUTOMATIC_ONLY,
            automaticEnrollmentGeneration = 5L
        )

        assertFalse(VaultUploadEligibility.isAutomaticallyEligible(file, automaticSettings))
    }

    @Test
    fun onlyFilesAddedDuringCurrentAutomaticGenerationAreEligible() {
        val settings = BackupSettings(
            mode = BackupSettings.MODE_AUTOMATIC_ONLY,
            automaticEnrollmentGeneration = 8L
        )
        val file = VaultUploadEnrollment.capture("photo-new", 200L, settings)
        val laterGeneration = settings.copy(automaticEnrollmentGeneration = 9L)

        assertTrue(VaultUploadEligibility.isAutomaticallyEligible(file, settings))
        assertFalse(VaultUploadEligibility.isAutomaticallyEligible(file, laterGeneration))
    }

    @Test
    fun manualUploadRequiresExplicitFileAndDestinationSelection() {
        val settings = BackupSettings(
            mode = BackupSettings.MODE_MANUAL_ONLY,
            automaticEnrollmentGeneration = 2L
        )
        val file = VaultUploadEnrollment.capture("photo-1", 300L, settings)

        assertFalse(
            VaultUploadEligibility.shouldUploadToDestination(
                file, settings, "drive-a",
                manuallySelectedFileIds = emptySet(),
                manuallySelectedDestinationIds = setOf("drive-a"),
                automaticDestinationIds = emptySet(),
                verifiedDestinationIds = emptySet()
            )
        )
        assertTrue(
            VaultUploadEligibility.shouldUploadToDestination(
                file, settings, "drive-a",
                manuallySelectedFileIds = setOf("photo-1"),
                manuallySelectedDestinationIds = setOf("drive-a"),
                automaticDestinationIds = emptySet(),
                verifiedDestinationIds = emptySet()
            )
        )
    }

    @Test
    fun automaticUploadUsesOnlySavedDestinations() {
        val settings = BackupSettings(
            mode = BackupSettings.MODE_AUTOMATIC_ONLY,
            automaticEnrollmentGeneration = 3L
        )
        val file = VaultUploadEnrollment.capture("photo-2", 400L, settings)

        assertTrue(
            VaultUploadEligibility.shouldUploadToDestination(
                file, settings, "telegram-1",
                emptySet(), emptySet(),
                automaticDestinationIds = setOf("telegram-1"),
                verifiedDestinationIds = emptySet()
            )
        )
        assertFalse(
            VaultUploadEligibility.shouldUploadToDestination(
                file, settings, "drive-1",
                emptySet(), emptySet(),
                automaticDestinationIds = setOf("telegram-1"),
                verifiedDestinationIds = emptySet()
            )
        )
    }

    @Test
    fun verifiedDestinationCopyIsNeverUploadedAgain() {
        val settings = BackupSettings(
            mode = BackupSettings.MODE_AUTOMATIC_ONLY,
            automaticEnrollmentGeneration = 6L
        )
        val file = VaultUploadEnrollment.capture("photo-3", 500L, settings)

        assertFalse(
            VaultUploadEligibility.shouldUploadToDestination(
                file, settings, "drive-1",
                manuallySelectedFileIds = setOf("photo-3"),
                manuallySelectedDestinationIds = setOf("drive-1"),
                automaticDestinationIds = setOf("drive-1"),
                verifiedDestinationIds = setOf("drive-1")
            )
        )
    }
}
