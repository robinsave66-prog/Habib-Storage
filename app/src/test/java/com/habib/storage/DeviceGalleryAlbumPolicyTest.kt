package com.habib.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceGalleryAlbumPolicyTest {

    @Test
    fun normalAlbumsExcludeAudioButKeepPhotosAndVideos() {
        assertTrue(shouldIncludeInGalleryAlbum(isVideo = false, isAudio = false, targetFolder = null))
        assertTrue(shouldIncludeInGalleryAlbum(isVideo = true, isAudio = false, targetFolder = null))
        assertFalse(shouldIncludeInGalleryAlbum(isVideo = false, isAudio = true, targetFolder = null))
    }

    @Test
    fun audioVaultImportIncludesAudioAlbumsAndLabelsThem() {
        assertTrue(shouldIncludeInGalleryAlbum(isVideo = false, isAudio = true, targetFolder = "Audio"))
        assertFalse(shouldIncludeInGalleryAlbum(isVideo = false, isAudio = false, targetFolder = "Audio"))
        assertFalse(shouldIncludeInGalleryAlbum(isVideo = true, isAudio = false, targetFolder = "Audio"))
        assertEquals("Audio · 9200114", galleryAlbumDisplayName("9200114", "Audio"))
    }

    @Test
    fun pictureAndVideoVaultImportsKeepOnlyTheirMediaType() {
        assertTrue(shouldIncludeInGalleryAlbum(isVideo = false, isAudio = false, targetFolder = "Pictures"))
        assertFalse(shouldIncludeInGalleryAlbum(isVideo = true, isAudio = false, targetFolder = "Pictures"))
        assertFalse(shouldIncludeInGalleryAlbum(isVideo = false, isAudio = true, targetFolder = "Pictures"))

        assertTrue(shouldIncludeInGalleryAlbum(isVideo = true, isAudio = false, targetFolder = "Videos"))
        assertFalse(shouldIncludeInGalleryAlbum(isVideo = false, isAudio = false, targetFolder = "Videos"))
        assertFalse(shouldIncludeInGalleryAlbum(isVideo = false, isAudio = true, targetFolder = "Videos"))
    }
}
