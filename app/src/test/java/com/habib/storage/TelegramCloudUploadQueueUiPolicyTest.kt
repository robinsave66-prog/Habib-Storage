package com.habib.storage

import com.habib.storage.cloud.TelegramCloudUploadJob
import com.habib.storage.cloud.TelegramCloudUploadJobState
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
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

    @Test
    fun deleteFlowHandlesEveryRecoverableStateAndOnlyReleasesCatalogPendingLease() = runBlocking {
        val states = listOf(
            TelegramCloudUploadJobState.QUEUED,
            TelegramCloudUploadJobState.UPLOADING,
            TelegramCloudUploadJobState.PAUSED,
            TelegramCloudUploadJobState.FAILED,
            TelegramCloudUploadJobState.CANCELLED,
            TelegramCloudUploadJobState.CATALOG_PENDING
        )

        states.forEach { state ->
            val job = uploadJob(state)
            var cancelCount = 0
            var leaseReleaseCount = 0
            var deleteCount = 0

            deleteTelegramCloudUploadJob(
                jobId = job.jobId,
                loadJob = { requestedId ->
                    assertEquals(job.jobId, requestedId)
                    job
                },
                cancelAndAwait = { requestedId ->
                    assertEquals(job.jobId, requestedId)
                    cancelCount++
                },
                releaseCatalogPendingLease = { requestedId ->
                    assertEquals(job.jobId, requestedId)
                    leaseReleaseCount++
                    true
                },
                removeAndDelete = { requestedId ->
                    assertEquals(job.jobId, requestedId)
                    deleteCount++
                    true
                }
            )

            assertEquals("Worker cancellation should run for $state", 1, cancelCount)
            assertEquals(
                "Only CATALOG_PENDING should release a catalogue lease",
                if (state == TelegramCloudUploadJobState.CATALOG_PENDING) 1 else 0,
                leaseReleaseCount
            )
            assertEquals("The queue deletion should run for $state", 1, deleteCount)
        }
    }

    @Test
    fun deleteFlowDoesNotDeleteWhenCatalogLeaseCannotBeReleased() = runBlocking {
        val job = uploadJob(TelegramCloudUploadJobState.CATALOG_PENDING)
        var deleteCount = 0

        val failure = runCatching {
            deleteTelegramCloudUploadJob(
                jobId = job.jobId,
                loadJob = { job },
                cancelAndAwait = {},
                releaseCatalogPendingLease = { false },
                removeAndDelete = {
                    deleteCount++
                    true
                }
            )
        }.exceptionOrNull()

        assertTrue(failure is IllegalStateException)
        assertEquals(0, deleteCount)
    }

    private fun uploadJob(state: TelegramCloudUploadJobState) = TelegramCloudUploadJob(
        accountId = "delete-flow-account",
        channelId = 123L,
        opaqueFileName = "0123456789abcdef0123456789abcdef.hsv",
        stagingPath = "/tmp/0123456789abcdef0123456789abcdef.hsv",
        expectedSizeBytes = 1L,
        state = state,
        messageId = if (state == TelegramCloudUploadJobState.CATALOG_PENDING) 10L else null,
        remoteFileId = if (state == TelegramCloudUploadJobState.CATALOG_PENDING) "remote-file" else null,
        remoteSizeBytes = if (state == TelegramCloudUploadJobState.CATALOG_PENDING) 1L else null,
        uploadedAtEpochMillis = if (state == TelegramCloudUploadJobState.CATALOG_PENDING) 1_700_000_000_000L else null,
        catalogMetadataPath = if (state == TelegramCloudUploadJobState.CATALOG_PENDING) "/tmp/catalog-meta-test.hsc" else null
    )

}
