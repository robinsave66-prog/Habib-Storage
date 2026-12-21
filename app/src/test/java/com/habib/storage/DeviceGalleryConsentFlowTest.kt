package com.habib.storage

import android.database.MatrixCursor
import android.provider.MediaStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DeviceGalleryConsentFlowTest {
    private fun row(isTrashed: Int): MatrixCursor =
        MatrixCursor(arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.IS_TRASHED)).apply {
            addRow(arrayOf(42L, isTrashed))
        }

    @Test
    fun expiredRestoreConsentDistinguishesStillTrashedRestoredAndMissingFiles() {
        val stillTrashed = galleryConsentFileState(row(1))
        val restored = galleryConsentFileState(row(0))
        val missing = galleryConsentFileState(
            MatrixCursor(arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.IS_TRASHED))
        )
        assertEquals(GalleryConsentFileState.TRASHED, stillTrashed)
        assertEquals(GalleryConsentFileState.ACTIVE, restored)
        assertEquals(GalleryConsentFileState.MISSING, missing)
        assertFalse(galleryConsentActionConfirmed("restore", stillTrashed) == true)
        assertTrue(galleryConsentActionConfirmed("restore", restored) == true)
        assertFalse(galleryConsentActionConfirmed("restore", missing) == true)
    }

    @Test
    fun expiredTrashAndPermanentDeleteUseActualProviderState() {
        assertTrue(galleryConsentActionConfirmed("trash", galleryConsentFileState(row(1))) == true)
        assertFalse(galleryConsentActionConfirmed("trash", galleryConsentFileState(row(0))) == true)
        val missing = galleryConsentFileState(
            MatrixCursor(arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.IS_TRASHED))
        )
        assertTrue(galleryConsentActionConfirmed("permanent", missing) == true)
        assertTrue(galleryConsentActionConfirmed("vault_move", missing) == true)
    }
    @Test
    fun unknownProviderStateIsNeverReportedAsConfirmedRemovalOrRestore() {
        assertFalse(galleryConsentActionConfirmed("vault_move", GalleryConsentFileState.UNKNOWN) == true)
        assertFalse(galleryConsentActionConfirmed("permanent", GalleryConsentFileState.UNKNOWN) == true)
        assertFalse(galleryConsentActionConfirmed("restore", GalleryConsentFileState.MISSING) == true)
    }

}
