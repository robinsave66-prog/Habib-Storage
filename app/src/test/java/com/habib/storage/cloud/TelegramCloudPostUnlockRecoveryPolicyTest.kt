package com.habib.storage.cloud

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TelegramCloudPostUnlockRecoveryPolicyTest {
    @Test
    fun recoveryIncludesOnlyJobsThatCanBeResumedOrNeedCataloguePublication() {
        assertTrue(telegramCloudUploadRequiresPostUnlockRecovery(TelegramCloudUploadJobState.QUEUED))
        assertTrue(telegramCloudUploadRequiresPostUnlockRecovery(TelegramCloudUploadJobState.UPLOADING))
        assertTrue(telegramCloudUploadRequiresPostUnlockRecovery(TelegramCloudUploadJobState.FAILED))
        assertTrue(telegramCloudUploadRequiresPostUnlockRecovery(TelegramCloudUploadJobState.CATALOG_PENDING))
    }

    @Test
    fun recoveryDoesNotTakeOverPausedVerifiedOrCancelledJobs() {
        assertFalse(telegramCloudUploadRequiresPostUnlockRecovery(TelegramCloudUploadJobState.PAUSED))
        assertFalse(telegramCloudUploadRequiresPostUnlockRecovery(TelegramCloudUploadJobState.VERIFIED))
        assertFalse(telegramCloudUploadRequiresPostUnlockRecovery(TelegramCloudUploadJobState.CANCELLED))
    }


    @Test
    fun recoveryPollingWaitsForLiveCataloguePublicationLeaseButNotExpiredLease() {
        val now = 10_000L
        val base = TelegramCloudUploadJob(
            accountId = "account",
            channelId = 123L,
            opaqueFileName = "0123456789abcdef.hsv",
            stagingPath = "/tmp/encrypted.hsv",
            expectedSizeBytes = 10L,
            messageId = 1L,
            state = TelegramCloudUploadJobState.CATALOG_PENDING,
            remoteFileId = "remote-file-id",
            remoteSizeBytes = 10L,
            uploadedAtEpochMillis = now,
            catalogMetadataPath = "/tmp/catalog-metadata.enc"
        )
        val live = base.copy(leaseOwner = "catalog-sync", leaseExpiresAtEpochMillis = now + 5_000L)
        val expired = base.copy(leaseOwner = "catalog-sync", leaseExpiresAtEpochMillis = now - 1L)

        assertTrue(telegramCloudUploadRecoveryIsActive(live, now))
        assertFalse(telegramCloudUploadRecoveryIsActive(expired, now))
        assertFalse(telegramCloudUploadRecoveryIsActive(base, now))
    }

    @Test
    fun queuedAndUploadingJobsRemainActiveUntilWorkerFinishes() {
        val base = TelegramCloudUploadJob(
            accountId = "account",
            channelId = 123L,
            opaqueFileName = "0123456789abcdef.hsv",
            stagingPath = "/tmp/encrypted.hsv",
            expectedSizeBytes = 10L
        )
        assertTrue(telegramCloudUploadRecoveryIsActive(base.copy(state = TelegramCloudUploadJobState.QUEUED)))
        assertTrue(telegramCloudUploadRecoveryIsActive(base.copy(state = TelegramCloudUploadJobState.UPLOADING)))
        assertFalse(telegramCloudUploadRecoveryIsActive(base.copy(state = TelegramCloudUploadJobState.FAILED)))
    }

    @Test
    fun onlyFailedAndCataloguePendingJobsNeedUserAttention() {
        assertTrue(telegramCloudUploadNeedsRecoveryAttention(TelegramCloudUploadJobState.FAILED))
        assertTrue(telegramCloudUploadNeedsRecoveryAttention(TelegramCloudUploadJobState.CATALOG_PENDING))
        assertFalse(telegramCloudUploadNeedsRecoveryAttention(TelegramCloudUploadJobState.QUEUED))
        assertFalse(telegramCloudUploadNeedsRecoveryAttention(TelegramCloudUploadJobState.UPLOADING))
        assertFalse(telegramCloudUploadNeedsRecoveryAttention(TelegramCloudUploadJobState.PAUSED))
        assertFalse(telegramCloudUploadNeedsRecoveryAttention(TelegramCloudUploadJobState.VERIFIED))
        assertFalse(telegramCloudUploadNeedsRecoveryAttention(TelegramCloudUploadJobState.CANCELLED))
    }
}
