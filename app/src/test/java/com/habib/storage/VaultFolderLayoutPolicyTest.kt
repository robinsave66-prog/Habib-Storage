package com.habib.storage

import com.habib.storage.vault.LocalVaultBackupStatus
import com.habib.storage.vault.VaultKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VaultFolderLayoutPolicyTest {
    @Test
    fun rootKeepsFullHeaderBackupTextAndBottomLockButton() {
        val layout = vaultFolderLayout(folderOpen = false)

        assertTrue(layout.showRootHeader)
        assertTrue(layout.showBackupStatusText)
        assertTrue(layout.showBottomLockButton)
        assertEquals(2, layout.messageMaxLines)
    }

    @Test
    fun openedFolderHidesRootChromeAndUsesOneLineBanner() {
        val layout = vaultFolderLayout(folderOpen = true)

        assertFalse(layout.showRootHeader)
        assertFalse(layout.showBackupStatusText)
        assertFalse(layout.showBottomLockButton)
        assertEquals(1, layout.messageMaxLines)
    }

    @Test
    fun folderBarTitleShowsLeafNameAndCount() {
        assertEquals("Videos (3)", vaultFolderBarTitle("Videos", 3))
        assertEquals("Trips (0)", vaultFolderBarTitle("Photos/Trips", 0))
    }

    @Test
    fun legacyPicturesFolderShowsAsPhotosInFolderBar() {
        assertEquals("Photos (9)", vaultFolderBarTitle("Pictures", 9))
    }

    @Test
    fun backupWarningShowsForPendingRunningErrorAndNotConfigured() {
        assertTrue(
            vaultBackupWarningVisible(
                VaultKind.ORIGINAL, true, LocalVaultBackupStatus.STATE_PENDING
            )
        )
        assertTrue(
            vaultBackupWarningVisible(
                VaultKind.ORIGINAL, true, LocalVaultBackupStatus.STATE_RUNNING
            )
        )
        assertTrue(
            vaultBackupWarningVisible(
                VaultKind.ORIGINAL, true, LocalVaultBackupStatus.STATE_ERROR
            )
        )
        assertTrue(
            vaultBackupWarningVisible(
                VaultKind.ORIGINAL, false, LocalVaultBackupStatus.STATE_NOT_CONFIGURED
            )
        )
    }

    @Test
    fun backupWarningHiddenWhenUpToDateOrFakeVault() {
        assertFalse(
            vaultBackupWarningVisible(
                VaultKind.ORIGINAL, true, LocalVaultBackupStatus.STATE_UP_TO_DATE
            )
        )
        assertFalse(
            vaultBackupWarningVisible(
                VaultKind.FAKE, false, LocalVaultBackupStatus.STATE_ERROR
            )
        )
        assertFalse(
            vaultBackupWarningVisible(
                null, false, LocalVaultBackupStatus.STATE_PENDING
            )
        )
    }

    @Test
    fun backupStatusLabelsMatchRootWording() {
        assertEquals("Pending", vaultBackupStatusLabel(LocalVaultBackupStatus.STATE_PENDING))
        assertEquals("Backing up", vaultBackupStatusLabel(LocalVaultBackupStatus.STATE_RUNNING))
        assertEquals("Up to date", vaultBackupStatusLabel(LocalVaultBackupStatus.STATE_UP_TO_DATE))
        assertEquals("Backup error", vaultBackupStatusLabel(LocalVaultBackupStatus.STATE_ERROR))
        assertEquals(
            "Not configured",
            vaultBackupStatusLabel(LocalVaultBackupStatus.STATE_NOT_CONFIGURED)
        )
    }
}
