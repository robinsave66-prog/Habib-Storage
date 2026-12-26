package com.habib.storage.cloud

import java.io.File
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.supervisorScope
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
            val first = cache.getOrCreate("account-1", "entry-1", 4L, ".jpg") { target, _ ->
                downloads += 1
                target.writeBytes(byteArrayOf(1, 2, 3, 4))
            }
            val second = cache.getOrCreate("account-1", "entry-1", 4L, ".jpg") { target, _ ->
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
            val preview = cache.getOrCreate("account-1", "entry-1", 3L, ".png") { target, _ ->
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
    fun clearDuringActiveDownloadPreventsPlaintextFromBeingRepublished() = runBlocking {
        supervisorScope {
        val directory = newCacheDirectory()
        try {
            val cache = TelegramCloudPreviewSessionCache(directory)
            val loaderStarted = CompletableDeferred<Unit>()
            val allowLoaderToFinish = CompletableDeferred<Unit>()
            val pending = async {
                cache.getOrCreate("account-1", "entry-1", 4L, ".jpg") { target, _ ->
                    loaderStarted.complete(Unit)
                    allowLoaderToFinish.await()
                    target.writeBytes(byteArrayOf(1, 2, 3, 4))
                }
            }

            loaderStarted.await()
            cache.clear()
            allowLoaderToFinish.complete(Unit)

            var rejectedAfterClear = false
            try {
                pending.await()
            } catch (_: IllegalStateException) {
                rejectedAfterClear = true
            }
            assertTrue(rejectedAfterClear)
            assertEquals(0, directory.listFiles()?.size ?: 0)
            assertFalse(cache.getIfPresent("account-1", "entry-1", 4L)?.exists() == true)
        } finally {
            directory.deleteRecursively()
        }
        }
    }

    @Test
    fun leastRecentlyUsedFilesAreEvictedToRespectCacheLimit() = runBlocking {
        val directory = newCacheDirectory()
        try {
            val cache = TelegramCloudPreviewSessionCache(directory, maxBytes = 6L)
            val first = cache.getOrCreate("account-1", "entry-1", 4L, ".jpg") { target, _ ->
                target.writeBytes(byteArrayOf(1, 2, 3, 4))
            }
            val second = cache.getOrCreate("account-1", "entry-2", 4L, ".jpg") { target, _ ->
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
            val seeded = cache.getOrCreate("account-1", "published-entry", 4L, ".jpg") { target, _ ->
                original.inputStream().use { input ->
                    target.outputStream().use { output -> input.copyTo(output) }
                }
            }
            var downloads = 0
            val preview = cache.getOrCreate("account-1", "published-entry", 4L, ".jpg") { _, _ ->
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
