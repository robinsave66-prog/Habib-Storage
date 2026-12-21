package com.habib.storage

import com.habib.storage.cloud.TelegramCloudUploadJobState
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TelegramCloudUploadQueueUiPolicyTest {
    @Test
    fun catalogPendingUploadIsVisibleAlongsideFailedAndStalledJobs() {
        assertTrue(isRecoverableUploadQueueState(TelegramCloudUploadJobState.CATALOG_PENDING))
        assertTrue(isRecoverableUploadQueueState(TelegramCloudUploadJobState.FAILED))
        assertTrue(isRecoverableUploadQueueState(TelegramCloudUploadJobState.UPLOADING))
        assertFalse(isRecoverableUploadQueueState(TelegramCloudUploadJobState.VERIFIED))
    }
}
