package com.habib.storage.cloud

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

class TelegramCloudCatalogCodecTest {
    private val codec = TelegramCloudCatalogCodec()

    private fun sampleSnapshot() = TelegramCloudCatalogSnapshot(
        revision = 7L,
        updatedAtEpochMillis = 1_800_000_000_000L,
        entries = listOf(
            TelegramCloudCatalogEntry(
                entryId = "12345678-1234-1234-1234-123456789abc",
                displayName = "Family photo.jpg",
                mimeType = "image/jpeg",
                folderPath = "Photos/Family/2026",
                originalSizeBytes = 2048L,
                encryptedSizeBytes = 2368L,
                opaqueFileName = "abcdef12-3456-7890-abcd-ef1234567890.hsv",
                messageId = 912L,
                remoteFileId = "remote-file-id-opaque-912",
                uploadedAtEpochMillis = 1_799_999_999_000L
            )
        )
    )

    @Test
    fun encryptedCatalogRoundTripsAndClearsPassword() {
        val expected = sampleSnapshot()
        val password = "separate cloud password".toCharArray()

        val encrypted = codec.encode(expected, password)

        assertArrayEquals(CharArray(password.size), password)
        assertFalse(String(encrypted, Charsets.ISO_8859_1).contains("Family photo.jpg"))
        assertFalse(String(encrypted, Charsets.ISO_8859_1).contains("Photos/Family/2026"))

        val decryptPassword = "separate cloud password".toCharArray()
        val restored = codec.decode(encrypted, decryptPassword)

        assertEquals(expected, restored)
        assertArrayEquals(CharArray(decryptPassword.size), decryptPassword)
        encrypted.fill(0)
    }


    @Test
    fun encryptedCatalogRoundTripsNewContentFingerprint() {
        val fingerprint = "a".repeat(64)
        val expected = sampleSnapshot().let { snapshot ->
            snapshot.copy(entries = snapshot.entries.map { it.copy(contentFingerprint = fingerprint) })
        }
        val encrypted = codec.encode(expected, "separate cloud password".toCharArray())
        val restored = codec.decode(encrypted, "separate cloud password".toCharArray())
        assertEquals(fingerprint, restored.entries.single().contentFingerprint)
        encrypted.fill(0)
    }

    @Test
    fun oldCatalogEntriesWithoutFingerprintRemainReadable() {
        val expected = sampleSnapshot()
        assertEquals(null, expected.entries.single().contentFingerprint)
        val encrypted = codec.encode(expected, "legacy cloud password".toCharArray())
        val restored = codec.decode(encrypted, "legacy cloud password".toCharArray())
        assertEquals(expected, restored)
        encrypted.fill(0)
    }


    @Test
    fun legacyCatalogWithoutCrossDeviceFieldsRemainsReadable() {
        val legacyJson = """
            {
              "formatVersion": 1,
              "revision": 2,
              "updatedAtEpochMillis": 1800000000000,
              "entries": [{
                "entryId": "12345678-1234-1234-1234-123456789abc",
                "displayName": "legacy.jpg",
                "mimeType": "image/jpeg",
                "folderPath": "",
                "originalSizeBytes": 100,
                "encryptedSizeBytes": 140,
                "opaqueFileName": "abcdef12-3456-7890-abcd-ef1234567890.hsv",
                "messageId": 42,
                "remoteFileId": "legacy-remote-id",
                "uploadedAtEpochMillis": 1799999999000
              }]
            }
        """.trimIndent().toByteArray(Charsets.UTF_8)
        val encrypted = ByteArrayOutputStream()
        TelegramCloudFileCrypto().encrypt(
            ByteArrayInputStream(legacyJson),
            encrypted,
            "legacy cloud password".toCharArray()
        )

        val restored = codec.decode(encrypted.toByteArray(), "legacy cloud password".toCharArray())

        assertEquals(1, restored.entries.size)
        assertEquals(1_800_000_000_000L, restored.entries.single().modifiedAtEpochMillis)
        assertTrue(restored.deletedEntries.isEmpty())
        legacyJson.fill(0)
    }

    @Test
    fun encryptedCatalogRoundTripsCrossDeviceTombstonesAndEntryTimestamps() {
        val original = sampleSnapshot()
        val expected = original.copy(
            entries = original.entries.map {
                it.copy(modifiedAtEpochMillis = it.uploadedAtEpochMillis + 50L)
            },
            deletedEntries = listOf(
                TelegramCloudCatalogTombstone(
                    "22345678-1234-1234-1234-123456789abc",
                    original.updatedAtEpochMillis + 10L
                )
            )
        )
        val encrypted = codec.encode(expected, "separate cloud password".toCharArray())
        val restored = codec.decode(encrypted, "separate cloud password".toCharArray())

        assertEquals(expected, restored)
        encrypted.fill(0)
    }

