package com.habib.storage

import android.graphics.Bitmap
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class HomeHeaderImageStoreTest {
    @Test
    fun decodesImageEvenWhenExifSegmentIsCorrupt() {
        val original = Bitmap.createBitmap(24, 16, Bitmap.Config.ARGB_8888)
        val jpeg = ByteArrayOutputStream().use { output ->
            original.compress(Bitmap.CompressFormat.JPEG, 90, output)
            output.toByteArray()
        }
        original.recycle()

        // A syntactically present EXIF APP1 segment with an invalid TIFF payload.
        val brokenExifSegment = byteArrayOf(
            0xFF.toByte(), 0xD8.toByte(),
            0xFF.toByte(), 0xE1.toByte(), 0x00, 0x08,
            0x45, 0x78, 0x69, 0x66, 0x00, 0x00
        )
        val corrupted = brokenExifSegment + byteArrayOf(0x00, 0x00) + jpeg.copyOfRange(2, jpeg.size)
        val decoded = HomeHeaderImageStore.decodeForCropBytes(corrupted)
        try {
            assertEquals(24, decoded.width)
            assertEquals(16, decoded.height)
        } finally {
            decoded.recycle()
        }
    }
}
