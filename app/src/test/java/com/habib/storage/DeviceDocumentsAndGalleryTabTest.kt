package com.habib.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceDocumentsAndGalleryTabTest {
    @Test
    fun initialTabSelectsRequestedMediaTab() {
        assertEquals("Photos", resolveGalleryInitialTab(false, "Photos"))
        assertEquals("Videos", resolveGalleryInitialTab(false, "Videos"))
        assertEquals("Audio", resolveGalleryInitialTab(false, "Audio"))
    }

    @Test
    fun albumsModeKeepsPrecedenceAndUnknownTabFallsBackToPhotos() {
        assertEquals("Albums", resolveGalleryInitialTab(true, "Videos"))
        assertEquals("Photos", resolveGalleryInitialTab(false, "Unknown"))
    }

    @Test
    fun documentMimeFilterAcceptsSupportedOfficeAndArchiveTypes() {
        assertTrue(isSupportedDocumentMimeType("application/pdf"))
        assertTrue(isSupportedDocumentMimeType("application/vnd.openxmlformats-officedocument.wordprocessingml.document"))
        assertTrue(isSupportedDocumentMimeType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"))
        assertTrue(isSupportedDocumentMimeType("application/zip"))
        assertFalse(isSupportedDocumentMimeType("image/jpeg"))
        assertFalse(isSupportedDocumentMimeType("audio/mpeg"))
    }

    @Test
    fun documentMimeFilterIgnoresParametersAndCase() {
        assertTrue(isSupportedDocumentMimeType("Application/PDF; charset=binary"))
    }

    @Test
    fun documentBytesSumNonNegativeFileSizes() {
        assertEquals(1536L, sumDocumentBytes(listOf(1024L, 512L, -8L)))
        assertEquals(0L, sumDocumentBytes(emptyList()))
    }

    @Test
    fun safDocumentFilterAcceptsExtensionsEvenWhenProviderMimeIsMissing() {
        assertTrue(isSupportedDocumentFile("report.PDF", null))
        assertTrue(isSupportedDocumentFile("archive.zip", "application/octet-stream"))
        assertTrue(isSupportedDocumentFile("notes.txt", "text/plain"))
        assertFalse(isSupportedDocumentFile("photo.jpg", "image/jpeg"))
        assertFalse(isSupportedDocumentFile("voice.mp3", "audio/mpeg"))
    }

    @Test
    fun safFolderSizeAddsOnlyNonNegativeFileSizes() {
        assertEquals(4096L, sumSelectedDocumentBytes(listOf(1024L, 2048L, 1024L, -10L)))
        assertEquals(0L, sumSelectedDocumentBytes(emptyList()))
    }
}
