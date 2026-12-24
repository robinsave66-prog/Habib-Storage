package com.habib.storage.cloud

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class TelegramCloudFolderPathTest {
    @Test
    fun rootFolderRemainsEmpty() {
        assertEquals("", normalizeTelegramCloudFolderPath(""))
    }

    @Test
    fun nestedFolderPathIsAccepted() {
        assertEquals("Photos/2026", normalizeTelegramCloudFolderPath("Photos/2026"))
    }

    @Test
    fun traversalAndAbsolutePathsAreRejected() {
        assertThrows(IllegalArgumentException::class.java) {
            normalizeTelegramCloudFolderPath("../outside")
        }
        assertThrows(IllegalArgumentException::class.java) {
            normalizeTelegramCloudFolderPath("/Photos")
        }
    }
}
