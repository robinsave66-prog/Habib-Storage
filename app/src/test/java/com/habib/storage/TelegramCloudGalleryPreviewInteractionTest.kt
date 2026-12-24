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
    fun cacheMissWithSessionPasswordStartsPreviewWithoutPasswordDialog() {
        assertTrue(telegramCloudGalleryShouldOpenPreviewDirectly(
            hasCachedFile = false, hasSessionPassword = true
        ))
    }

    @Test
    fun cacheMissWithoutSessionPasswordKeepsPasswordDialogPath() {
        assertFalse(telegramCloudGalleryShouldOpenPreviewDirectly(
            hasCachedFile = false, hasSessionPassword = false
        ))
    }

    @Test
    fun networkFailureDoesNotInvalidateSessionPassword() {
        assertFalse(telegramCloudGalleryShouldInvalidateSessionPassword("Connection timed out"))
        assertFalse(telegramCloudGalleryShouldInvalidateSessionPassword("Network unavailable"))
    }

    @Test
    fun incorrectPasswordInvalidatesSessionPassword() {
        assertTrue(telegramCloudGalleryShouldInvalidateSessionPassword(
            "The Cloud password is incorrect, or no matching Cloud Storage channel exists."
        ))
    }

    @Test
    fun previewAndGridSaveActionsUseTheSameSaveToPhonePath() {
        val entry = "telegram-cloud-entry"
        var calls = 0
        val save: (String, CharArray) -> Unit = { savedEntry, password ->
            assertTrue(savedEntry == entry)
            assertTrue(password.isEmpty())
            calls++
        }
        telegramCloudGalleryRequestSaveToPhone(entry, save) // Preview More menu
        telegramCloudGalleryRequestSaveToPhone(entry, save) // Grid cell menu
        assertTrue(calls == 2)
    }

    @Test
    fun thumbnailBitmapStillRequiresFullSizePreviewDecode() {
        assertTrue(telegramCloudGalleryShouldDecodeFullSizeImage(
            hasCachedBitmap = true, cachedBitmapIsThumbnail = true
        ))
    }

    @Test
    fun fullSizeCachedBitmapDoesNotRequireAnotherDecode() {
        assertFalse(telegramCloudGalleryShouldDecodeFullSizeImage(
            hasCachedBitmap = true, cachedBitmapIsThumbnail = false
        ))
    }

    @Test
    fun thumbnailVideoPosterIsReplacedByFullSizePosterFromOriginalFile() {
        assertTrue(telegramCloudGalleryShouldDecodeFullSizeVideoPoster(
            hasCachedPoster = true, cachedPosterIsThumbnail = true
        ))
    }
}
