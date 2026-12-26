package com.habib.storage

import kotlinx.coroutines.runBlocking

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TelegramCloudGalleryPreviewInteractionTest {
    @Test
    fun vaultGalleryAddMediaForwardsExactAccountAndBothCategories() {
        listOf("vault-account-01", "vault-account-02").forEach { accountId ->
            listOf("Photos", "Videos").forEach { category ->
                var received: Pair<String, String>? = null
                val callback: (String, String) -> Unit = { selectedAccount, selectedCategory ->
                    received = selectedAccount to selectedCategory
                }

                // The Vault screen passes this callback to Cloud Gallery; the button dispatches it.
                telegramCloudGalleryRequestAddMedia(accountId, category, callback)

                assertEquals(accountId to category, received)
            }
        }
    }

    @Test
    fun mainGalleryAddMediaKeepsAccountTabAndNavigationRoutingOrder() {
        val events = mutableListOf<String>()
        val callback = telegramCloudGalleryCreateAddMediaHandler(
            selectTargetAccount = { events += "account:$it" },
            setPickerTab = { events += "tab:$it" },
            navigateTo = { events += "navigate:$it" }
        )

        callback("main-account-02", "Videos")

        assertEquals(
            listOf("account:main-account-02", "tab:Videos", "navigate:Upload Manager"),
            events
        )
    }

    @Test
    fun addMediaRemainsEnabledWhenNoDeleteIsRunning() {
        assertTrue(
            telegramCloudGalleryAddMediaEnabled(
                deleteBusy = false,
                batchDeleteBusy = false
            )
        )
    }

    @Test
    fun addMediaIsDisabledDuringSingleOrBatchDelete() {
        assertFalse(
            telegramCloudGalleryAddMediaEnabled(
                deleteBusy = true,
                batchDeleteBusy = false
            )
        )
        assertFalse(
            telegramCloudGalleryAddMediaEnabled(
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
    @Test
    fun uncachedVideoThumbnailWaitsForPreviewInsteadOfStartingFullDownload() {
        assertFalse(telegramCloudThumbnailShouldDownload(hasCachedPreview = false, isVideo = true))
        assertFalse(telegramCloudThumbnailShouldDownload(hasCachedPreview = true, isVideo = true))
        assertTrue(telegramCloudThumbnailShouldDownload(hasCachedPreview = false, isVideo = false))
    }

    @Test
    fun largePhotoDoesNotDownloadOriginalOnlyToMakeThumbnail() {
        val largePhotoBytes = 600L * 1024L * 1024L
        assertFalse(
            telegramCloudThumbnailShouldDownload(
                hasCachedPreview = false,
                isVideo = false,
                originalSizeBytes = largePhotoBytes
            )
        )
    }

    @Test
    fun cachedLargePhotoCanStillGenerateThumbnailWithoutDownloadingAgain() {
        val largePhotoBytes = 900L * 1024L * 1024L
        assertFalse(
            telegramCloudThumbnailShouldDownload(
                hasCachedPreview = true,
                isVideo = false,
                originalSizeBytes = largePhotoBytes
            )
        )
        assertTrue(telegramCloudThumbnailCanUseCachedPreview(hasCachedPreview = true))
        assertFalse(telegramCloudThumbnailCanUseCachedPreview(hasCachedPreview = false))
    }

    @Test
    fun smallUncachedPhotoMayDownloadWithinSeparateThumbnailLimit() {
        assertTrue(
            telegramCloudThumbnailShouldDownload(
                hasCachedPreview = false,
                isVideo = false,
                originalSizeBytes = TELEGRAM_CLOUD_GALLERY_THUMBNAIL_MAX_DOWNLOAD_BYTES
            )
        )
        assertFalse(
            telegramCloudThumbnailShouldDownload(
                hasCachedPreview = false,
                isVideo = false,
                originalSizeBytes = TELEGRAM_CLOUD_GALLERY_THUMBNAIL_MAX_DOWNLOAD_BYTES + 1L
            )
        )
    }


    @Test
    fun epochMismatchForGalleryMutationsAlwaysOffersRefreshAndRetry() {
        listOf("Cloud Gallery unlock", "Refresh", "Rename", "Delete", "Batch delete").forEach { operation ->
            val message = telegramCloudEpochMismatchRetryMessage(operation)
            assertTrue(message.contains(operation))
            assertTrue(message.contains("Refresh Cloud Gallery"))
            assertTrue(message.contains("retry"))
        }
    }


    @Test
    fun authenticatedGridTapStartsPreviewProgressImmediately() {
        assertTrue(telegramCloudGalleryShouldStartPreviewImmediately(hasSessionPassword = true))
        assertFalse(telegramCloudGalleryShouldStartPreviewImmediately(hasSessionPassword = false))
    }

    @Test
    fun failedPreviewOffersRetryAction() {
        assertEquals("Retry", telegramCloudGalleryPreviewActionLabel(hasError = true))
        assertEquals("Preview", telegramCloudGalleryPreviewActionLabel(hasError = false))
    }


    @Test
    fun busyPreviewDialogBackAndDismissRequestCancelTheSameOperation() {
        assertEquals(
            TelegramCloudPreviewBackAction.CANCEL,
            telegramCloudGalleryPreviewBackAction(
                isBusy = true, vaultImportHandedOff = false, cancelAlreadyRequested = false
            )
        )
    }

    @Test
    fun repeatedBackDoesNotRequestAnotherCancelOperation() {
        assertEquals(
            TelegramCloudPreviewBackAction.NONE,
            telegramCloudGalleryPreviewBackAction(
                isBusy = true, vaultImportHandedOff = false, cancelAlreadyRequested = true
            )
        )
    }

    @Test
    fun BackDuringVaultHandoffShowsWorkingInsteadOfFalseCancellation() {
        assertEquals(
            TelegramCloudPreviewBackAction.SHOW_WORKING,
            telegramCloudGalleryPreviewBackAction(
                isBusy = true, vaultImportHandedOff = true, cancelAlreadyRequested = false
            )
        )
    }

    @Test
    fun screenThumbnailLeaseReleasesExactlyOnceWhenCancellationHitsAcquisitionHandoff() = runBlocking {
        val file = java.io.File.createTempFile("gallery-thumbnail-lease", ".tmp")
        var releases = 0
        try {
            val failure = runCatching {
                withTelegramCloudThumbnailLease(
                    acquire = { onLeaseAcquired ->
                        onLeaseAcquired(file)
                        throw kotlinx.coroutines.CancellationException("cancel at thumbnail hand-off")
                    },
                    release = {
                        assertEquals(file, it)
                        releases++
                    },
                    consume = { error("A cancelled acquisition must never decode the file.") }
                )
            }.exceptionOrNull()
            assertTrue(failure is kotlinx.coroutines.CancellationException)
            assertEquals("The thumbnail screen must release the handed-off cache lease once.", 1, releases)
        } finally {
            file.delete()
        }
    }

    @Test
    fun screenThumbnailLeaseReleasesReturnedFileOnceAfterDecode() = runBlocking {
        val file = java.io.File.createTempFile("gallery-thumbnail-decode", ".tmp")
        var releases = 0
        try {
            val decoded = withTelegramCloudThumbnailLease(
                acquire = { onLeaseAcquired ->
                    onLeaseAcquired(file)
                    file
                },
                release = {
                    assertEquals(file, it)
                    releases++
                },
                consume = { it.name }
            )
            assertEquals(file.name, decoded)
            assertEquals(1, releases)
        } finally {
            file.delete()
        }
    }

}
