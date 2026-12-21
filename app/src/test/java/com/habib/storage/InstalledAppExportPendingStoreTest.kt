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
        store.savePending(current)

        assertNull(store.readPending(null))
        assertNull(store.readPending("old-export"))
        assertFalse(store.clearPending("old-export"))
        assertEquals(current, store.readPending("current-export"))
        assertTrue(store.clearPending("current-export"))
        assertNull(store.readPending("current-export"))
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
