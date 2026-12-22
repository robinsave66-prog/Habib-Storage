package com.habib.storage

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PickerPermissionResultMessageTest {
    @Test
    fun expiredPickerMessageReportsWhetherASelectionActuallyReturned() {
        val selected = vaultPickerExpiryMessage(VaultPickerExpiryCause.TIMEOUT, 2)
        val empty = vaultPickerExpiryMessage(VaultPickerExpiryCause.SCREEN_OFF, 0)
        assertTrue(selected.contains("2 selected files were rejected"))
        assertFalse(selected.contains("No files were selected"))
        assertTrue(empty.contains("No files were selected"))
        assertFalse(empty.contains("were rejected"))
    }

    @Test
    fun folderAndRecoveryZipPickerMessagesUseTheActualSelectedItemType() {
        val folder = vaultPickerExpiryMessage(VaultPickerExpiryCause.TIMEOUT, 1, "folder")
        val zip = vaultPickerExpiryMessage(VaultPickerExpiryCause.SCREEN_OFF, 1, "backup file")
        assertTrue(folder.contains("selected folder was rejected"))
        assertTrue(zip.contains("selected backup file was rejected"))
    }

    @Test
    fun lateGalleryPermissionGrantIsAcknowledgedWithoutResumingExpiredCopyOrMove() {
        val copy = vaultStoragePermissionResultMessage("copy", true, true, false).orEmpty()
        val move = vaultStoragePermissionResultMessage("move", true, true, true).orEmpty()
        assertTrue(copy.contains("Android granted Gallery write permission"))
        assertTrue(copy.contains("copy was not started"))
        assertTrue(move.contains("Android granted Gallery write permission"))
        assertTrue(move.contains("move was not started"))
    }

    @Test
    fun deniedGalleryPermissionAndScreenOffAreReportedTruthfully() {
        val message = vaultStoragePermissionResultMessage("move", false, true, true).orEmpty()
        assertTrue(message.contains("phone screen was turned off"))
        assertTrue(message.contains("Android did not grant it"))
        assertTrue(vaultStoragePermissionResultMessage("copy", false, false, false)
            .orEmpty().contains("Android did not grant Gallery write permission"))
    }

    @Test
    fun expiredDeviceGalleryPermissionAcknowledgesActualFullOrLimitedGrant() {
        assertTrue(galleryMediaPermissionResultMessage(true, false, true, true)
            .contains("Android granted full Device Gallery media access"))
        assertTrue(galleryMediaPermissionResultMessage(true, true, true, false)
            .contains("Android granted limited Device Gallery media access"))
        assertTrue(galleryMediaPermissionResultMessage(true, false, false, false)
            .contains("Android has not granted media access"))
    }

    @Test
    fun folderAndDocumentPickersReportWhetherAndroidReturnedASelection() {
        assertTrue(externalPickerExpiryMessage("folder", true, true)
            .contains("Android returned a selection for the folder"))
        assertTrue(externalPickerExpiryMessage("download folder", false, false)
            .contains("No download folder was selected"))
        assertTrue(externalPickerExpiryMessage("export location", true, true)
            .contains("Android returned a selection for the export location"))
    }

    @Test
    fun galleryCancelMessageDoesNotClaimThatASelectionWasEmptyOrDiscarded() {
        val screenOff = vaultGalleryCancelMessage(VaultPickerExpiryCause.SCREEN_OFF)
        val normal = vaultGalleryCancelMessage(null)
        assertTrue(screenOff.contains("selection was cancelled"))
        assertFalse(screenOff.contains("No files were selected"))
        assertFalse(screenOff.contains("files were discarded"))
        assertTrue(normal.contains("No files were imported"))
    }
}
