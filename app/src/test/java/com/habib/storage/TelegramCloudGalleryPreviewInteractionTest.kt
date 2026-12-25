package com.habib.storage

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TelegramCloudGalleryPreviewInteractionTest {
    @Test
    fun addMediaRemainsEnabledDuringGalleryPreviewAndRenameWork() {
        assertTrue(
            telegramCloudGalleryAddMediaEnabled(
                galleryBusy = true,
                previewBusy = true,
                renameBusy = true,
                deleteBusy = false,
                batchDeleteBusy = false
            )
        )
    }

    @Test
    fun addMediaIsDisabledDuringSingleOrBatchDelete() {
        assertFalse(
            telegramCloudGalleryAddMediaEnabled(
                galleryBusy = false,
                previewBusy = false,
                renameBusy = false,
                deleteBusy = true,
                batchDeleteBusy = false
            )
        )
        assertFalse(
            telegramCloudGalleryAddMediaEnabled(
                galleryBusy = false,
                previewBusy = false,
                renameBusy = false,
                deleteBusy = false,
                batchDeleteBusy = true
            )
        )
    }

    @Test
    fun addMediaLabelMatchesPhotosAndVideosCategory() {
        assertTrue(telegramCloudGalleryAddMediaLabel("Photos") == "+ Add Photos")
        assertTrue(telegramCloudGalleryAddMediaLabel("Videos") == "+ Add Videos")
    }

    @Test
    fun cacheHitChoosesDirectViewerPath() {
        assertTrue(telegramCloudGalleryShouldOpenPreviewDirectly(hasCachedFile = true))
    }

    @Test
    fun cacheMissKeepsPasswordDialogPath() {
        assertFalse(telegramCloudGalleryShouldOpenPreviewDirectly(hasCachedFile = false))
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
    fun previewAndGridSaveToVaultActionsUseTheSameVaultImportPath() {
        val entry = "telegram-cloud-entry"
        var calls = 0
        val save: (String, CharArray) -> Unit = { savedEntry, password ->
            assertTrue(savedEntry == entry)
            assertTrue(password.isEmpty())
            calls++
        }
        telegramCloudGalleryRequestSaveToVault(entry, save) // Preview More menu
        telegramCloudGalleryRequestSaveToVault(entry, save) // Grid cell menu
        assertTrue(calls == 2)
    }

    @Test
    fun cachedCloudFileOrSessionPasswordAvoidsVaultPasswordPrompt() {
        assertTrue(telegramCloudGalleryCanSaveToVaultWithoutPassword(
            hasSessionPassword = true, hasCachedFile = false
        ))
        assertTrue(telegramCloudGalleryCanSaveToVaultWithoutPassword(
            hasSessionPassword = false, hasCachedFile = true
        ))
        assertTrue(telegramCloudGalleryCanSaveToVaultWithoutPassword(
            hasSessionPassword = true, hasCachedFile = true
        ))
        assertFalse(telegramCloudGalleryCanSaveToVaultWithoutPassword(
            hasSessionPassword = false, hasCachedFile = false
        ))
    }

    @Test
    fun vaultImportIdentityIsStablePerTelegramAccountAndEntry() {
        val first = telegramCloudVaultImportFileId("account-1", "entry-1")
        assertTrue(first == telegramCloudVaultImportFileId("account-1", "entry-1"))
        assertFalse(first == telegramCloudVaultImportFileId("account-2", "entry-1"))
        assertFalse(first == telegramCloudVaultImportFileId("account-1", "entry-2"))
    }

    @Test
    fun VaultDuplicateCheckCoversActiveAndRecycleBinEntries() {
        val activeId = "active-file"
        val recycledId = "recycled-file"
        assertTrue(telegramCloudVaultImportAlreadyExists(
            activeFileIds = setOf(activeId),
            recycleBinFileIds = emptySet(),
            targetFileId = activeId
        ))
        assertTrue(telegramCloudVaultImportAlreadyExists(
            activeFileIds = emptySet(),
            recycleBinFileIds = setOf(recycledId),
            targetFileId = recycledId
        ))
        assertFalse(telegramCloudVaultImportAlreadyExists(
            activeFileIds = setOf(activeId),
            recycleBinFileIds = setOf(recycledId),
            targetFileId = "not-imported"
        ))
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
