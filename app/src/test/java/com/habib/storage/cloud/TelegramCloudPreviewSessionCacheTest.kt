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

    @Test
    fun failedDownloadLeavesNoPartialCacheAndRetryCanSucceed() = runBlocking {
        val directory = newCacheDirectory()
        try {
            val cache = TelegramCloudPreviewSessionCache(directory)
            try {
                cache.getOrCreate("account-1", "entry-retry", 4L, ".jpg") { target ->
                    target.writeBytes(byteArrayOf(1, 2))
                    error("simulated download failure")
                }
            } catch (_: IllegalStateException) {
                // The failed transfer must not become a cache hit.
            }
            assertEquals(0, directory.listFiles()?.size ?: 0)

            val retry = cache.getOrCreate("account-1", "entry-retry", 4L, ".jpg") { target ->
                target.writeBytes(byteArrayOf(1, 2, 3, 4))
            }
            assertTrue(retry.isFile)
            assertEquals(4L, retry.length())
        } finally {
            directory.deleteRecursively()
        }
    }

    private fun newCacheDirectory(): File =
        File(System.getProperty("java.io.tmpdir"), "telegram-preview-cache-${UUID.randomUUID()}").apply {
            check(mkdirs())
        }
}
