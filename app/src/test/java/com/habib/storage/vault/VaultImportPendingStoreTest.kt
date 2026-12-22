package com.habib.storage.vault

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class VaultImportPendingStoreTest {
    private val context: Context
        get() = ApplicationProvider.getApplicationContext()

    @Test
    fun targetFolderDeadlineAndScreenOffGenerationSurviveStoreRecreation() {
        val pending = VaultImportPendingOperation(
            operationToken = "vault-import-1",
            startedAtElapsedRealtime = 90_000L,
            screenOffGeneration = 14,
            targetFolder = "Pictures/Family",
            source = "gallery",
            pickerToken = "android-picker-1",
            vaultKind = VaultKind.FAKE
        )
        VaultImportPendingStore(context).save(pending)

        assertEquals(pending, VaultImportPendingStore(context).read("vault-import-1"))
    }

    @Test
    fun staleOrTokenlessCallbackCannotReadReplaceOrClearCurrentImport() {
        val store = VaultImportPendingStore(context)
        val current = VaultImportPendingOperation(
            operationToken = "current-import",
            startedAtElapsedRealtime = 100_000L,
            screenOffGeneration = 15,
            targetFolder = "Videos/Trips",
            source = "documents",
            pickerToken = "picker-current"
        )
        store.save(current)

        assertNull(store.read(null))
        assertNull(store.read("stale-import"))
        assertFalse(store.updatePickerToken("stale-import", "stale-picker"))
        assertFalse(store.clear("stale-import"))
        assertEquals(current, store.read("current-import"))
        assertTrue(store.clear("current-import"))
        assertNull(store.read("current-import"))
    }

    @Test
    fun pickerTokenCanBeUpdatedOnlyForItsMatchingImportOperation() {
        val store = VaultImportPendingStore(context)
        val original = VaultImportPendingOperation(
            operationToken = "import-token",
            startedAtElapsedRealtime = 110_000L,
            screenOffGeneration = 16,
            targetFolder = "Audio",
            source = "gallery"
        )
        store.save(original)

        assertTrue(store.updatePickerToken("import-token", "picker-token"))
        assertEquals("picker-token", store.read("import-token")?.pickerToken)
        assertFalse(store.updatePickerToken("another-import", "wrong-picker"))
        assertEquals("picker-token", store.read("import-token")?.pickerToken)
    }
}
