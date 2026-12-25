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
