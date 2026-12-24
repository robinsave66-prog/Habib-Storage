package com.habib.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class DeviceGalleryRenameValidationTest {

    @Test
    fun appendsOriginalExtensionWhenUserOmitsIt() {
        assertEquals("Holiday photo.jpg", normalizeGalleryRename("old-name.jpg", " Holiday photo "))
    }

    @Test
    fun preservesOriginalExtensionWhenCaseDiffers() {
        assertEquals("Holiday photo.JPG", normalizeGalleryRename("old-name.jpg", "Holiday photo.JPG"))
    }

    @Test
    fun rejectsChangingOriginalFileExtension() {
        assertThrows(IllegalArgumentException::class.java) {
            normalizeGalleryRename("clip.mp4", "clip.jpg")
        }
    }

    @Test
    fun rejectsBlankNamesAndPathSeparators() {
        assertThrows(IllegalArgumentException::class.java) {
            normalizeGalleryRename("photo.jpg", "   ")
        }
        assertThrows(IllegalArgumentException::class.java) {
            normalizeGalleryRename("photo.jpg", "../photo")
        }
        assertThrows(IllegalArgumentException::class.java) {
            normalizeGalleryRename("photo.jpg", "photo.")
        }
        assertThrows(IllegalArgumentException::class.java) {
            normalizeGalleryRename("photo.jpg", "folder\\photo.jpg")
        }
    }

    @Test
    fun rejectsControlCharactersAndOverlongNames() {
        assertThrows(IllegalArgumentException::class.java) {
            normalizeGalleryRename("photo.jpg", "bad\u0000name.jpg")
        }
        assertThrows(IllegalArgumentException::class.java) {
            normalizeGalleryRename("photo.jpg", "a".repeat(256) + ".jpg")
        }
    }
}
