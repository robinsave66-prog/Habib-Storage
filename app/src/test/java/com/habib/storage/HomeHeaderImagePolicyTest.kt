package com.habib.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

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
