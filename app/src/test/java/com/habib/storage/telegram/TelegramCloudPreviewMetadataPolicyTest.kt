package com.habib.storage.telegram

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TelegramCloudPreviewMetadataPolicyTest {
    @Test
    fun previewAcceptsBlankRemoteIdAfterTdLibHasLocalCopy() {
        assertTrue(
            isMatchingVerifiedCloudPreviewDocumentMetadata(
                actualFileName = "0123456789abcdef0123456789abcdef.hsv",
                actualMessageId = 42L,
                actualSizeBytes = 8192L,
                actualRemoteFileId = "",
                actualUploadCompleted = false,
                expectedFileName = "0123456789abcdef0123456789abcdef.hsv",
                expectedMessageId = 42L,
                expectedSizeBytes = 8192L
            )
        )
    }

    @Test
    fun previewAcceptsChangedRemoteIdAndIncompleteRemoteFlagWhenIdentityMatches() {
        assertTrue(
            isMatchingVerifiedCloudPreviewDocumentMetadata(
                actualFileName = "0123456789abcdef0123456789abcdef.hsv",
                actualMessageId = 42L,
                actualSizeBytes = 8192L,
                actualRemoteFileId = "tdlib-local-or-refreshed-id",
                actualUploadCompleted = false,
                expectedFileName = "0123456789abcdef0123456789abcdef.hsv",
                expectedMessageId = 42L,
                expectedSizeBytes = 8192L
            )
        )
    }

    @Test
    fun previewRejectsEncryptedSizeChange() {
        assertFalse(
            isMatchingVerifiedCloudPreviewDocumentMetadata(
                actualFileName = "0123456789abcdef0123456789abcdef.hsv",
                actualMessageId = 42L,
                actualSizeBytes = 8193L,
                actualRemoteFileId = "",
                actualUploadCompleted = false,
                expectedFileName = "0123456789abcdef0123456789abcdef.hsv",
                expectedMessageId = 42L,
                expectedSizeBytes = 8192L
            )
        )
    }

    @Test
    fun previewRejectsOpaqueNameOrMessageIdentityChange() {
        assertFalse(
            isMatchingVerifiedCloudPreviewDocumentMetadata(
                actualFileName = "different-opaque-name.hsv",
                actualMessageId = 42L,
                actualSizeBytes = 8192L,
                actualRemoteFileId = "",
                actualUploadCompleted = false,
                expectedFileName = "0123456789abcdef0123456789abcdef.hsv",
                expectedMessageId = 42L,
                expectedSizeBytes = 8192L
            )
        )
        assertFalse(
            isMatchingVerifiedCloudPreviewDocumentMetadata(
                actualFileName = "0123456789abcdef0123456789abcdef.hsv",
                actualMessageId = 43L,
                actualSizeBytes = 8192L,
                actualRemoteFileId = "",
                actualUploadCompleted = false,
                expectedFileName = "0123456789abcdef0123456789abcdef.hsv",
                expectedMessageId = 42L,
                expectedSizeBytes = 8192L
            )
        )
    }
}