    @Test
    fun newRemoteNamesAreRandomAndIndependentOfPasswordAndContent() {
        val first = newTelegramCloudOpaqueFileName()
        val second = newTelegramCloudOpaqueFileName()
        assertTrue(first.matches(Regex("^[a-f0-9]{32}\\.hsv$")))
        assertTrue(second.matches(Regex("^[a-f0-9]{32}\\.hsv$")))
        assertFalse(first == second)
        assertFalse(first.contains("a".repeat(64)))
    }

    @Test
    fun legacyFingerprintNameCanStillBeRecognizedWithoutUsingItForNewUploads() {
        val password = "old-cloud-password".toCharArray()
        val originalPassword = password.copyOf()
        val fingerprint = "b".repeat(64)
        val legacy = legacyCloudFingerprintFileName(fingerprint, password)
        assertTrue(legacy.matches(Regex("^[a-f0-9]{64}\\.hsv$")))
        // This lookup helper borrows the caller's password; the upload flow
        // still needs it for subsequent account operations, so it must not clear it.
        assertArrayEquals(originalPassword, password)
        originalPassword.fill('\u0000')
        password.fill('\u0000')
    }

    @Test
    fun rejectsWrongPasswordAndClearsIt() {
        val encrypted = codec.encode(sampleSnapshot(), "correct cloud password".toCharArray())
        val wrongPassword = "incorrect cloud password".toCharArray()

        assertThrows(Exception::class.java) {
            codec.decode(encrypted, wrongPassword)
        }

        assertArrayEquals(CharArray(wrongPassword.size), wrongPassword)
        encrypted.fill(0)
    }

    @Test
    fun rejectsTamperedEncryptedCatalog() {
        val encrypted = codec.encode(sampleSnapshot(), "correct cloud password".toCharArray())
        encrypted[encrypted.lastIndex] = (encrypted.last().toInt() xor 0x40).toByte()

        assertThrows(Exception::class.java) {
            codec.decode(encrypted, "correct cloud password".toCharArray())
        }

        encrypted.fill(0)
    }

    @Test
    fun rejectsUnsafeFolderTraversalAndDuplicateRemoteObjects() {
        val unsafeFolder = sampleSnapshot().copy(
            entries = sampleSnapshot().entries.map { it.copy(folderPath = "Photos/../Private") }
        )
        assertThrows(IllegalArgumentException::class.java) {
            codec.encode(unsafeFolder, "correct cloud password".toCharArray())
        }

        val entry = sampleSnapshot().entries.single()
        val duplicateRemoteObject = sampleSnapshot().copy(
            entries = listOf(entry, entry.copy(entryId = "22345678-1234-1234-1234-123456789abc"))
        )
        assertThrows(IllegalArgumentException::class.java) {
            codec.encode(duplicateRemoteObject, "correct cloud password".toCharArray())
        }
    }

    @Test
    fun rejectsNonOpaqueRemoteNamesAndZeroSizedFiles() {
        val entry = sampleSnapshot().entries.single()
        val invalidName = sampleSnapshot().copy(
            entries = listOf(entry.copy(opaqueFileName = "Family photo.jpg"))
        )
        assertThrows(IllegalArgumentException::class.java) {
            codec.encode(invalidName, "correct cloud password".toCharArray())
        }

        val zeroSize = sampleSnapshot().copy(
            entries = listOf(entry.copy(originalSizeBytes = 0L))
        )
        assertThrows(IllegalArgumentException::class.java) {
            codec.encode(zeroSize, "correct cloud password".toCharArray())
        }
    }

    @Test
    fun rejectsCatalogsBeyondTheEntryLimitBeforeEncryption() {
        val entry = sampleSnapshot().entries.single()
        val tooMany = sampleSnapshot().copy(
            entries = List(20_001) { index ->
                entry.copy(
                    entryId = "12345678-1234-1234-1234-" + index.toString().padStart(12, '0'),
                    opaqueFileName = index.toString().padStart(32, '0') + ".hsv",
                    messageId = index + 1L
                )
            }
        )
        val password = "correct cloud password".toCharArray()
        assertThrows(IllegalArgumentException::class.java) {
            codec.encode(tooMany, password)
        }
        assertArrayEquals(CharArray(password.size), password)
    }
}
