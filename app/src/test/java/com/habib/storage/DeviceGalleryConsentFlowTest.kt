package com.habib.storage

import android.app.Activity
import android.database.MatrixCursor
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import android.content.Context
import android.provider.MediaStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DeviceGalleryConsentFlowTest {
    private fun row(isTrashed: Int): MatrixCursor =
        MatrixCursor(arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.IS_TRASHED)).apply {
            addRow(arrayOf(42L, isTrashed))
        }

    @Test
    fun expiredRestoreConsentDistinguishesStillTrashedRestoredAndMissingFiles() {
        val stillTrashed = galleryConsentFileState(row(1))
        val restored = galleryConsentFileState(row(0))
        val missing = galleryConsentFileState(
            MatrixCursor(arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.IS_TRASHED))
        )
        assertEquals(GalleryConsentFileState.TRASHED, stillTrashed)
        assertEquals(GalleryConsentFileState.ACTIVE, restored)
        assertEquals(GalleryConsentFileState.MISSING, missing)
        assertFalse(galleryConsentActionConfirmed("restore", stillTrashed) == true)
        assertTrue(galleryConsentActionConfirmed("restore", restored) == true)
        assertFalse(galleryConsentActionConfirmed("restore", missing) == true)
    }

    @Test
    fun expiredTrashAndPermanentDeleteUseActualProviderState() {
        assertTrue(galleryConsentActionConfirmed("trash", galleryConsentFileState(row(1))) == true)
        assertFalse(galleryConsentActionConfirmed("trash", galleryConsentFileState(row(0))) == true)
        val missing = galleryConsentFileState(
            MatrixCursor(arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.IS_TRASHED))
        )
        assertTrue(galleryConsentActionConfirmed("permanent", missing) == true)
        assertTrue(galleryConsentActionConfirmed("vault_move", missing) == true)
    }
    @Test
    fun unknownProviderStateIsNeverReportedAsConfirmedRemovalOrRestore() {
        assertFalse(galleryConsentActionConfirmed("vault_move", GalleryConsentFileState.UNKNOWN) == true)
        assertFalse(galleryConsentActionConfirmed("permanent", GalleryConsentFileState.UNKNOWN) == true)
        assertFalse(galleryConsentActionConfirmed("restore", GalleryConsentFileState.MISSING) == true)
    }

    @Test
    fun pendingTrashRestoreConsentSurvivesStoreRecreationUntilActualResultIsConsumed() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val store = GalleryPendingConsentStore(context)
        val targets = listOf(
            Uri.parse("content://media/external/images/media/42"),
            Uri.parse("content://media/external/video/media/84")
        )
        store.save(targets, "restore", "restore-token-1")
        val restoredAfterCompositionRecreation = GalleryPendingConsentStore(context).read()
        assertEquals("restore", restoredAfterCompositionRecreation?.action)
        assertEquals(targets, restoredAfterCompositionRecreation?.uris)
        assertEquals("restore-token-1", restoredAfterCompositionRecreation?.token)
        // A stale callback must not clear another operation's pending consent.
        GalleryPendingConsentStore(context).clear("stale-token")
        assertEquals("restore", GalleryPendingConsentStore(context).read()?.action)
        GalleryPendingConsentStore(context).clear("restore-token-1")
        assertEquals(null, GalleryPendingConsentStore(context).read())
    }

    @Test
    fun pendingVaultSourceDeleteConsentRetainsActionAndEveryOriginalUri() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val store = GalleryPendingConsentStore(context)
        val target = Uri.parse("content://media/external/images/media/123")
        store.save(listOf(target), "vault_move", "vault-move-token-1")
        val restored = GalleryPendingConsentStore(context).read()
        assertEquals("vault_move", restored?.action)
        assertEquals(listOf(target), restored?.uris)
        assertEquals("vault-move-token-1", restored?.token)
        store.clear("stale-token")
        assertEquals("vault_move", store.read()?.action)
        store.clear("vault-move-token-1")
        assertEquals(null, store.read())
    }

    @Test
    fun galleryRenameAndFolderOperationsSurviveStoreRecreationWithExactToken() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val store = GalleryPendingOperationStore(context)
        val uri = Uri.parse("content://media/external/images/media/777")
        val folder = GalleryPendingOperation(
            operation = "folder",
            token = "folder-launch-1",
            startedAtElapsedRealtime = 12_345L,
            screenOffGeneration = 4,
            mediaUri = uri,
            mediaId = 777L,
            mediaName = "photo.jpg",
            album = "Camera",
            sizeBytes = 4096L,
            dateAdded = 123L,
            isVideo = false,
            isAudio = false,
            isTrashed = false,
            durationMs = null,
            action = "Move"
        )

        store.save(folder)

        val restored = GalleryPendingOperationStore(context).read("folder", "folder-launch-1")
        assertEquals(folder, restored)
        assertEquals(null, GalleryPendingOperationStore(context).read("folder", "stale-launch"))
        assertFalse(GalleryPendingOperationStore(context).clear("folder", "stale-launch"))
        assertEquals(folder, GalleryPendingOperationStore(context).read("folder", "folder-launch-1"))
        assertTrue(GalleryPendingOperationStore(context).clear("folder", "folder-launch-1"))
        assertEquals(null, GalleryPendingOperationStore(context).read("folder", "folder-launch-1"))
    }

    @Test
    fun renameCallbackRequiresRestoredOperationAndExactNonExpiredToken() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val token = "rename-flow-token-${System.nanoTime()}"
        val pending = GalleryPendingOperation(
            operation = "rename",
            token = token,
            startedAtElapsedRealtime = 31_000L,
            screenOffGeneration = 5,
            mediaUri = Uri.parse("content://media/external/images/media/889"),
            mediaId = 889L,
            mediaName = "before.jpg",
            album = "Camera",
            sizeBytes = 1024L,
            dateAdded = 789L,
            isVideo = false,
            isAudio = false,
            isTrashed = false,
            durationMs = null,
            newName = "after.jpg"
        )
        GalleryPendingOperationStore(context).save(pending)

        val restoredAfterActivityRecreation =
            GalleryPendingOperationStore(context).read("rename", token)
        assertEquals(pending, restoredAfterActivityRecreation)
        assertTrue(
            galleryRenameCallbackMayApply(
                restoredAfterActivityRecreation, token, Activity.RESULT_OK, expired = false
            )
        )
        assertFalse(
            galleryRenameCallbackMayApply(
                restoredAfterActivityRecreation, "stale-token", Activity.RESULT_OK, expired = false
            )
        )
        assertFalse(
            galleryRenameCallbackMayApply(
                GalleryPendingOperationStore(context).read("rename", null),
                null,
                Activity.RESULT_OK,
                expired = false
            )
        )
        assertFalse(
            galleryRenameCallbackMayApply(
                restoredAfterActivityRecreation, token, Activity.RESULT_OK, expired = true
            )
        )
        GalleryPendingOperationStore(context).clear("rename", token)
    }

    @Test
    fun staleGalleryRenameCallbackCannotConsumeReplacementOperation() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val store = GalleryPendingOperationStore(context)
        val uri = Uri.parse("content://media/external/images/media/888")
        fun rename(token: String, newName: String) = GalleryPendingOperation(
            operation = "rename",
            token = token,
            startedAtElapsedRealtime = 22_000L,
            screenOffGeneration = 2,
            mediaUri = uri,
            mediaId = 888L,
            mediaName = "before.jpg",
            album = "Camera",
            sizeBytes = 512L,
            dateAdded = 456L,
            isVideo = false,
            isAudio = false,
            isTrashed = false,
            durationMs = null,
            newName = newName
        )

        store.save(rename("rename-old", "old-name.jpg"))
        // Backstop: a different pending rename is never silently
        // overwritten; the previous record stays intact.
        val overwrite = runCatching { store.save(rename("rename-current", "new-name.jpg")) }
        assertTrue(overwrite.isFailure)
        assertTrue(overwrite.exceptionOrNull() is IllegalStateException)
        assertEquals("old-name.jpg", store.read("rename", "rename-old")?.newName)
        assertEquals(null, store.read("rename", "rename-current"))

        assertTrue(store.clear("rename", "rename-old"))
        store.save(rename("rename-current", "new-name.jpg"))

        assertEquals(null, store.read("rename", "rename-old"))
        assertEquals("new-name.jpg", store.read("rename", "rename-current")?.newName)
        assertFalse(store.clear("rename", "rename-old"))
        assertEquals("new-name.jpg", store.read("rename", "rename-current")?.newName)
        assertTrue(store.clear("rename", "rename-current"))
    }

    @Test
    fun folderMoveRequiresProviderConfirmedRemovalAndKeepsCopyFallbackTruthful() {
        assertTrue(
            galleryConsentActionConfirmed("folder_move", GalleryConsentFileState.TRASHED) == true
        )
        assertFalse(
            galleryConsentActionConfirmed("folder_move", GalleryConsentFileState.ACTIVE) == true
        )
        assertFalse(
            galleryConsentActionConfirmed("folder_move", GalleryConsentFileState.UNKNOWN) == true
        )
    }

}
