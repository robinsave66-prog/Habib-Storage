package com.habib.storage.cloud

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class TelegramCloudUploadRecoveryTest {

    @Test
    fun contentFingerprintIsStableForTheSameAccountPasswordAndFile() {
        val first = cloudFingerprintFileName(
            "account-01",
            "a".repeat(64),
            "cloud-password".toCharArray()
        )
        val retry = cloudFingerprintFileName(
            "account-01",
            "a".repeat(64),
            "cloud-password".toCharArray()
        )

        assertEquals(first, retry)
        assertEquals(68, first.length)
        assertEquals(".hsv", first.takeLast(4))
    }

    @Test
    fun contentFingerprintIsScopedToAccountPasswordAndContent() {
        val original = cloudFingerprintFileName(
            "account-01",
            "a".repeat(64),
            "cloud-password".toCharArray()
        )
        assertNotEquals(original, cloudFingerprintFileName(
            "account-02", "a".repeat(64), "cloud-password".toCharArray()
        ))
        assertNotEquals(original, cloudFingerprintFileName(
            "account-01", "a".repeat(64), "different-password".toCharArray()
        ))
        assertNotEquals(original, cloudFingerprintFileName(
            "account-01", "b".repeat(64), "cloud-password".toCharArray()
        ))
    }

    @Test
    fun vaultChannelSelectionReturnsNullWhenNoMatchingManifestExists() {
        assertNull(selectUniqueTelegramVaultChannelId(emptyList()))
    }

    @Test
    fun vaultChannelSelectionReusesTheOnlyPasswordMatchedChannel() {
        assertEquals(123456L, selectUniqueTelegramVaultChannelId(listOf(123456L)))
    }

    @Test
    fun vaultChannelSelectionRejectsAmbiguousMatches() {
        assertThrows(IllegalArgumentException::class.java) {
            selectUniqueTelegramVaultChannelId(listOf(123456L, 654321L))
        }
    }
}
