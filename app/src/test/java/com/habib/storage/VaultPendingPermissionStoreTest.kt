package com.habib.storage

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class VaultPendingPermissionStoreTest {
    private val context: Context
        get() = ApplicationProvider.getApplicationContext()

    @Test
    fun copyAndMovePermissionTargetsSurviveStoreRecreationAfterScreenLock() {
        val store = VaultPendingPermissionStore(context)
        val copy = VaultPendingPermissionResult(
            operation = "copy",
            token = "copy-token",
            startedAtElapsedRealtime = 12_345L,
            screenOffGeneration = 7,
            fileId = "vault-file-copy"
        )
        store.save(copy)
        assertEquals(copy, VaultPendingPermissionStore(context).read("copy", "copy-token"))
        // Single slot: the copy record must be cleared before a move
        // record may be saved; it is never silently overwritten.
        assertTrue(store.clear("copy", "copy-token"))

        val move = copy.copy(operation = "move", token = "move-token", fileId = "vault-file-move")
        store.save(move)
        assertEquals(move, VaultPendingPermissionStore(context).read("move", "move-token"))
        assertTrue(store.clear("move", "move-token"))
        assertEquals(null, VaultPendingPermissionStore(context).read("move", "move-token"))
    }

    @Test
    fun sourceDeleteConsentRetainsEveryUriAndConfirmedImportCounts() {
        val pending = VaultPendingPermissionResult(
            operation = "source_delete",
            token = "source-delete-token",
            startedAtElapsedRealtime = 55_000L,
            screenOffGeneration = 9,
            sourceUris = listOf(
                Uri.parse("content://media/external/images/media/11"),
                Uri.parse("content://media/external/video/media/22")
            ),
            importedCount = 2,
            unsupportedCount = 1
        )
        VaultPendingPermissionStore(context).save(pending)

        val restoredAfterLockAndCompositionRecreation = VaultPendingPermissionStore(context).read("source_delete", "source-delete-token")
        assertNotNull(restoredAfterLockAndCompositionRecreation)
        assertEquals(pending, restoredAfterLockAndCompositionRecreation)
        VaultPendingPermissionStore(context).clear("source_delete", "source-delete-token")
    }    
    @Test
    fun unlockGenerationSurvivesStoreRecreation() {
        val firstStore = VaultUnlockGenerationStore(context)
        val firstGeneration = firstStore.advance()
        val recreatedStore = VaultUnlockGenerationStore(context)
        assertEquals(firstGeneration, recreatedStore.current())
        assertTrue(recreatedStore.advance() > firstGeneration)
    }

    @Test
    fun expiredPermissionCallbackCannotRelockVaultAfterANewerSuccessfulUnlock() {
        val store = VaultPendingPermissionStore(context)
        val pending = VaultPendingPermissionResult(
            operation = "copy",
            token = "copy-before-reunlock",
            startedAtElapsedRealtime = 77_000L,
            screenOffGeneration = 11,
            fileId = "vault-file",
            unlockGenerationAtStart = 4
        )
        store.save(pending)

        val restoredAfterProcessRecreation =
            VaultPendingPermissionStore(context).read("copy", "copy-before-reunlock")
        assertEquals(pending, restoredAfterProcessRecreation)
        assertTrue(shouldLockVaultForExpiredPermissionCallback(4, 4))
        assertFalse(shouldLockVaultForExpiredPermissionCallback(4, 5))
        assertFalse(shouldLockVaultForExpiredPermissionCallback(4, 6))
        store.clear("copy", "copy-before-reunlock")
    }

    @Test
    fun permissionCallbacksRequireExactOperationAndTokenAndCannotClearReplacement() {
        val store = VaultPendingPermissionStore(context)
        val current = VaultPendingPermissionResult(
            operation = "move",
            token = "move-current",
            startedAtElapsedRealtime = 66_000L,
            screenOffGeneration = 10,
            fileId = "vault-file-current"
        )
        store.save(current)

        assertEquals(null, store.read("copy", "move-current"))
        assertEquals(null, store.read("move", null))
        assertEquals(null, store.read("move", "move-stale"))
        assertFalse(store.clear("move", "move-stale"))
        assertEquals(current, store.read("move", "move-current"))
        assertTrue(store.clear("move", "move-current"))
    }

    @Test
    fun expiredPermissionNoticeSurvivesProcessRecreationUntilSuccessfulUnlockConsumesIt() {
        val firstStore = VaultPendingUnlockNoticeStore(context)
        firstStore.clear(com.habib.storage.vault.VaultKind.ORIGINAL)
        val notice = "The ten-minute permission request limit expired. The pending operation was not applied. Unlock Private Vault and try again."
        firstStore.save(notice, com.habib.storage.vault.VaultKind.ORIGINAL)

        val recreatedAfterProcessDeath = VaultPendingUnlockNoticeStore(context)
        assertEquals(notice, recreatedAfterProcessDeath.read(com.habib.storage.vault.VaultKind.ORIGINAL))
        assertEquals(null, recreatedAfterProcessDeath.read(com.habib.storage.vault.VaultKind.FAKE))
        assertTrue(recreatedAfterProcessDeath.clear(com.habib.storage.vault.VaultKind.ORIGINAL))
        assertEquals(null, VaultPendingUnlockNoticeStore(context).read(com.habib.storage.vault.VaultKind.ORIGINAL))
    }

    @Test
    fun explicitlyDismissedShownNoticeIsAcknowledgedAndDoesNotReturn() {
        val kind = com.habib.storage.vault.VaultKind.ORIGINAL
        val store = VaultPendingUnlockNoticeStore(context)
        assertTrue(store.acknowledgeShownOrWarn(kind))
        store.clear(kind)
        val notice = "A long Vault outcome that must remain available until explicitly dismissed."
        store.save(notice, kind)
        assertEquals(notice, store.consumeNoticeForDisplay(kind))
        assertTrue(store.acknowledgeShownOrWarn(kind))
        assertEquals(null, VaultPendingUnlockNoticeStore(context).read(kind))
        assertTrue(VaultPendingUnlockNoticeStore(context).reappendShownOrWarn(kind))
        assertEquals(null, VaultPendingUnlockNoticeStore(context).read(kind))
    }

    @Test
    fun shownNoticeIsReappendedAfterLockWhenItWasNotDismissed() {
        val kind = com.habib.storage.vault.VaultKind.ORIGINAL
        val store = VaultPendingUnlockNoticeStore(context)
        assertTrue(store.acknowledgeShownOrWarn(kind))
        store.clear(kind)
        val notice = "This notice must return after lock unless the user dismisses it."
        store.save(notice, kind)
        assertEquals(notice, store.consumeNoticeForDisplay(kind))
        assertTrue(VaultPendingUnlockNoticeStore(context).reappendShownOrWarn(kind))
        assertEquals(notice, VaultPendingUnlockNoticeStore(context).read(kind))
        assertEquals(notice, VaultPendingUnlockNoticeStore(context).consumeNoticeForDisplay(kind))
        assertTrue(VaultPendingUnlockNoticeStore(context).acknowledgeShownOrWarn(kind))
        assertEquals(null, VaultPendingUnlockNoticeStore(context).read(kind))
    }

}
