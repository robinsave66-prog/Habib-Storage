package com.habib.storage.cloud

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.charset.StandardCharsets

class EncryptedCloudMediaCacheTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val password = "cache-test-passphrase".toCharArray()

    private fun cache(directory: File, limit: Long = 1024 * 1024) =
        EncryptedCloudMediaCache(directory, maxCacheBytes = limit)

    private fun key(
        account: String = "account-1",
        objectId: String = "opaque-remote-object",
        version: String = "etag-v1"
    ) = CloudMediaCacheKey(account, objectId, version)

    @Test
    fun storesEncryptedRangeAndReusesItAfterCacheRecreation() {
        val directory = temporaryFolder.newFolder("cache")
        val bytes = "authenticated preview bytes".toByteArray(StandardCharsets.UTF_8)
        val range = CloudMediaByteRange(0, bytes.size.toLong())
        val first = cache(directory)

        first.putRange(key(), range, bytes.size.toLong(), "image/jpeg",
            ByteArrayInputStream(bytes), password.copyOf())

        val recreated = cache(directory)
        assertEquals(listOf(range), recreated.cachedRanges(key(), password.copyOf()).map { it.range })
        assertArrayEquals(bytes, recreated.readRange(key(), range, password.copyOf()))

        val diskText = directory.listFiles()!!.joinToString("") { file ->
            file.readBytes().toString(StandardCharsets.ISO_8859_1)
        }
        assertFalse("remote object identifiers must not appear in cache files", diskText.contains("opaque-remote-object"))
        assertFalse("plaintext preview bytes must not appear in cache files", diskText.contains("authenticated preview bytes"))
        bytes.fill(0)
    }

    @Test
    fun wrongPasswordAndTamperedEncryptedSegmentNeverReturnPlaintext() {
        val directory = temporaryFolder.newFolder("cache-tamper")
        val bytes = "do not leak partially authenticated data".toByteArray(StandardCharsets.UTF_8)
        val range = CloudMediaByteRange(0, bytes.size.toLong())
        val cache = cache(directory)
        cache.putRange(key(), range, bytes.size.toLong(), "image/jpeg",
            ByteArrayInputStream(bytes), password.copyOf())

        assertThrows(Exception::class.java) {
            cache.readRange(key(), range, "wrong-cache-password".toCharArray())
        }

        val segment = directory.listFiles()!!.single { it.name.endsWith(".cache") }
        val encrypted = segment.readBytes()
        encrypted[encrypted.lastIndex - 1] = (encrypted[encrypted.lastIndex - 1].toInt() xor 0x20).toByte()
        segment.writeBytes(encrypted)
        assertThrows(Exception::class.java) {
            cache.readRange(key(), range, password.copyOf())
        }
        encrypted.fill(0)
        bytes.fill(0)
    }

    @Test
    fun rejectsOverlappingRangesWrongLengthsAndStaleVersionReuse() {
        val directory = temporaryFolder.newFolder("cache-ranges")
        val cache = cache(directory)
        val first = byteArrayOf(1, 2, 3, 4)
        cache.putRange(key(), CloudMediaByteRange(0, 4), 8, "video/mp4",
            ByteArrayInputStream(first), password.copyOf())

        assertThrows(IllegalArgumentException::class.java) {
            cache.putRange(key(), CloudMediaByteRange(3, 6), 8, "video/mp4",
                ByteArrayInputStream(byteArrayOf(5, 6, 7)), password.copyOf())
        }
        assertThrows(Exception::class.java) {
            cache.putRange(key(), CloudMediaByteRange(4, 8), 8, "video/mp4",
                ByteArrayInputStream(byteArrayOf(5, 6)), password.copyOf())
        }
        assertThrows(Exception::class.java) {
            cache.putRange(key(objectId = "oversized-response"), CloudMediaByteRange(0, 4), 4, "video/mp4",
                ByteArrayInputStream(byteArrayOf(1, 2, 3, 4, 5)), password.copyOf())
        }
        assertThrows(IllegalArgumentException::class.java) {
            cache.putRange(key(), CloudMediaByteRange(4, 8), 9, "video/mp4",
                ByteArrayInputStream(byteArrayOf(5, 6, 7, 8)), password.copyOf())
        }

        val newVersion = key(version = "etag-v2")
        cache.putRange(newVersion, CloudMediaByteRange(0, 4), 4, "video/mp4",
            ByteArrayInputStream(first), password.copyOf())
        assertEquals(1, cache.cachedRanges(key(), password.copyOf()).size)
        assertEquals(1, cache.cachedRanges(newVersion, password.copyOf()).size)
        first.fill(0)
    }

    @Test
    fun offlinePinRequiresCompleteCoverageAndProtectsSegmentsFromEviction() {
        val directory = temporaryFolder.newFolder("cache-pinning")
        val cache = cache(directory, limit = 350)
        val firstKey = key(objectId = "video-one")
        val firstBytes = byteArrayOf(1, 2, 3, 4, 5, 6)
        val firstRange = CloudMediaByteRange(0, 3)
        val secondRange = CloudMediaByteRange(3, 6)

        cache.putRange(firstKey, firstRange, 6, "video/mp4",
            ByteArrayInputStream(firstBytes.copyOfRange(0, 3)), password.copyOf())
        assertFalse(cache.isCompleteOfflineCopy(firstKey, password.copyOf()))
        assertThrows(IllegalArgumentException::class.java) {
            cache.setOfflinePinned(firstKey, true, password.copyOf())
        }

        cache.putRange(firstKey, secondRange, 6, "video/mp4",
            ByteArrayInputStream(firstBytes.copyOfRange(3, 6)), password.copyOf(), pinOffline = true)
        assertTrue(cache.isCompleteOfflineCopy(firstKey, password.copyOf()))

        assertThrows(IllegalStateException::class.java) {
            cache.putRange(key(objectId = "video-two"), CloudMediaByteRange(0, 3), 3, "video/mp4",
                ByteArrayInputStream(byteArrayOf(7, 8, 9)), password.copyOf())
        }
        assertEquals(2, cache.snapshot(password.copyOf()).cachedRangeCount)
        firstBytes.fill(0)
    }

    @Test
    fun evictsOldUnpinnedRangesAndClearNeverTouchesRemoteObjects() {
        val directory = temporaryFolder.newFolder("cache-eviction")
        val cache = cache(directory, limit = 320)
        val firstKey = key(objectId = "old-object")
        val secondKey = key(objectId = "new-object")
        val payload = ByteArray(16) { it.toByte() }

        cache.putRange(firstKey, CloudMediaByteRange(0, 16), 16, "image/jpeg",
            ByteArrayInputStream(payload), password.copyOf())
        cache.putRange(secondKey, CloudMediaByteRange(0, 16), 16, "image/jpeg",
            ByteArrayInputStream(payload), password.copyOf())

        assertTrue(cache.cachedRanges(firstKey, password.copyOf()).isEmpty())
        assertEquals(1, cache.cachedRanges(secondKey, password.copyOf()).size)
        assertTrue(cache.snapshot(password.copyOf()).encryptedBytes <= 320)

        cache.clear(password.copyOf())
        assertEquals(0, cache.snapshot(password.copyOf()).cachedRangeCount)
        assertTrue(directory.listFiles()!!.none { it.name.endsWith(".cache") })
        payload.fill(0)
    }
}
