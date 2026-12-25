package com.habib.storage

import org.junit.Assert.assertEquals
import org.junit.Test

class TelegramCloudGalleryPerformancePolicyTest {
    @Test
    fun thumbnailGenerationIsSerializedToAvoidCompetingWithActiveUploads() {
        assertEquals(1, TELEGRAM_CLOUD_GALLERY_THUMBNAIL_PARALLELISM)
    }
}
