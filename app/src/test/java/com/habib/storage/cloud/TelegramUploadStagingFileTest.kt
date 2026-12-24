package com.habib.storage.cloud

import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TelegramUploadStagingFileTest {
    @Test
    fun stagingFileUsesExactRemoteNameAndIsolatedDirectory() {
        val cacheDirectory = Files.createTempDirectory("telegram-upload-test").toFile()
        try {
            val opaqueName = "0123456789abcdef0123456789abcdef.hsv"

            val first = createTelegramUploadStagingFile(cacheDirectory, opaqueName)
            val second = createTelegramUploadStagingFile(cacheDirectory, opaqueName)

            assertEquals(opaqueName, first.second.name)
            assertEquals(opaqueName, second.second.name)
            assertEquals(first.first, first.second.parentFile)
            assertEquals(second.first, second.second.parentFile)
            assertNotEquals(first.first, second.first)
            assertTrue(first.first.isDirectory)
            assertTrue(second.first.isDirectory)
            assertFalse(first.second.exists())
            assertFalse(second.second.exists())
        } finally {
            cacheDirectory.deleteRecursively()
        }
    }

    @Test(expected = IllegalArgumentException::class)
    fun stagingFileRejectsNonOpaqueNames() {
        val cacheDirectory = Files.createTempDirectory("telegram-upload-invalid").toFile()
        try {
            createTelegramUploadStagingFile(cacheDirectory, "not-a-safe-name.upload")
        } finally {
            cacheDirectory.deleteRecursively()
        }
    }
}
