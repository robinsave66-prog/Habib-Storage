package com.habib.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TelegramCloudGalleryGridPolicyTest {
    @Test
    fun rootHidesFileCellsButCategoryShowsItsFiles() {
        val categoryFiles = listOf("photo-1", "photo-2")
        assertTrue(telegramCloudRootVisibleEntries(isRoot = true, entries = categoryFiles).isEmpty())
        assertEquals(categoryFiles, telegramCloudRootVisibleEntries(isRoot = false, entries = categoryFiles))
    }

    @Test
    fun otherFilesCategoryAppearsOnlyWhenOtherFilesExist() {
        assertFalse(telegramCloudOtherCategoryVisible(0))
        assertTrue(telegramCloudOtherCategoryVisible(1))
        assertTrue(telegramCloudOtherCategoryVisible(12))
    }

    @Test
    fun cachedDecryptedPreviewDoesNotNeedAnotherDownloadForThumbnail() {
        assertFalse(telegramCloudThumbnailNeedsDownload(hasCachedPreviewFile = true))
        assertTrue(telegramCloudThumbnailNeedsDownload(hasCachedPreviewFile = false))
    }

    @Test
    fun thumbnailGenerationRequiresAuthenticatedSessionPassword() {
        assertFalse(telegramCloudThumbnailShouldGenerate(hasSessionPassword = false))
        assertTrue(telegramCloudThumbnailShouldGenerate(hasSessionPassword = true))
    }
}
