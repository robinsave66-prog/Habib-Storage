package com.habib.storage

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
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
            startedAtElapsedRealtime = 12_345L,
            screenOffGeneration = 7,
            fileId = "vault-file-copy"
        )
        store.save(copy)
        assertEquals(copy, VaultPendingPermissionStore(context).read())

        val move = copy.copy(operation = "move", fileId = "vault-file-move")
        store.save(move)
        assertEquals(move, VaultPendingPermissionStore(context).read())
        store.clear()
        assertEquals(null, VaultPendingPermissionStore(context).read())
    }

    @Test
    fun sourceDeleteConsentRetainsEveryUriAndConfirmedImportCounts() {
        val pending = VaultPendingPermissionResult(
            operation = "source_delete",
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

        val restoredAfterLockAndCompositionRecreation = VaultPendingPermissionStore(context).read()
        assertNotNull(restoredAfterLockAndCompositionRecreation)
        assertEquals(pending, restoredAfterLockAndCompositionRecreation)
        VaultPendingPermissionStore(context).clear()
    }
}
