package com.habib.storage.telegram

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TelegramPendingUploadCleanupPolicyTest {
    private val expectedName = "0123456789abcdef0123456789abcdef.hsv"

    @Test
    fun cleanupAcceptsOnlyMatchingOpaqueNameAndEncryptedSize() {
        assertTrue(
            isMatchingPendingEncryptedUploadCleanup(
                actualFileName = expectedName,
                actualSizeBytes = 4096L,
                actualRemoteFileId = "remote-1",
                expectedFileName = expectedName,
                expectedSizeBytes = 4096L,
                expectedRemoteFileId = "remote-1"
            )
        )
        assertFalse(
            isMatchingPendingEncryptedUploadCleanup(
                actualFileName = "fedcba9876543210fedcba9876543210.hsv",
                actualSizeBytes = 4096L,
                actualRemoteFileId = "remote-1",
                expectedFileName = expectedName,
                expectedSizeBytes = 4096L,
                expectedRemoteFileId = "remote-1"
            )
        )
        assertFalse(
            isMatchingPendingEncryptedUploadCleanup(
                actualFileName = expectedName,
                actualSizeBytes = 4095L,
                actualRemoteFileId = "remote-1",
                expectedFileName = expectedName,
                expectedSizeBytes = 4096L,
                expectedRemoteFileId = "remote-1"
            )
        )
    }

    @Test
    fun cleanupAllowsPendingMessageWithoutRemoteIdButRejectsConflictingIdentity() {
        assertTrue(
            isMatchingPendingEncryptedUploadCleanup(
                actualFileName = expectedName,
                actualSizeBytes = 4096L,
                actualRemoteFileId = "",
                expectedFileName = expectedName,
                expectedSizeBytes = 4096L,
                expectedRemoteFileId = "remote-1"
            )
        )
        assertFalse(
            isMatchingPendingEncryptedUploadCleanup(
                actualFileName = expectedName,
                actualSizeBytes = 4096L,
                actualRemoteFileId = "different-remote",
                expectedFileName = expectedName,
                expectedSizeBytes = 4096L,
                expectedRemoteFileId = "remote-1"
            )
        )
    }
}
