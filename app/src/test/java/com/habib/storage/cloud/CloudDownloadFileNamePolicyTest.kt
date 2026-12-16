package com.habib.storage.cloud

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class CloudDownloadFileNamePolicyTest {
    @Test
    fun removesPathSeparatorsControlCharactersAndUnsafeSymbols() {
        // Unsafe characters are replaced with underscores, including a trailing control character.
        assertEquals(
            "_trip_photo_.jpg_",
            CloudDownloadFileNamePolicy.safeName("  ../trip/photo?.jpg\u0000  ")
        )
    }

    @Test
    fun rejectsBlankOrDotOnlyNames() {
        assertThrows(IllegalArgumentException::class.java) {
            CloudDownloadFileNamePolicy.safeName(" .. ")
        }
        assertThrows(IllegalArgumentException::class.java) {
            CloudDownloadFileNamePolicy.safeName(" ... ")
        }
    }

    @Test
    fun preservesExtensionWhenResolvingNameCollisions() {
        assertEquals(
            "holiday (3).jpg",
            CloudDownloadFileNamePolicy.uniqueName(
                "holiday.jpg",
                setOf("holiday.jpg", "holiday (2).jpg")
            )
        )
        assertEquals(
            "notes (2)",
            CloudDownloadFileNamePolicy.uniqueName("notes", setOf("notes"))
        )
    }

    @Test
    fun boundsLongNamesAndCollisionSearch() {
        assertEquals(180, CloudDownloadFileNamePolicy.safeName("a".repeat(240)).length)
    }
    @Test
    fun mapsTelegramDownloadsIntoMediaSpecificFolders() {
        assertEquals("Pictures", CloudDownloadFolderPolicy.folderNameFor("image/jpeg"))
        assertEquals("Videos", CloudDownloadFolderPolicy.folderNameFor("video/mp4"))
        assertEquals("Audio", CloudDownloadFolderPolicy.folderNameFor("audio/mpeg"))
        assertEquals("Files", CloudDownloadFolderPolicy.folderNameFor("application/pdf"))
        assertEquals("Files", CloudDownloadFolderPolicy.folderNameFor(null))
    }

}
