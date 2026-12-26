package com.habib.storage.cloud

import java.io.File
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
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
                cache.getOrCreate("account-1", "entry-1", 4L, ".jpg") { target, checkpoint ->
                    target.outputStream().use { output ->
                        output.write(byteArrayOf(1, 2))
                        loaderStarted.complete(Unit)
                        allowLoaderToFinish.await()
                        checkpoint()
                        output.write(byteArrayOf(3, 4))
                    }
                }
            }

            loaderStarted.await()
            cache.clear()
            allowLoaderToFinish.complete(Unit)

            assertTrue(runCatching { pending.await() }.isFailure)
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

            assertTrue(first.exists()) // LRU eviction defers deletion while a viewer holds a lease.
            cache.release(first)
            assertFalse(first.exists())
            assertTrue(second.exists())
            cache.release(second)
        } finally {
            directory.deleteRecursively()
        }
    }




    @Test
    fun lruSkipsOlderActiveFileAndEvictsNextOldestUnusedFile() = runBlocking {
        val directory = newCacheDirectory()
        try {
            val cache = TelegramCloudPreviewSessionCache(directory, maxBytes = 6L)
            val activeOldest = cache.getOrCreate("account-1", "active-oldest", 4L, ".mp4") { target, _ ->
                target.writeBytes(byteArrayOf(1, 2, 3, 4))
            }
            val unusedNext = cache.getOrCreate("account-1", "unused-next", 4L, ".jpg") { target, _ ->
                target.writeBytes(byteArrayOf(5, 6, 7, 8))
            }
            cache.release(unusedNext)
            val newestActive = cache.getOrCreate("account-1", "newest-active", 4L, ".jpg") { target, _ ->
                target.writeBytes(byteArrayOf(9, 10, 11, 12))
            }

            assertTrue("The older active player file must remain leased and present.", activeOldest.exists())
            assertFalse("The next-oldest unused cache entry should be evicted first.", unusedNext.exists())
            assertTrue(newestActive.exists())

            cache.release(activeOldest)
            assertFalse("Once released, the oldest active file can be evicted to restore the limit.", activeOldest.exists())
            assertTrue(newestActive.exists())
            cache.release(newestActive)
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun storageWriteFailureEvictsOnlyUnusedCacheAndRetriesSafely() = runBlocking {
        val directory = newCacheDirectory()
        try {
            var storageFull = false
            var unusedFile: File? = null
            val cache = TelegramCloudPreviewSessionCache(
                directory,
                maxBytes = 32L,
                availableSpace = {
                    if (!storageFull) 64L else if (unusedFile?.exists() == true) 0L else 4L
                }
            )
            val activeFile = cache.getOrCreate("account-1", "active-player", 4L, ".mp4") { target, _ ->
                target.writeBytes(byteArrayOf(1, 2, 3, 4))
            }
            unusedFile = cache.getOrCreate("account-1", "unused-cache", 4L, ".jpg") { target, _ ->
                target.writeBytes(byteArrayOf(5, 6, 7, 8))
            }
            cache.release(checkNotNull(unusedFile))

            var writeAttempts = 0
            val recovered = cache.getOrCreate("account-1", "write-retry", 4L, ".jpg") { target, _ ->
                writeAttempts++
                if (writeAttempts == 1) {
                    storageFull = true
                    throw java.io.IOException("No space left on device (ENOSPC)")
                }
                target.writeBytes(byteArrayOf(9, 10, 11, 12))
            }

            assertEquals(2, writeAttempts)
            assertTrue("A player-held file must not be evicted during storage recovery.", activeFile.exists())
            assertFalse("Only the unused cache entry should be released to make room for retry.", checkNotNull(unusedFile).exists())
            assertTrue(recovered.isFile)
            cache.release(activeFile)
            cache.release(recovered)
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun nonStorageIOExceptionDoesNotEvictCacheOrRetryLoader() = runBlocking {
        val directory = newCacheDirectory()
        try {
            val cache = TelegramCloudPreviewSessionCache(directory, maxBytes = 32L)
            val unused = cache.getOrCreate("account-1", "keep-cache", 4L, ".jpg") { target, _ ->
                target.writeBytes(byteArrayOf(1, 2, 3, 4))
            }
            cache.release(checkNotNull(unused))
            var attempts = 0
            val result = runCatching {
                cache.getOrCreate("account-1", "permission-failure", 4L, ".jpg") { _, _ ->
                    attempts++
                    throw java.io.IOException("Permission denied while opening destination")
                }
            }
            assertTrue(result.isFailure)
            assertEquals(1, attempts)
            assertTrue("A non-storage IOException must leave existing cache intact.", unused.exists())
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun lowStorageEvictsOnlyAsManyOldestUnusedEntriesAsNeeded() = runBlocking {
        val directory = newCacheDirectory()
        try {
            val cache = TelegramCloudPreviewSessionCache(
                directory,
                maxBytes = 64L,
                availableSpace = {
                    12L - (directory.listFiles()?.filter { it.isFile }?.sumOf { it.length() } ?: 0L)
                }
            )
            val oldest = cache.getOrCreate("account-1", "oldest", 4L, ".jpg") { target, _ ->
                target.writeBytes(byteArrayOf(1, 2, 3, 4))
            }
            cache.release(oldest)
            val middle = cache.getOrCreate("account-1", "middle", 4L, ".jpg") { target, _ ->
                target.writeBytes(byteArrayOf(5, 6, 7, 8))
            }
            cache.release(middle)
            val newest = cache.getOrCreate("account-1", "newest", 4L, ".jpg") { target, _ ->
                target.writeBytes(byteArrayOf(9, 10, 11, 12))
            }
            cache.release(newest)

            val recovered = cache.getOrCreate(
                "account-1", "new-download", 4L, ".jpg", requiredSpaceBytes = 8L
            ) { target, _ -> target.writeBytes(byteArrayOf(13, 14, 15, 16)) }

            assertFalse("The oldest unused file is evicted first.", oldest.exists())
            assertFalse("A second oldest file is evicted only because 4 bytes were insufficient.", middle.exists())
            assertTrue("The newest entry remains after the required 8 bytes are available.", newest.exists())
            assertTrue(recovered.isFile)
            cache.release(newest)
            cache.release(recovered)
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun lowStorageEvictionNeverDeletesActivePlayerOrSaveFile() = runBlocking {
        val directory = newCacheDirectory()
        try {
            var unused: File? = null
            val cache = TelegramCloudPreviewSessionCache(
                directory,
                maxBytes = 64L,
                availableSpace = {
                    8L - (directory.listFiles()?.filter { it.isFile }?.sumOf { it.length() } ?: 0L)
                }
            )
            val active = cache.getOrCreate("account-1", "active-save", 4L, ".mp4") { target, _ ->
                target.writeBytes(byteArrayOf(1, 2, 3, 4))
            }
            unused = cache.getOrCreate("account-1", "unused-oldest", 4L, ".jpg") { target, _ ->
                target.writeBytes(byteArrayOf(5, 6, 7, 8))
            }
            cache.release(checkNotNull(unused))

            val recovered = cache.getOrCreate("account-1", "new-entry", 4L, ".jpg") { target, _ ->
                target.writeBytes(byteArrayOf(9, 10, 11, 12))
            }

            assertTrue("An active player/Save lease must never be evicted.", active.exists())
            assertFalse("The unused entry is released to make the required space.", checkNotNull(unused).exists())
            assertTrue(recovered.isFile)
            cache.release(active)
            cache.release(recovered)
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun previewAccepts600And1000MbButRejectsLargerFilesWhileSaveCanStillProceed() {
        val mb = 1024L * 1024L
        assertTrue(telegramCloudPreviewSizeAllowed(600L * mb))
        assertTrue(telegramCloudPreviewSizeAllowed(1000L * mb))
        assertFalse(telegramCloudPreviewSizeAllowed(1000L * mb + 1L))
        assertFalse(telegramCloudPreviewSaveSizeAllowed(1000L * mb + 1L, allowLargeFiles = false))
        assertTrue(telegramCloudPreviewSaveSizeAllowed(1000L * mb + 1L, allowLargeFiles = true))
    }

    @Test
    fun defaultPreviewCacheLimitIs1000Mb() {
        assertEquals(1000L * 1024L * 1024L, TelegramCloudPreviewSessionCache.DEFAULT_MAX_BYTES)
    }

    @Test
    fun oversizedUncachedHitLeaseHandoffCancellationAndTimeoutReleaseExactlyOnce() = runBlocking {
        for (timeoutCase in listOf(false, true)) {
            val directory = newCacheDirectory()
            try {
                val cache = TelegramCloudPreviewSessionCache(directory)
                val oversizedBytes = TelegramCloudPreviewSessionCache.DEFAULT_MAX_BYTES + 1L
                val firstCallerFile = cache.getOrCreate(
                    "account-1", "oversized-shared-entry", oversizedBytes, ".mp4"
                ) { target, _ ->
                    // Sparse file: exercise a >1000 MB logical original without allocating 1 GB of test data.
                    java.io.RandomAccessFile(target, "rw").use { it.setLength(oversizedBytes) }
                }
                assertTrue(firstCallerFile.isFile)
                assertEquals(oversizedBytes, firstCallerFile.length())

                val secondLeaseAcquired = CompletableDeferred<File>()
                var secondCallerLease: File? = null
                var secondReleaseCount = 0
                val secondCaller = async(kotlinx.coroutines.Dispatchers.Default) {
                    try {
                        kotlinx.coroutines.withTimeout(if (timeoutCase) 100L else 5_000L) {
                            val handoffJob = currentCoroutineContext()[kotlinx.coroutines.Job]
                            val reused = cache.getOrCreate(
                                "account-1", "oversized-shared-entry", oversizedBytes, ".mp4",
                                onLeaseAcquired = { file ->
                                    secondCallerLease = file
                                    secondLeaseAcquired.complete(file)
                                    if (timeoutCase) Thread.sleep(250L) else handoffJob?.cancel()
                                }
                            ) { _, _ ->
                                error("The second caller must reuse the active oversized uncached file.")
                            }
                            currentCoroutineContext().ensureActive()
                            secondCallerLease = null
                            reused
                        }
                    } finally {
                        releaseTelegramCloudPreviewLeaseOnCancellation(secondCallerLease) {
                            secondReleaseCount++
                            cache.release(it)
                        }
                    }
                }

                val secondFile = kotlinx.coroutines.withTimeout(5_000L) {
                    secondLeaseAcquired.await()
                }
                assertSame(firstCallerFile, secondFile)
                assertTrue(runCatching { secondCaller.await() }.isFailure)
                assertEquals(1, secondReleaseCount)
                assertTrue("The first caller's lease must keep the shared oversized file alive.", firstCallerFile.exists())

                cache.release(firstCallerFile)
                assertFalse("The final release must delete the uncached oversized file.", firstCallerFile.exists())
                assertEquals(0, directory.listFiles()?.size ?: 0)
            } finally {
                directory.deleteRecursively()
            }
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


    @Test
    fun invalidateDuringActiveDownloadStopsLoaderAndDeletesPartialPlaintext() = runBlocking {
        supervisorScope {
            val directory = newCacheDirectory()
            try {
                val cache = TelegramCloudPreviewSessionCache(directory)
                val started = CompletableDeferred<Unit>()
                val resume = CompletableDeferred<Unit>()
                val pending = async {
                    cache.getOrCreate("account-1", "entry-race", 8L, ".jpg") { target, checkpoint ->
                        target.outputStream().use { output ->
                            output.write(byteArrayOf(1, 2, 3, 4))
                            started.complete(Unit)
                            resume.await()
                            checkpoint()
                            output.write(byteArrayOf(5, 6, 7, 8))
                        }
                    }
                }
                started.await()
                cache.invalidate("account-1", "entry-race")
                resume.complete(Unit)
                assertTrue(runCatching { pending.await() }.isFailure)
                assertEquals(0, directory.listFiles()?.size ?: 0)
            } finally {
                directory.deleteRecursively()
            }
        }
    }

    @Test
    fun staleWaiterDoesNotStartAnotherDownloadAfterEntryInvalidation() = runBlocking {
        supervisorScope {
            val directory = newCacheDirectory()
            try {
                val cache = TelegramCloudPreviewSessionCache(directory)
                val firstStarted = CompletableDeferred<Unit>()
                val finishFirst = CompletableDeferred<Unit>()
                var staleLoaderStarted = false
                val first = async {
                    runCatching {
                        cache.getOrCreate("account-1", "same-entry", 4L, ".jpg") { target, checkpoint ->
                            firstStarted.complete(Unit)
                            finishFirst.await()
                            checkpoint()
                            target.writeBytes(byteArrayOf(1, 2, 3, 4))
                        }
                    }
                }
                firstStarted.await()
                val waiter = async {
                    runCatching {
                        cache.getOrCreate("account-1", "same-entry", 4L, ".jpg") { target, _ ->
                            staleLoaderStarted = true
                            target.writeBytes(byteArrayOf(5, 6, 7, 8))
                        }
                    }
                }
                kotlinx.coroutines.yield()
                cache.invalidate("account-1", "same-entry")
                finishFirst.complete(Unit)
                first.await()
                assertTrue(waiter.await().isFailure)
                assertFalse(staleLoaderStarted)
                assertEquals(0, directory.listFiles()?.size ?: 0)
            } finally {
                directory.deleteRecursively()
            }
        }
    }

    @Test
    fun multipleOversizedFilesAreRemovedAfterTheirLastUse() = runBlocking {
        val directory = newCacheDirectory()
        try {
            val cache = TelegramCloudPreviewSessionCache(directory, maxBytes = 4L)
            val first = cache.getOrCreate("account-1", "large-1", 6L, ".mp4") { target, _ ->
                target.writeBytes(byteArrayOf(1, 2, 3, 4, 5, 6))
            }
            val second = cache.getOrCreate("account-1", "large-2", 6L, ".mp4") { target, _ ->
                target.writeBytes(byteArrayOf(7, 8, 9, 10, 11, 12))
            }
            assertTrue(first.exists())
            cache.release(first)
            assertFalse(first.exists())
            cache.release(second)
            assertFalse(second.exists())
            assertEquals(0, directory.listFiles()?.size ?: 0)
        } finally {
            directory.deleteRecursively()
        }
    }


    @Test
    fun thumbnailTapAndSaveForSameEntryShareOneConcurrentLoader() = runBlocking {
        val directory = newCacheDirectory()
        try {
            val cache = TelegramCloudPreviewSessionCache(directory)
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            var loaderCount = 0
            val thumbnail = async {
                cache.getOrCreate("account-1", "shared-entry", 4L, ".jpg") { target, checkpoint ->
                    loaderCount++
                    started.complete(Unit)
                    release.await()
                    checkpoint()
                    target.writeBytes(byteArrayOf(1, 2, 3, 4))
                }
            }
            started.await()
            val tap = async {
                cache.getOrCreate("account-1", "shared-entry", 4L, ".jpg") { target, _ ->
                    loaderCount++
                    target.writeBytes(byteArrayOf(5, 6, 7, 8))
                }
            }
            val save = async {
                cache.getOrCreate("account-1", "shared-entry", 4L, ".jpg") { target, _ ->
                    loaderCount++
                    target.writeBytes(byteArrayOf(9, 10, 11, 12))
                }
            }
            kotlinx.coroutines.yield()
            release.complete(Unit)
            val first = thumbnail.await()
            assertSame(first, tap.await())
            assertSame(first, save.await())
            assertEquals(1, loaderCount)
            assertEquals(4L, first.length())
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun clearDuringSeedDecryptStopsAndRemovesPartialPlaintext() = runBlocking {
        supervisorScope {
            val directory = newCacheDirectory()
            try {
                val cache = TelegramCloudPreviewSessionCache(directory)
                val decryptStarted = CompletableDeferred<Unit>()
                val continueDecrypt = CompletableDeferred<Unit>()
                var sessionValid = true
                val seed = async {
                    runCatching {
                        cache.getOrCreate(
                            "account-1", "seed-entry", 8L, ".png",
                            validate = { check(sessionValid) }
                        ) { target, checkpoint ->
                            target.outputStream().use { output ->
                                output.write(byteArrayOf(1, 2, 3, 4))
                                decryptStarted.complete(Unit)
                                continueDecrypt.await()
                                checkpoint()
                                output.write(byteArrayOf(5, 6, 7, 8))
                            }
                        }
                    }
                }
                decryptStarted.await()
                sessionValid = false
                cache.clear()
                continueDecrypt.complete(Unit)
                assertTrue(seed.await().isFailure)
                assertEquals(0, directory.listFiles()?.size ?: 0)
            } finally {
                directory.deleteRecursively()
            }
        }
    }


    @Test
    fun invalidatingEntryDoesNotDeleteLargeFileWhilePlayerStillUsesIt() = runBlocking {
        val directory = newCacheDirectory()
        try {
            val cache = TelegramCloudPreviewSessionCache(directory, maxBytes = 4L)
            val playerFile = cache.getOrCreate("account-1", "playing-entry", 6L, ".mp4") { target, _ ->
                target.writeBytes(byteArrayOf(1, 2, 3, 4, 5, 6))
            }
            cache.invalidate("account-1", "playing-entry")
            assertTrue(playerFile.exists())
            assertFalse(cache.getIfPresent("account-1", "playing-entry", 6L)?.exists() == true)
            cache.release(playerFile)
            assertFalse(playerFile.exists())
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun photoAndVideoEntriesShareSingleFlightAcrossGridSearchRecentAndFolderViews() = runBlocking {
        val directory = newCacheDirectory()
        try {
            val cache = TelegramCloudPreviewSessionCache(directory)
            var loads = 0
            suspend fun CoroutineScope.openFromEveryGalleryView(entryId: String): File {
                val views = listOf("grid", "search", "recent", "folder")
                val requests = views.map { _ ->
                    async {
                        cache.getOrCreate("account-1", entryId, 4L, ".bin") { target, checkpoint ->
                            loads++
                            checkpoint()
                            target.writeBytes(byteArrayOf(1, 2, 3, 4))
                        }
                    }
                }
                val files = requests.map { it.await() }
                files.drop(1).forEach { assertSame(files.first(), it) }
                return files.first()
            }
            openFromEveryGalleryView("photo-entry")
            openFromEveryGalleryView("video-entry")
            assertEquals(2, loads)
        } finally {
            directory.deleteRecursively()
        }
    }


    @Test
    fun activeEntryResultIsReusedAfterLruEvictionUntilLastReaderReleases() = runBlocking {
        val directory = newCacheDirectory()
        try {
            val cache = TelegramCloudPreviewSessionCache(directory, maxBytes = 4L)
            var loads = 0
            val first = cache.getOrCreate("account-1", "entry-active", 4L, ".jpg") { target, _ ->
                loads++
                target.writeBytes(byteArrayOf(1, 2, 3, 4))
            }
            val second = cache.getOrCreate("account-1", "entry-other", 4L, ".jpg") { target, _ ->
                loads++
                target.writeBytes(byteArrayOf(5, 6, 7, 8))
            }
            val sameActiveFile = cache.getOrCreate("account-1", "entry-active", 4L, ".jpg") { target, _ ->
                loads++
                target.writeBytes(byteArrayOf(9, 10, 11, 12))
            }
            assertSame(first, sameActiveFile)
            assertEquals(2, loads)
            cache.release(first)
            assertTrue(first.exists())
            cache.release(sameActiveFile)
            assertFalse(first.exists())
            cache.release(second)
        } finally {
            directory.deleteRecursively()
        }
    }



    @Test
    fun concurrentLoadersReserveTheirFullDiskFootprint() = runBlocking {
        val directory = newCacheDirectory()
        try {
            val cache = TelegramCloudPreviewSessionCache(
                directory = directory,
                availableSpace = { 100L }
            )
            val started = CompletableDeferred<Unit>()
            val continueFirst = CompletableDeferred<Unit>()
            val first = async {
                cache.getOrCreate(
                    "account-1", "reservation-first", 10L, ".bin",
                    requiredSpaceBytes = 80L
                ) { target, checkpoint ->
                    started.complete(Unit)
                    continueFirst.await()
                    checkpoint()
                    target.writeBytes(ByteArray(10))
                }
            }
            started.await()
            var secondLoaderStarted = false
            val secondFailure = runCatching {
                cache.getOrCreate(
                    "account-1", "reservation-second", 10L, ".bin",
                    requiredSpaceBytes = 30L
                ) { target, _ ->
                    secondLoaderStarted = true
                    target.writeBytes(ByteArray(10))
                }
            }.exceptionOrNull()
            assertTrue(secondFailure is IOException)
            assertFalse("The second loader must not start without its reserved space.", secondLoaderStarted)
            continueFirst.complete(Unit)
            cache.release(first.await())
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun loaderErrorDeletesPartialPlaintextAndClearsCacheLeaseIndexes() = runBlocking {
        val directory = newCacheDirectory()
        try {
            val cache = TelegramCloudPreviewSessionCache(directory)
            val failure = runCatching {
                cache.getOrCreate("account-1", "error-entry", 4L, ".bin") { target, _ ->
                    target.writeBytes(byteArrayOf(1, 2))
                    throw AssertionError("simulated fatal loader failure")
                }
            }.exceptionOrNull()
            assertTrue(failure is AssertionError)
            assertEquals("Partial plaintext must be removed after Error.", 0, directory.listFiles()?.size ?: 0)

            val recovered = cache.getOrCreate("account-1", "error-entry", 4L, ".bin") { target, _ ->
                target.writeBytes(byteArrayOf(1, 2, 3, 4))
            }
            assertEquals(4L, recovered.length())
            cache.release(recovered)
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun nonStorageLoaderErrorDoesNotTriggerStorageRetryOrCacheEviction() = runBlocking {
        val directory = newCacheDirectory()
        try {
            val cache = TelegramCloudPreviewSessionCache(directory, maxBytes = 8L)
            val existing = cache.getOrCreate("account-1", "preserve-entry", 4L, ".bin") { target, _ ->
                target.writeBytes(byteArrayOf(1, 2, 3, 4))
            }
            cache.release(existing)
            var attempts = 0
            val failure = runCatching {
                cache.getOrCreate("account-1", "network-error", 4L, ".bin") { target, _ ->
                    attempts++
                    throw IOException("connection reset by peer")
                }
            }.exceptionOrNull()
            assertTrue(failure is IOException)
            assertEquals(1, attempts)
            assertTrue("A non-storage error must not evict unrelated cached content.", existing.isFile)
        } finally {
            directory.deleteRecursively()
        }
    }

    private fun previewEntry(entryId: String) = TelegramCloudCatalogEntry(
        entryId = entryId,
        displayName = "$entryId.jpg",
        mimeType = "image/jpeg",
        folderPath = "",
        originalSizeBytes = 2L,
        encryptedSizeBytes = 4L,
        opaqueFileName = "opaque-$entryId",
        messageId = 42L,
        remoteFileId = "remote-$entryId",
        uploadedAtEpochMillis = 1000L
    )

    private fun authenticatedSession(
        entries: List<TelegramCloudCatalogEntry>,
        generation: Int = 7,
        channelId: Long = 9001L
    ) = TelegramCloudAuthenticatedPreviewSession(
        accountId = "account-1",
        channelId = channelId,
        generation = generation,
        snapshot = TelegramCloudCatalogSnapshot(
            revision = 1L,
            updatedAtEpochMillis = 1000L,
            entries = entries
        )
    )

    @Test
    fun previewDownloadAndUploadSeedSurviveSameGenerationSessionReplacementWithNewEntry() = runBlocking {
        supervisorScope {
            val directory = newCacheDirectory()
            try {
                val cache = TelegramCloudPreviewSessionCache(directory)
                val preview = previewEntry("preview-running")
                val seed = previewEntry("seed-running")
                val added = previewEntry("newly-added")
                var currentSession = authenticatedSession(listOf(preview, seed))
                val previewStarted = CompletableDeferred<Unit>()
                val seedStarted = CompletableDeferred<Unit>()
                val resume = CompletableDeferred<Unit>()

                suspend fun runOperation(entry: TelegramCloudCatalogEntry, started: CompletableDeferred<Unit>) =
                    cache.getOrCreate(
                        "account-1", entry.entryId, entry.originalSizeBytes, ".jpg",
                        validate = {
                            if (!telegramCloudPreviewSessionMatchesOperation(
                                    currentSession, "account-1", 9001L, 7, entry
                                )
                            ) throw CancellationException("Authenticated preview session changed.")
                        }
                    ) { target, checkpoint ->
                        target.outputStream().use { output ->
                            output.write(1)
                            started.complete(Unit)
                            resume.await()
                            checkpoint()
                            output.write(2)
                        }
                    }

                val previewTask = async { runOperation(preview, previewStarted) }
                val seedTask = async { runOperation(seed, seedStarted) }
                previewStarted.await()
                seedStarted.await()
                currentSession = authenticatedSession(listOf(preview, seed, added))
                resume.complete(Unit)

                val previewFile = previewTask.await()
                val seedFile = seedTask.await()
                assertTrue(previewFile.isFile)
                assertTrue(seedFile.isFile)
                assertEquals(2L, previewFile.length())
                assertEquals(2L, seedFile.length())
                cache.release(previewFile)
                cache.release(seedFile)
            } finally {
                directory.deleteRecursively()
            }
        }
    }

    @Test
    fun clearThenSameTupleReauthenticationCancelsOldPreviewAndDeletesPartialPlaintext() = runBlocking {
        val directory = newCacheDirectory()
        try {
            val cache = TelegramCloudPreviewSessionCache(directory)
            val entry = previewEntry("epoch-fenced-preview")
            var currentEpoch = 31L
            var currentSession: TelegramCloudAuthenticatedPreviewSession? = authenticatedSession(listOf(entry))
            val downloadStarted = CompletableDeferred<Unit>()
            val continueDownload = CompletableDeferred<Unit>()
            val pending = async {
                cache.getOrCreate(
                    "account-1", entry.entryId, entry.originalSizeBytes, ".jpg",
                    validate = {
                        if (!telegramCloudPreviewOperationMatchesEpoch(
                                currentEpoch, 31L, currentSession,
                                "account-1", 9001L, 7, entry
                            )
                        ) throw CancellationException("The original Gallery operation epoch was cleared.")
                    }
                ) { target, checkpoint ->
                    target.outputStream().use { output ->
                        output.write(1)
                        downloadStarted.complete(Unit)
                        continueDownload.await()
                        checkpoint()
                        output.write(2)
                    }
                }
            }
            downloadStarted.await()
            currentEpoch = 32L
            currentSession = authenticatedSession(listOf(entry)) // same tuple, new authenticated session
            continueDownload.complete(Unit)

            assertTrue(runCatching { pending.await() }.isFailure)
            assertEquals("The old epoch must not publish a preview after reauthentication.", 0,
                directory.listFiles()?.size ?: 0)
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun changingOrRemovingEntryStopsRunningOperationAndDeletesPartialPlaintext() = runBlocking {
        supervisorScope {
            for (removeEntry in listOf(false, true)) {
                val directory = newCacheDirectory()
                try {
                    val cache = TelegramCloudPreviewSessionCache(directory)
                    val original = previewEntry("entry-changing")
                    var currentSession = authenticatedSession(listOf(original))
                    val started = CompletableDeferred<Unit>()
                    val resume = CompletableDeferred<Unit>()
                    val pending = async {
                        cache.getOrCreate(
                            "account-1", original.entryId, original.originalSizeBytes, ".jpg",
                            validate = {
                                if (!telegramCloudPreviewSessionMatchesOperation(
                                        currentSession, "account-1", 9001L, 7, original
                                    )
                                ) throw CancellationException("Entry changed.")
                            }
                        ) { target, checkpoint ->
                            target.outputStream().use { output ->
                                output.write(1)
                                started.complete(Unit)
                                resume.await()
                                checkpoint()
                                output.write(2)
                            }
                        }
                    }
                    started.await()
                    currentSession = authenticatedSession(
                        if (removeEntry) emptyList() else listOf(original.copy(displayName = "changed.jpg"))
                    )
                    cache.invalidate("account-1", original.entryId)
                    resume.complete(Unit)
                    assertTrue(runCatching { pending.await() }.isFailure)
                    assertEquals(0, directory.listFiles()?.size ?: 0)
                } finally {
                    directory.deleteRecursively()
                }
            }
        }
    }

    @Test
    fun generationChangeAndSessionInvalidationStopRunningSeedAndRemovePartialPlaintext() = runBlocking {
        supervisorScope {
            for (invalidateSession in listOf(false, true)) {
                val directory = newCacheDirectory()
                try {
                    val cache = TelegramCloudPreviewSessionCache(directory)
                    val entry = previewEntry("seed-being-prepared")
                    var currentSession: TelegramCloudAuthenticatedPreviewSession? =
                        authenticatedSession(listOf(entry))
                    val started = CompletableDeferred<Unit>()
                    val resume = CompletableDeferred<Unit>()
                    val pending = async {
                        cache.getOrCreate(
                            "account-1", entry.entryId, entry.originalSizeBytes, ".jpg",
                            validate = {
                                if (!telegramCloudPreviewSessionMatchesOperation(
                                        currentSession, "account-1", 9001L, 7, entry
                                    )
                                ) throw CancellationException("Session invalidated.")
                            }
                        ) { target, checkpoint ->
                            target.outputStream().use { output ->
                                output.write(1)
                                started.complete(Unit)
                                resume.await()
                                checkpoint()
                                output.write(2)
                            }
                        }
                    }
                    started.await()
                    currentSession = if (invalidateSession) null else authenticatedSession(
                        listOf(entry), generation = 8
                    )
                    cache.clear()
                    resume.complete(Unit)
                    assertTrue(runCatching { pending.await() }.isFailure)
                    assertEquals(0, directory.listFiles()?.size ?: 0)
                } finally {
                    directory.deleteRecursively()
                }
            }
        }
    }

    @Test
    fun peekDoesNotLeaseButAtomicLeasedHitAddsExactlyOneReader() = runBlocking {
        val directory = newCacheDirectory()
        try {
            val cache = TelegramCloudPreviewSessionCache(directory, maxBytes = 2L)
            val first = cache.getOrCreate("account-1", "peek-entry", 2L, ".jpg") { target, _ ->
                target.writeBytes(byteArrayOf(1, 2))
            }
            cache.getOrCreate("account-1", "evictor", 2L, ".jpg") { target, _ ->
                target.writeBytes(byteArrayOf(3, 4))
            }
            assertSame(first, cache.peekIfPresent("account-1", "peek-entry", 2L))
            cache.release(first)
            assertFalse("Peek must not add a lease.", first.exists())
        } finally {
            directory.deleteRecursively()
        }

        val leasedDirectory = newCacheDirectory()
        try {
            val cache = TelegramCloudPreviewSessionCache(leasedDirectory, maxBytes = 2L)
            val firstReader = cache.getOrCreate("account-1", "leased-entry", 2L, ".jpg") { target, _ ->
                target.writeBytes(byteArrayOf(5, 6))
            }
            cache.getOrCreate("account-1", "evictor", 2L, ".jpg") { target, _ ->
                target.writeBytes(byteArrayOf(7, 8))
            }
            val secondReader = cache.getLeasedIfPresent("account-1", "leased-entry", 2L)
            assertSame(firstReader, secondReader)
            cache.release(firstReader)
            assertTrue("The second reader's atomic lease must keep the file alive.", firstReader.exists())
            cache.release(checkNotNull(secondReader))
            assertFalse("The final reader release must delete the evicted file.", firstReader.exists())
        } finally {
            leasedDirectory.deleteRecursively()
        }
    }

    @Test
    fun cancellationAtGetOrCreateLeaseHandoffReleasesExactlyOneLease() = runBlocking {
        val directory = newCacheDirectory()
        try {
            val cache = TelegramCloudPreviewSessionCache(directory, maxBytes = 2L)
            val acquired = CompletableDeferred<File>()
            var releaseCount = 0
            val task = async {
                var pendingLease: File? = null
                val taskJob = currentCoroutineContext()[kotlinx.coroutines.Job]
                try {
                    val result = cache.getOrCreate(
                        "account-1", "handoff-cancel", 6L, ".mp4",
                        onLeaseAcquired = { file ->
                            pendingLease = file
                            acquired.complete(file)
                            taskJob?.cancel()
                        }
                    ) { target, _ -> target.writeBytes(byteArrayOf(1, 2, 3, 4, 5, 6)) }
                    currentCoroutineContext().ensureActive()
                    pendingLease = null
                    result
                } finally {
                    releaseTelegramCloudPreviewLeaseOnCancellation(pendingLease) {
                        releaseCount++
                        cache.release(it)
                    }
                }
            }
            val file = acquired.await()
            runCatching { task.await() }
            assertFalse("The lease recorded before cancellation must be released exactly once.", file.exists())
            assertEquals(1, releaseCount)
            assertEquals(0, directory.listFiles()?.size ?: 0)
        } finally {
            directory.deleteRecursively()
        }
    }


    @Test
    fun thumbnailLeaseIsReleasedExactlyOnceWhenCancellationHitsHandoff() = runBlocking {
        val directory = newCacheDirectory()
        try {
            val cache = TelegramCloudPreviewSessionCache(directory, maxBytes = 2L)
            val acquired = CompletableDeferred<File>()
            var thumbnailLease: File? = null
            var releaseCount = 0
            val task = async {
                val job = currentCoroutineContext()[kotlinx.coroutines.Job]
                try {
                    cache.getOrCreate(
                        "account-1", "thumbnail-handoff", 6L, ".jpg",
                        onLeaseAcquired = {
                            thumbnailLease = it
                            acquired.complete(it)
                            job?.cancel()
                        }
                    ) { target, _ -> target.writeBytes(byteArrayOf(1, 2, 3, 4, 5, 6)) }
                    currentCoroutineContext().ensureActive()
                } finally {
                    releaseTelegramCloudPreviewLeaseOnCancellation(thumbnailLease) {
                        releaseCount++
                        cache.release(it)
                    }
                    thumbnailLease = null
                }
            }
            val file = acquired.await()
            runCatching { task.await() }
            assertEquals(1, releaseCount)
            assertFalse(file.exists())
            assertEquals(0, directory.listFiles()?.size ?: 0)
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun cancellationImmediatelyAfterOversizedLeaseAcquisitionReleasesPlaintext() = runBlocking {
        val directory = newCacheDirectory()
        try {
            val cache = TelegramCloudPreviewSessionCache(directory, maxBytes = 2L)
            val acquired = CompletableDeferred<File>()
            val task = async {
                var lease: File? = null
                try {
                    lease = cache.getOrCreate("account-1", "cancel-at-handoff", 6L, ".mp4") { target, _ ->
                        target.writeBytes(byteArrayOf(1, 2, 3, 4, 5, 6))
                    }
                    acquired.complete(checkNotNull(lease))
                    kotlinx.coroutines.awaitCancellation()
                } finally {
                    releaseTelegramCloudPreviewLeaseOnCancellation(lease, cache::release)
                }
            }

            val oversized = acquired.await()
            assertTrue(oversized.isFile)
            task.cancel()
            runCatching { task.await() }
            assertFalse("Oversized plaintext must be deleted after the cancelled caller releases its lease.", oversized.exists())
            assertEquals(0, directory.listFiles()?.size ?: 0)
        } finally {
            directory.deleteRecursively()
        }
    }


    @Test
    fun timeoutAtGetOrCreateLeaseHandoffReleasesExactlyOneLease() = runBlocking {
        val directory = newCacheDirectory()
        try {
            val cache = TelegramCloudPreviewSessionCache(directory, maxBytes = 2L)
            val acquired = CompletableDeferred<File>()
            var releaseCount = 0
            val task = async(kotlinx.coroutines.Dispatchers.Default) {
                var pendingLease: File? = null
                try {
                    kotlinx.coroutines.withTimeout(1_500L) {
                        val result = cache.getOrCreate(
                            "account-1", "handoff-timeout", 6L, ".mp4",
                            onLeaseAcquired = { file ->
                                pendingLease = file
                                acquired.complete(file)
                                Thread.sleep(1_700L)
                            }
                        ) { target, _ -> target.writeBytes(byteArrayOf(1, 2, 3, 4, 5, 6)) }
                        currentCoroutineContext().ensureActive()
                        pendingLease = null
                        result
                    }
                } finally {
                    releaseTelegramCloudPreviewLeaseOnCancellation(pendingLease) {
                        releaseCount++
                        cache.release(it)
                    }
                }
            }
            val file = kotlinx.coroutines.withTimeout(5_000L) { acquired.await() }
            runCatching { task.await() }
            assertFalse("A timeout at the lease hand-off must release the oversized plaintext.", file.exists())
            assertEquals(1, releaseCount)
            assertEquals(0, directory.listFiles()?.size ?: 0)
        } finally {
            directory.deleteRecursively()
        }
    }
}
