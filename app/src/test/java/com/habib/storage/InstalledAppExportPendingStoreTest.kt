package com.habib.storage

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class InstalledAppExportPendingStoreTest {
    private val context: Context
        get() = ApplicationProvider.getApplicationContext()

    @Test
    fun selectedPackagesAndPendingExportSurviveStoreRecreation() {
        val selected = setOf("com.example.alpha", "com.example.beta")
        val store = InstalledAppExportPendingStore(context)
        store.saveSelection(selected)
        store.savePending(
            InstalledAppExportPendingOperation(
                token = "export-token-1",
                startedAtElapsedRealtime = 45_000L,
                screenOffGeneration = 8,
                selectedPackages = selected
            )
        )

        val recreated = InstalledAppExportPendingStore(context)
        assertEquals(selected, recreated.readSelection())
        val restored = recreated.readPending("export-token-1")
        assertNotNull(restored)
        assertEquals(45_000L, restored?.startedAtElapsedRealtime)
        assertEquals(8, restored?.screenOffGeneration)
        assertEquals(selected, restored?.selectedPackages)
    }

    @Test
    fun tokenlessOrStaleExportCallbackCannotReadOrClearCurrentOperation() {
        val store = InstalledAppExportPendingStore(context)
        val first = InstalledAppExportPendingOperation(
            token = "old-export",
            startedAtElapsedRealtime = 50_000L,
            screenOffGeneration = 3,
            selectedPackages = setOf("com.example.old")
        )
        val current = first.copy(
            token = "current-export",
            startedAtElapsedRealtime = 60_000L,
            screenOffGeneration = 4,
            selectedPackages = setOf("com.example.current")
        )
        store.savePending(first)
        // Backstop: a different pending export is never silently
        // overwritten; the first record stays intact.
        val overwrite = runCatching { store.savePending(current) }
        assertTrue(overwrite.isFailure)
        assertTrue(overwrite.exceptionOrNull() is IllegalStateException)
        assertEquals(first, store.readPending("old-export"))
        assertNull(store.readPending("current-export"))

        assertTrue(store.clearPending("old-export"))
        store.savePending(current)

        assertNull(store.readPending(null))
        assertNull(store.readPending("old-export"))
        assertFalse(store.clearPending("old-export"))
        assertEquals(current, store.readPending("current-export"))
        assertTrue(store.clearPending("current-export"))
        assertNull(store.readPending("current-export"))
    }

    @Test
    fun savePendingBackstopRefusesDifferentOrCorruptButAllowsSameToken() {
        context.getSharedPreferences("installed_app_export_pending_v1", Context.MODE_PRIVATE)
            .edit().remove("pending_export").commit()
        val store = InstalledAppExportPendingStore(context)
        val first = InstalledAppExportPendingOperation(
            token = "export-first",
            startedAtElapsedRealtime = 80_000L,
            screenOffGeneration = 5,
            selectedPackages = setOf("com.example.first")
        )
        store.savePending(first)

        // Different token: fails closed, first record intact.
        val overwrite = runCatching {
            store.savePending(first.copy(token = "export-second"))
        }
        assertTrue(overwrite.isFailure)
        assertTrue(overwrite.exceptionOrNull() is IllegalStateException)
        assertEquals(first, store.readPending("export-first"))
        assertNull(store.readPending("export-second"))

        // Same token re-save succeeds (the markExecuting phase update).
        assertTrue(store.markExecuting("export-first", "content://tree/export"))
        val executing = store.readPending("export-first")
        assertEquals(
            InstalledAppExportPendingOperation.PHASE_EXECUTING,
            executing?.phase
        )
        assertEquals("content://tree/export", executing?.destinationUri)
        store.savePending(first)
        assertEquals(first, store.readPending("export-first"))
        assertTrue(store.clearPending("export-first"))

        // Corrupt record: also blocks until cleared/reported.
        context.getSharedPreferences("installed_app_export_pending_v1", Context.MODE_PRIVATE)
            .edit().putString("pending_export", "{not json").commit()
        assertTrue(store.hasCorruptRecord())
        assertTrue(runCatching { store.savePending(first) }.isFailure)
        assertTrue(store.hasCorruptRecord())
        assertTrue(store.clearCorruptRecord())
        store.savePending(first)
        assertEquals(first, store.readPending("export-first"))
        assertTrue(store.clearPending("export-first"))
    }

    @Test
    fun replacingPendingExportDoesNotChangePreviouslySavedSelection() {
        val store = InstalledAppExportPendingStore(context)
        store.saveSelection(setOf("com.example.selected"))
        store.savePending(
            InstalledAppExportPendingOperation(
                token = "export-token",
                startedAtElapsedRealtime = 70_000L,
                screenOffGeneration = 12,
                selectedPackages = setOf("com.example.selected")
            )
        )
        store.saveSelection(emptySet())

        assertEquals(emptySet<String>(), store.readSelection())
        assertEquals(
            setOf("com.example.selected"),
            store.readPending("export-token")?.selectedPackages
        )
    }
}
