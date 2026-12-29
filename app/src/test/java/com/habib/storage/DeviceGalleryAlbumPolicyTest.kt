package com.habib.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class DeviceGalleryAlbumPolicyTest {

    @Test
    fun vaultSelectionFilterIsSharedByAlbumFavoriteSearchAndSelectAllCandidates() {
        val photo = DeviceMediaItem(1L, android.net.Uri.parse("content://media/1"), "p.jpg", "Camera", 10L, 1L, false)
        val video = DeviceMediaItem(2L, android.net.Uri.parse("content://media/2"), "v.mp4", "Camera", 20L, 2L, true)
        val audio = DeviceMediaItem(3L, android.net.Uri.parse("content://media/3"), "a.mp3", "Music", 30L, 3L, false, isAudio = true)
        val allCandidates = listOf(photo, video, audio)
        assertEquals(listOf(photo), filterVaultGalleryMedia(allCandidates, "Pictures"))
        assertEquals(listOf(video), filterVaultGalleryMedia(allCandidates, "Videos"))
        assertEquals(listOf(audio), filterVaultGalleryMedia(allCandidates, "Audio"))
        assertEquals(listOf(video), filterVaultGalleryMedia(listOf(video), "Videos"))
        assertEquals(listOf(photo), filterVaultGalleryMedia(listOf(photo), "Pictures"))
        assertEquals(allCandidates, filterVaultGalleryMedia(allCandidates, "User archive"))
    }
    @Test
    fun selectAllUsesOnlyVisibleAndVaultTypeFilteredCandidates() {
        val photo = DeviceMediaItem(11L, android.net.Uri.parse("content://media/11"), "p.jpg", "Camera", 10L, 1L, false)
        val video = DeviceMediaItem(12L, android.net.Uri.parse("content://media/12"), "v.mp4", "Camera", 20L, 2L, true)
        val audio = DeviceMediaItem(13L, android.net.Uri.parse("content://media/13"), "a.mp3", "Music", 30L, 3L, false, isAudio = true)
        val visibleAlbum = listOf(photo, video, audio)

        assertEquals(
            listOf(photo),
            gallerySelectAllCandidates(visibleAlbum, listOf(photo), true, "Pictures")
        )
        assertEquals(
            listOf(video),
            gallerySelectAllCandidates(visibleAlbum, listOf(video), true, "Videos")
        )
        assertEquals(
            listOf(audio),
            gallerySelectAllCandidates(visibleAlbum, listOf(audio), true, "Audio")
        )
        // Favorites and album selection candidates are already scoped to
        // their visible collection; hidden items from another album stay out.
        assertEquals(
            listOf(video),
            gallerySelectAllCandidates(listOf(video), listOf(video), true, "Videos")
        )
        assertEquals(
            listOf(photo),
            gallerySelectAllCandidates(listOf(photo), emptyList(), false, null)
        )
        val visibleNormalAlbum = galleryAlbumMediaForTarget(visibleAlbum, null)
        assertEquals(listOf(photo, video), visibleNormalAlbum)
        assertEquals(
            listOf(photo, video),
            gallerySelectAllCandidates(visibleNormalAlbum, emptyList(), false, null)
        )
        // A Vault Recycle Bin view must supply no selection candidates.
        assertEquals(
            emptyList<DeviceMediaItem>(),
            gallerySelectAllCandidates(visibleAlbum, emptyList(), true, "Pictures")
        )
    }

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
