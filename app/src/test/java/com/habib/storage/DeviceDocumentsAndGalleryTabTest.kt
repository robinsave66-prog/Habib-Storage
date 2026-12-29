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
    fun filesAndAppsDoNotRequireMediaPermissionButMediaTabsStillDo() {
        assertFalse(vaultImportRequiresMediaPermission(true, "Files"))
        assertFalse(vaultImportRequiresMediaPermission(true, "Files/reports"))
        assertFalse(vaultImportRequiresMediaPermission(true, "Apps"))
        assertFalse(vaultImportRequiresMediaPermission(true, "Apps/system"))
        assertTrue(vaultImportRequiresMediaPermission(true, "Pictures"))
        assertTrue(vaultImportRequiresMediaPermission(true, "Videos"))
        assertTrue(vaultImportRequiresMediaPermission(true, "Audio"))
        assertTrue(vaultImportRequiresMediaPermission(false, "Files"))
        assertTrue(vaultImportRequiresMediaPermission(false, "Apps"))
    }

    @Test
    fun filesAndAppsResolveToTheirDedicatedPickerTabs() {
        assertEquals("Files", resolveGalleryInitialTab(false, VaultFolderImportPolicy.initialTab("Files")))
        assertEquals("Apps", resolveGalleryInitialTab(false, VaultFolderImportPolicy.initialTab("Apps/system")))
        assertEquals("Files", VaultFolderImportPolicy.initialTab("Files/archive"))
        assertEquals("Apps", VaultFolderImportPolicy.initialTab("Apps/system"))
    }

    @Test
    fun vaultFolderTabsAreScopedByExactSystemFolderAndCustomFoldersStayGeneric() {
        assertEquals(listOf("Photos", "Videos", "Audio", "Albums"), VaultFolderImportPolicy.availableTabs(null))
        assertTrue(VaultFolderImportPolicy.allowsGalleryItem(false, true, null))
        assertEquals(listOf("Photos", "Albums"), VaultFolderImportPolicy.availableTabs("Pictures/trips"))
        assertEquals(listOf("Videos", "Albums"), VaultFolderImportPolicy.availableTabs("Videos/trips"))
        assertEquals(listOf("Audio", "Albums"), VaultFolderImportPolicy.availableTabs("Audio/music"))
        assertEquals(listOf("Files"), VaultFolderImportPolicy.availableTabs("Files/reports"))
        assertEquals(listOf("Apps"), VaultFolderImportPolicy.availableTabs("Apps/system"))
        assertEquals(listOf("Photos", "Videos", "Audio", "Albums"), VaultFolderImportPolicy.availableTabs("My Video Collection"))
        assertEquals(listOf("Photos", "Videos", "Audio", "Albums"), VaultFolderImportPolicy.availableTabs("Habib"))
    }
    @Test
    fun vaultFolderPolicyUsesFolderTypeAndNotFolderName() {
        assertEquals("Photos", VaultFolderImportPolicy.initialTab("Pictures/holiday"))
        assertEquals("Videos", VaultFolderImportPolicy.initialTab("Videos/holiday"))
        assertEquals("Audio", VaultFolderImportPolicy.initialTab("Audio/holiday"))
        assertEquals("Photos", VaultFolderImportPolicy.initialTab("My Video Archive"))
        assertTrue(VaultFolderImportPolicy.allowsGalleryItem(false, false, "My Video Archive"))
        assertTrue(VaultFolderImportPolicy.allowsGalleryItem(true, false, "My Video Archive"))
        assertTrue(VaultFolderImportPolicy.allowsGalleryItem(false, true, "My Video Archive"))
        assertFalse(VaultFolderImportPolicy.allowsGalleryItem(true, false, "Pictures/trips"))
        assertFalse(VaultFolderImportPolicy.allowsGalleryItem(false, false, "Videos/trips"))
        assertTrue(VaultFolderImportPolicy.allowsGalleryItem(false, true, "Audio/music"))
    }

    @Test
    fun vaultImportValidationAcceptsOnlyMatchingStandardTypesAndAppArchives() {
        assertEquals(null, VaultFolderImportPolicy.validate("Pictures/Trips", "photo.jpg", "image/jpeg"))
        assertEquals(null, VaultFolderImportPolicy.validate("Videos/Trips", "clip.mp4", "video/mp4"))
        assertEquals(null, VaultFolderImportPolicy.validate("Audio/Music", "song.mp3", "audio/mpeg"))
        assertEquals(null, VaultFolderImportPolicy.validate("Apps", "backup.zip", "application/zip"))
        assertEquals(null, VaultFolderImportPolicy.validate("Apps/System", "base.apk", null))
        assertEquals(null, VaultFolderImportPolicy.validate("Custom Video folder", "anything.bin", null))
        assertTrue(VaultFolderImportPolicy.validate("Pictures", "movie.mp4", "video/mp4") != null)
        assertTrue(VaultFolderImportPolicy.validate("Videos", "image.jpg", "image/jpeg") != null)
        assertTrue(VaultFolderImportPolicy.validate("Audio", "report.pdf", "application/pdf") != null)
        assertTrue(VaultFolderImportPolicy.validate("Apps", "notes.txt", "text/plain") != null)
        assertTrue(VaultFolderImportPolicy.validate("Pictures", "movie.jpg", "video/mp4") != null)
        assertTrue(VaultFolderImportPolicy.validate("Apps", "backup.zip", "image/jpeg") != null)
        assertEquals(null, VaultFolderImportPolicy.validate("Files", "photo.jpg", "image/jpeg"))
        assertEquals(null, VaultFolderImportPolicy.validate("Files", "any.unknown", "application/octet-stream"))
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
