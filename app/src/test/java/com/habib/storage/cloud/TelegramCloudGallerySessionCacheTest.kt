package com.habib.storage.cloud

import android.content.Context
import android.graphics.Bitmap
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class TelegramCloudGallerySessionCacheTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Test
    fun galleryDisposalDoesNotClearVaultSessionMedia() {
        TelegramCloudGallerySessionHolder.clear(context)
        val bitmap = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888)
        TelegramCloudGallerySessionHolder.putImageBitmap("account-a", "entry-1", bitmap)
        assertSame(bitmap, TelegramCloudGallerySessionHolder.imageBitmap("account-a", "entry-1"))
        TelegramCloudGallerySessionHolder.clear(context)
    }

    @Test
    fun vaultLockClearsImageAndVideoMemoryCaches() {
        TelegramCloudGallerySessionHolder.clear(context)
        val image = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
        val poster = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
        TelegramCloudGallerySessionHolder.putImageBitmap("account-a", "entry-1", image)
        TelegramCloudGallerySessionHolder.putVideoPoster("account-a", "entry-2", poster)
        TelegramCloudGallerySessionHolder.clear(context)
        assertNull(TelegramCloudGallerySessionHolder.imageBitmap("account-a", "entry-1"))
        assertNull(TelegramCloudGallerySessionHolder.videoPoster("account-a", "entry-2"))
    }

    @Test
    fun screenOffClearRemovesPlaintextSessionAndMediaBitmaps() {
        TelegramCloudGallerySessionHolder.clear(context)
        val image = Bitmap.createBitmap(12, 12, Bitmap.Config.ARGB_8888)
        val poster = Bitmap.createBitmap(12, 12, Bitmap.Config.ARGB_8888)
        TelegramCloudGallerySessionHolder.putImageBitmap("account-a", "photo", image)
        TelegramCloudGallerySessionHolder.putVideoPoster("account-a", "clip", poster)
        TelegramCloudGallerySessionHolder.rememberPassword("account-a", 6, "screen-secret".toCharArray(), verificationSucceeded = true)

        // The screen-off Vault lock path invokes the same holder clear operation.
        TelegramCloudGallerySessionHolder.clear(context)

        assertFalse(TelegramCloudGallerySessionHolder.hasPassword("account-a", 6))
        assertNull(TelegramCloudGallerySessionHolder.passwordCopy("account-a", 6))
        assertNull(TelegramCloudGallerySessionHolder.imageBitmap("account-a", "photo"))
        assertNull(TelegramCloudGallerySessionHolder.videoPoster("account-a", "clip"))
    }

    @Test
    fun catalogueSurvivesGalleryDisposalButNotVaultLock() {
        TelegramCloudGallerySessionHolder.clear(context)
        TelegramCloudGallerySessionHolder.previewService(context)
        val entry = TelegramCloudCatalogEntry(
            entryId = "entry-1",
            displayName = "photo.jpg",
            mimeType = "image/jpeg",
            folderPath = "",
            originalSizeBytes = 100L,
            encryptedSizeBytes = 132L,
            opaqueFileName = "opaque",
            messageId = 10L,
            remoteFileId = "remote",
            uploadedAtEpochMillis = 1L
        )
        val snapshot = TelegramCloudCatalogSnapshot(
            revision = 1L,
            updatedAtEpochMillis = 1L,
            entries = listOf(entry)
        )
        val catalogue = TelegramCloudAccountCatalog(
            accountId = "account-a",
            accountName = "Account A",
            snapshot = snapshot,
            channelId = 123L
        )
        val sessionEpoch = TelegramCloudGallerySessionHolder.captureSessionEpoch(context)
        TelegramCloudGallerySessionHolder.establish(catalogue, generation = 4, expectedEpoch = sessionEpoch)

        // A child Gallery can leave and return without reloading its catalogue.
        assertSame(catalogue, TelegramCloudGallerySessionHolder.catalog("account-a", 4))
        assertNull(TelegramCloudGallerySessionHolder.catalog("account-b", 4))
        assertNull(TelegramCloudGallerySessionHolder.catalog("account-a", 5))

        TelegramCloudGallerySessionHolder.clear(context)
        assertNull(TelegramCloudGallerySessionHolder.catalog("account-a", 4))
    }

    @Test
    fun mediaCacheIsScopedByAccountAndEntry() {
        TelegramCloudGallerySessionHolder.clear(context)
        val first = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
        val second = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
        TelegramCloudGallerySessionHolder.putImageBitmap("account-a", "entry-1", first)
        TelegramCloudGallerySessionHolder.putImageBitmap("account-b", "entry-1", second)
        assertSame(first, TelegramCloudGallerySessionHolder.imageBitmap("account-a", "entry-1"))
        assertSame(second, TelegramCloudGallerySessionHolder.imageBitmap("account-b", "entry-1"))
        assertNull(TelegramCloudGallerySessionHolder.imageBitmap("account-a", "entry-2"))
        TelegramCloudGallerySessionHolder.clear(context)
    }

    @Test
    fun sessionPasswordIsScopedToAccountAndLockGenerationAndClearedOnLock() {
        TelegramCloudGallerySessionHolder.clear(context)
        val secret = "cloud-secret".toCharArray()
        TelegramCloudGallerySessionHolder.rememberPassword("account-a", 4, secret, verificationSucceeded = true)
        secret.fill(Char.MIN_VALUE)
        assertTrue(TelegramCloudGallerySessionHolder.hasPassword("account-a", 4))
        assertNull(TelegramCloudGallerySessionHolder.passwordCopy("account-b", 4))
        assertNull(TelegramCloudGallerySessionHolder.passwordCopy("account-a", 5))
        val copy = TelegramCloudGallerySessionHolder.passwordCopy("account-a", 4)
        val expected = "cloud-secret".toCharArray()
        assertTrue(copy!!.contentEquals(expected))
        copy.fill(Char.MIN_VALUE)
        expected.fill(Char.MIN_VALUE)
        TelegramCloudGallerySessionHolder.clear(context)
        assertFalse(TelegramCloudGallerySessionHolder.hasPassword("account-a", 4))
        assertNull(TelegramCloudGallerySessionHolder.passwordCopy("account-a", 4))
    }

    @Test
    fun replacingSessionPasswordChangesAccountScope() {
        TelegramCloudGallerySessionHolder.clear(context)
        TelegramCloudGallerySessionHolder.rememberPassword("account-a", 8, "first".toCharArray(), verificationSucceeded = true)
        TelegramCloudGallerySessionHolder.rememberPassword("account-b", 8, "second".toCharArray(), verificationSucceeded = true)
        assertNull(TelegramCloudGallerySessionHolder.passwordCopy("account-a", 8))
        val current = TelegramCloudGallerySessionHolder.passwordCopy("account-b", 8)
        val expected = "second".toCharArray()
        assertTrue(current!!.contentEquals(expected))
        current.fill(Char.MIN_VALUE)
        expected.fill(Char.MIN_VALUE)
        TelegramCloudGallerySessionHolder.clear(context)
    }

    @Test
    fun failedInitialPasswordAttemptDoesNotCreateSessionCredential() {
        TelegramCloudGallerySessionHolder.clear()
        val attempted = "incorrect".toCharArray()
        TelegramCloudGallerySessionHolder.rememberPassword("account-a", 2, attempted, verificationSucceeded = false)
        assertFalse(TelegramCloudGallerySessionHolder.hasPassword("account-a", 2))
        assertNull(TelegramCloudGallerySessionHolder.passwordCopy("account-a", 2))
    }


    @Test
    fun authenticatedSessionPasswordIsAvailableForCacheMissPreviewWithoutPrompt() {
        TelegramCloudGallerySessionHolder.clear()
        val secret = "session-key".toCharArray()
        TelegramCloudGallerySessionHolder.rememberPassword("account-a", 9, secret, verificationSucceeded = true)
        secret.fill(Char.MIN_VALUE)

        val entry = TelegramCloudCatalogEntry(
            entryId = "new-entry",
            displayName = "new-photo.jpg",
            mimeType = "image/jpeg",
            folderPath = "",
            originalSizeBytes = 100L,
            encryptedSizeBytes = 132L,
            opaqueFileName = "opaque-new",
            messageId = 20L,
            remoteFileId = "remote-new",
            uploadedAtEpochMillis = 2L
        )
        val session = TelegramCloudAuthenticatedPreviewSession(
            accountId = "account-a",
            channelId = 123L,
            generation = 9,
            snapshot = TelegramCloudCatalogSnapshot(2L, 2L, listOf(entry))
        )
        assertEquals(
            TelegramCloudPreviewSessionDecision.AUTHENTICATED_CACHE_MISS,
            session.decide("account-a", entry, 9, cacheHit = false)
        )
        assertTrue(TelegramCloudGallerySessionHolder.hasPassword("account-a", 9))
        val copy = TelegramCloudGallerySessionHolder.passwordCopy("account-a", 9)
        val expected = "session-key".toCharArray()
        assertTrue(copy!!.contentEquals(expected))
        copy.fill(Char.MIN_VALUE)
        expected.fill(Char.MIN_VALUE)
        TelegramCloudGallerySessionHolder.clear()
    }

}
