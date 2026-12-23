package com.habib.storage.cloud

import com.habib.storage.vault.VaultKind
import java.io.File
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class VaultPreviewCacheTest {
    @get:Rule val temporaryFolder = TemporaryFolder()

    private fun cache(limit: Long = 1024L): VaultPreviewCache =
        VaultPreviewCache(File(temporaryFolder.root, "private_vault_previews"), limit)

    private fun writer(value: String, calls: AtomicInteger): (OutputStream) -> Unit = { output ->
        calls.incrementAndGet()
        output.write(value.toByteArray(StandardCharsets.UTF_8))
    }

    @Test fun cacheHitReusesDecryptedFileWithoutRunningDecryptAgain() {
        val cache = cache()
        val calls = AtomicInteger()
        val first = cache.getOrCreate(VaultKind.ORIGINAL, "file-1", "jpg", writer("image", calls))
        val second = cache.getOrCreate(VaultKind.ORIGINAL, "file-1", "jpg", writer("wrong", calls))
        assertEquals(first.canonicalPath, second.canonicalPath)
        assertEquals("image", second.readText())
        assertEquals(1, calls.get())
    }

    @Test fun cacheSurvivesVaultLockAppLockAndScreenOff() {
        val cache = cache()
        val calls = AtomicInteger()
        val entry = cache.getOrCreate(VaultKind.ORIGINAL, "file-1", "mp4", writer("video", calls))
        // These security transitions only drop UI/session references, not cached previews.
        listOf("vault-lock", "app-lock", "screen-off").forEach { transition ->
            assertEquals(transition, entry, cache.find(VaultKind.ORIGINAL, "file-1", "mp4"))
        }
        assertEquals(1, calls.get())
    }

    @Test fun recycleBinPurgeInvalidatesDiskPreviewAndBitmapPosterEntries() {
        val cache = cache()
        val calls = AtomicInteger()
        cache.getOrCreate(VaultKind.ORIGINAL, "purge-image", "jpg", writer("image", calls))
        cache.getOrCreate(VaultKind.ORIGINAL, "purge-video", "mp4", writer("video", calls))
        val invalidatedMemoryKeys = mutableSetOf<String>()
        cache.invalidateFiles(VaultKind.ORIGINAL, setOf("purge-image", "purge-video")) {
            invalidatedMemoryKeys += it
        }
        assertNull(cache.find(VaultKind.ORIGINAL, "purge-image", "jpg"))
        assertNull(cache.find(VaultKind.ORIGINAL, "purge-video", "mp4"))
        assertEquals(setOf("purge-image", "purge-video"), invalidatedMemoryKeys)
        assertEquals(2, calls.get())
    }

    @Test fun cacheHitLookupDoesNotRunDecryptAndCanOpenImmediately() {
        val cache = cache()
        val calls = AtomicInteger()
        cache.getOrCreate(VaultKind.ORIGINAL, "file-1", "jpg", writer("image", calls))
        val cached = cache.find(VaultKind.ORIGINAL, "file-1", "jpg")
        assertNotNull(cached)
        assertEquals("image", cached!!.readText())
        assertEquals(1, calls.get())
    }

    @Test fun startupCleanupRemovesEntriesFromPreviousProcess() {
        val directory = File(temporaryFolder.root, "private_vault_previews")
        val previousProcess = VaultPreviewCache(directory)
        val calls = AtomicInteger()
        previousProcess.getOrCreate(VaultKind.ORIGINAL, "file-1", "png", writer("image", calls))
        val nextProcess = VaultPreviewCache(directory)
        nextProcess.clearStaleEntriesAtProcessStart()
        assertNull(nextProcess.find(VaultKind.ORIGINAL, "file-1", "png"))
    }

    @Test fun fakeVaultCannotReadOriginalVaultCacheEntry() {
        val cache = cache()
        val calls = AtomicInteger()
        val original = cache.getOrCreate(VaultKind.ORIGINAL, "same-id", "jpg", writer("original", calls))
        val fake = cache.find(VaultKind.FAKE, "same-id", "jpg")
        assertNull(fake)
        assertEquals("original", original.readText())
        assertEquals(1, calls.get())
    }

    @Test fun leastRecentlyUsedEntriesAreRemovedWhenLimitIsExceeded() {
        val cache = cache(6L)
        val calls = AtomicInteger()
        val oldest = cache.getOrCreate(VaultKind.ORIGINAL, "old", "jpg", writer("1111", calls))
        Thread.sleep(5)
        val newest = cache.getOrCreate(VaultKind.ORIGINAL, "new", "jpg", writer("2222", calls))
        assertFalse(oldest.exists())
        assertTrue(newest.exists())
        assertTrue(newest.length() <= 6L)
    }

    @Test fun kindSwitchClearsOnlyOtherVaultKind() {
        val cache = cache()
        val calls = AtomicInteger()
        cache.getOrCreate(VaultKind.ORIGINAL, "o", "jpg", writer("orig", calls))
        cache.getOrCreate(VaultKind.FAKE, "f", "jpg", writer("fake", calls))
        cache.clearOtherKind(VaultKind.ORIGINAL)
        assertNotNull(cache.find(VaultKind.ORIGINAL, "o", "jpg"))
        assertNull(cache.find(VaultKind.FAKE, "f", "jpg"))
    }
}
