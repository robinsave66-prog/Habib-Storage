package com.habib.storage.cloud

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CloudDownloadLocationRepositoryTest {
    private val context: Context
        get() = ApplicationProvider.getApplicationContext()

    @Test
    fun savesAndRestoresSelectedTreeUriAndLabel() {
        val repository = CloudDownloadLocationRepository(context)
        val tree = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3ADownloads")
        repository.saveLocation(tree, "Downloads")

        val restored = CloudDownloadLocationRepository(context).getLocation()
        assertEquals(tree, restored?.treeUri)
        assertEquals("Downloads", restored?.displayName)
    }

    @Test
    fun clearRemovesOnlyTheSavedDownloadLocation() {
        val repository = CloudDownloadLocationRepository(context)
        repository.saveLocation(
            Uri.parse("content://com.android.externalstorage.documents/tree/primary%3ADocuments"),
            "Documents"
        )

        repository.clearLocation()

        assertNull(repository.getLocation())
    }

    @Test
    fun rejectsNonTreeAndNonContentUris() {
        val repository = CloudDownloadLocationRepository(context)
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            repository.saveLocation(Uri.parse("content://provider/document/primary%3ADownloads"), "Downloads")
        }
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            repository.saveLocation(Uri.parse("file:///storage/emulated/0/Download"), "Downloads")
        }
    }
}
