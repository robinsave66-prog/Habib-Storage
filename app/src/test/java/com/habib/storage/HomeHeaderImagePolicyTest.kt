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
import android.graphics.Bitmap
import android.graphics.BitmapFactory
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
    fun savedImageIsPrivateJpegAtMost512AndRemoveResetsPresenceVersion() {
        val preferences = AppUserPreferences(context)
        val source = Bitmap.createBitmap(800, 800, Bitmap.Config.ARGB_8888)
        try {
            HomeHeaderImageStore.saveCroppedBitmap(context, source, HomeHeaderCropRect(0, 0, 800))
        } finally {
            source.recycle()
        }
        val saved = HomeHeaderImageStore.existingFile(context)
            ?: error("Saved Home header image was not found")
        assertTrue(saved.parentFile == context.noBackupFilesDir)
        val decoded = BitmapFactory.decodeFile(saved.absolutePath)
            ?: error("Saved Home header JPEG could not be decoded")
        assertTrue(decoded.width <= 512 && decoded.height <= 512)
        decoded.recycle()
        val savedVersion = preferences.setHomeHeaderImagePresent(true)
        assertTrue(preferences.hasHomeHeaderImage())
        assertEquals(1, savedVersion)

        HomeHeaderImageStore.remove(context)
        val removedVersion = preferences.setHomeHeaderImagePresent(false)
        assertFalse(preferences.hasHomeHeaderImage())
        assertEquals(2, removedVersion)
        assertNull(HomeHeaderImageStore.existingFile(context))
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
