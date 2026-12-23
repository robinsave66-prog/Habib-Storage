package com.habib.storage

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TelegramCloudGalleryPreviewInteractionTest {
    @Test
    fun cacheHitChoosesDirectViewerPath() {
        assertTrue(telegramCloudGalleryShouldOpenPreviewDirectly(hasCachedFile = true))
    }

    @Test
    fun cacheMissKeepsPasswordDialogPath() {
        assertFalse(telegramCloudGalleryShouldOpenPreviewDirectly(hasCachedFile = false))
    }
}
