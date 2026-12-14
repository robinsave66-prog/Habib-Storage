package com.habib.storage

import com.habib.storage.vault.VaultCatalogFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class VaultPreviewNavigationTest {
    private fun file(id: String, folder: String, mime: String) = VaultCatalogFile(
        fileId = id,
        encryptedName = "$id",
        encryptedFolder = folder,
        encryptedMimeType = mime,
        createdAtEpochMillis = 1L,
        originalSizeBytes = 10L,
        encryptedObjectSizeBytes = 26L
    )

    @Test
    fun movesToNextAndPreviousPreviewableFileInFolderOrder() {
        val files = listOf(
            file("a", "Photos", "image/jpeg"),
            file("b", "Photos", "image/png"),
            file("c", "Photos", "application/pdf")
        )

        assertEquals("b", VaultPreviewNavigation.adjacent(files, "a", "Photos", +1)?.fileId)
        assertEquals("b", VaultPreviewNavigation.adjacent(files, "c", "Photos", -1)?.fileId)
    }

    @Test
    fun skipsUnsupportedFilesAndDoesNotCrossFolderBoundary() {
        val files = listOf(
            file("a", "Photos", "image/jpeg"),
            file("text", "Photos", "text/plain"),
            file("other", "Files", "image/png"),
            file("b", "Photos", "video/mp4")
        )

        assertEquals("b", VaultPreviewNavigation.adjacent(files, "a", "Photos", +1)?.fileId)
        assertNull(VaultPreviewNavigation.adjacent(files, "b", "Photos", +1))
        assertNull(VaultPreviewNavigation.adjacent(files, "other", "Files", +1))
    }

    @Test
    fun picturesFolderIncludesPhotosAlias() {
        val files = listOf(
            file("a", "Pictures", "image/jpeg"),
            file("b", "Photos", "image/png")
        )

        assertEquals("b", VaultPreviewNavigation.adjacent(files, "a", "Pictures", +1)?.fileId)
    }
}
