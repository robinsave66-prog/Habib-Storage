package com.habib.storage.vault

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class VaultGalleryExportPolicyTest {
    @Test
    fun routesImagesVideosAndAudioToTheirMediaLocations() {
        assertEquals(VaultGalleryMediaKind.IMAGE, VaultGalleryExportPolicy.mediaKind("image/jpeg"))
        assertEquals(VaultGalleryMediaKind.VIDEO, VaultGalleryExportPolicy.mediaKind("video/mp4"))
        assertEquals(VaultGalleryMediaKind.AUDIO, VaultGalleryExportPolicy.mediaKind("audio/mpeg"))
    }

    @Test
    fun resolvesMediaMimeTypeFromExtensionWhenCatalogueMimeIsMissingOrGeneric() {
        assertEquals("image/png", VaultGalleryExportPolicy.resolveMimeType(null, "photo.png"))
        assertEquals("video/mp4", VaultGalleryExportPolicy.resolveMimeType("application/octet-stream", "clip.mp4"))
        assertEquals("audio/mpeg", VaultGalleryExportPolicy.resolveMimeType(null, "track.mp3"))
    }

    @Test
    fun doesNotTreatDocumentsAsGalleryMedia() {
        assertNull(VaultGalleryExportPolicy.mediaKind("application/pdf"))
        assertNull(VaultGalleryExportPolicy.resolveMimeType(null, "document.pdf"))
    }

    @Test
    fun resolvesDocumentsAndGenericFilesForSaveToPhone() {
        assertEquals("application/pdf", VaultPhoneExportPolicy.resolveMimeType("application/octet-stream", "report.pdf"))
        assertEquals("text/plain", VaultPhoneExportPolicy.resolveMimeType(null, "notes.txt"))
        assertEquals("application/vnd.openxmlformats-officedocument.wordprocessingml.document",
            VaultPhoneExportPolicy.resolveMimeType(null, "letter.docx"))
        assertEquals("application/zip", VaultPhoneExportPolicy.resolveMimeType(null, "archive.zip"))
        assertEquals("application/octet-stream", VaultPhoneExportPolicy.resolveMimeType(null, "unknown.blob"))
    }

    @Test
    fun stripsPathAndControlCharactersFromExportedDisplayName() {
        assertEquals("photo.jpg", VaultGalleryExportPolicy.safeDisplayName("../private/photo.jpg"))
        assertEquals("track.mp3", VaultGalleryExportPolicy.safeDisplayName("C:\\private\\track.mp3"))
    }
}
