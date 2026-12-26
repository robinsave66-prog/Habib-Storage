package com.habib.storage.cloud

import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class TelegramCloudPreviewSessionCacheTest {
    @Test
    fun cacheHitReturnsExistingFileWithoutCallingDownloaderAgain() = runBlocking {
        val directory = newCacheDirectory()
        try {
            val cache = TelegramCloudPreviewSessionCache(directory)
            var downloads = 0
            val first = cache.getOrCreate("account-1", "entry-1", 4L, ".jpg") { target ->
                downloads += 1
                target.writeBytes(byteArrayOf(1, 2, 3, 4))
            }
            val second = cache.getOrCreate("account-1", "entry-1", 4L, ".jpg") { target ->
                downloads += 1
                target.writeBytes(byteArrayOf(5, 6, 7, 8))
            }

            assertSame(first, second)
            assertEquals(1, downloads)
            assertTrue(second.isFile)
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun clearingSessionRemovesCachedPlaintext() = runBlocking {
        val directory = newCacheDirectory()
        try {
            val cache = TelegramCloudPreviewSessionCache(directory)
            val preview = cache.getOrCreate("account-1", "entry-1", 3L, ".png") { target ->
                target.writeBytes(byteArrayOf(1, 2, 3))
            }

            cache.clear()

            assertFalse(preview.exists())
            assertEquals(0, directory.listFiles()?.size ?: 0)
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun leastRecentlyUsedFilesAreEvictedToRespectCacheLimit() = runBlocking {
        val directory = newCacheDirectory()
        try {
            val cache = TelegramCloudPreviewSessionCache(directory, maxBytes = 6L)
            val first = cache.getOrCreate("account-1", "entry-1", 4L, ".jpg") { target ->
                target.writeBytes(byteArrayOf(1, 2, 3, 4))
            }
            val second = cache.getOrCreate("account-1", "entry-2", 4L, ".jpg") { target ->
                target.writeBytes(byteArrayOf(5, 6, 7, 8))
            }

            assertFalse(first.exists())
            assertTrue(second.exists())
        } finally {
            directory.deleteRecursively()
        }
    }

    private fun newCacheDirectory(): File =
        File(System.getProperty("java.io.tmpdir"), "telegram-preview-cache-${UUID.randomUUID()}").apply {
            check(mkdirs())
        }
    @Test
    fun uploadSeededOriginalIsAnImmediateCacheHitWithoutAnotherDownload() = runBlocking {
        val directory = newCacheDirectory()
        val original = File(directory, "original.tmp")
        try {
            original.writeBytes(byteArrayOf(9, 8, 7, 6))
            val cache = TelegramCloudPreviewSessionCache(File(directory, "session"))
            val seeded = cache.getOrCreate("account-1", "published-entry", 4L, ".jpg") { target ->
                original.inputStream().use { input ->
                    target.outputStream().use { output -> input.copyTo(output) }
                }
            }
            var downloads = 0
            val preview = cache.getOrCreate("account-1", "published-entry", 4L, ".jpg") {
                downloads += 1
                error("A seeded upload preview must not download again.")
            }

            assertSame(seeded, preview)
            assertEquals(0, downloads)
            assertEquals(4L, preview.length())
            cache.clear()
            assertFalse(preview.exists())
        } finally {
            directory.deleteRecursively()
        }
    }

}
