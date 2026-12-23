package com.habib.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import androidx.test.core.app.ApplicationProvider
import android.content.Context
import java.io.File

class HomeHeaderImagePolicyTest {
    @Test fun dragAndZoomOffsetsAreClampedToKeepSquareCovered() {
        val base = HomeHeaderCropPolicy.clampOffset(1200f, 800f, 300f, 1f, 900f, -900f)
        assertEquals(75f, base.x, 0.01f)
        assertEquals(0f, base.y, 0.01f)
        val zoomed = HomeHeaderCropPolicy.clampOffset(1200f, 800f, 300f, 2f, -900f, 900f)
        assertEquals(-300f, zoomed.x, 0.01f)
        assertEquals(150f, zoomed.y, 0.01f)
    }

    @Test fun cropRectIsSquareAndStaysInsideSourceForExtremePan() {
        val crop = HomeHeaderCropPolicy.cropRect(1200, 800, 2f, 10000f, -10000f, 300f)
        assertEquals(400, crop.size)
        assertTrue(crop.left >= 0 && crop.top >= 0)
        assertTrue(crop.left + crop.size <= 1200)
        assertTrue(crop.top + crop.size <= 800)
    }

    @Test fun baseZoomUsesCenteredSquareRegion() {
        val crop = HomeHeaderCropPolicy.cropRect(800, 1200, 1f, 0f, 0f, 256f)
        assertEquals(HomeHeaderCropRect(0, 200, 800), crop)
    }
}


@RunWith(RobolectricTestRunner::class)
class HomeHeaderImageStoreStateTest {
    private val context: Context
        get() = ApplicationProvider.getApplicationContext()

    @Test
    fun imagePresenceAndVersionChangeAfterSaveAndRemoveStateUpdates() {
        val preferences = AppUserPreferences(context)
        assertFalse(preferences.hasHomeHeaderImage())
        val savedVersion = preferences.setHomeHeaderImagePresent(true)
        assertTrue(preferences.hasHomeHeaderImage())
        assertEquals(1, savedVersion)
        val removedVersion = preferences.setHomeHeaderImagePresent(false)
        assertFalse(preferences.hasHomeHeaderImage())
        assertEquals(2, removedVersion)
    }

    @Test
    fun removeDeletesStoredImageAndMissingFileFallsBackToDefault() {
        val file = File(context.noBackupFilesDir, "home_header_image.jpg")
        file.writeBytes(byteArrayOf(1, 2, 3))
        HomeHeaderImageStore.remove(context)
        assertFalse(file.exists())
        assertNull(HomeHeaderImageStore.existingFile(context))
    }

    @Test
    fun corruptStoredImageIsRejectedAndFallsBackToDefaultIcon() {
        val file = File(context.noBackupFilesDir, "home_header_image.jpg")
        file.writeText("not a jpeg")
        assertNull(HomeHeaderImageStore.existingFile(context))
        assertFalse(file.exists())
    }
}
