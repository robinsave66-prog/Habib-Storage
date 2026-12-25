package com.habib.storage

import com.habib.storage.cloud.TelegramCloudUploadJob
import com.habib.storage.cloud.TelegramCloudUploadJobState
import com.habib.storage.cloud.TelegramCloudUploadResult
import com.habib.storage.cloud.TelegramCloudUploadResultStage
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.junit.Test

class TelegramCloudUploadQueueUiPolicyTest {
    @Test
    fun galleryUploadCanOnlyUseItsOriginatingConnectedAccount() {
        val selected = setOf("telegram-a", "telegram-b")
        val connected = setOf("telegram-a", "telegram-b")

        assertEquals(
            setOf("telegram-a"),
            resolveTelegramUploadAccountSelection("telegram-a", selected, connected)
        )
        assertTrue(
            resolveTelegramUploadAccountSelection("telegram-a", selected, setOf("telegram-b")).isEmpty()
        )
        assertEquals(
            selected,
            resolveTelegramUploadAccountSelection(null, selected, connected)
        )
    }

    @Test
    fun galleryAccountScopeClearsOnNavigationAndIsNotRestoredInANewProcess() {
        val currentProcess = TelegramCloudUploadTargetSession()
        currentProcess.select("telegram-a")
        assertEquals("telegram-a", currentProcess.accountId)

        currentProcess.onNavigate("Gallery")
        assertNull(currentProcess.accountId)

        // remember-created state is process-local; a recreated process gets a fresh session.
        val recreatedProcess = TelegramCloudUploadTargetSession()
        assertNull(recreatedProcess.accountId)
    }

    @Test
    fun queueOnlyResultNeverClaimsTelegramUploadOrCataloguePublicationIsVerified() {
        val summary = telegramUploadBatchSummary(
            results = listOf(
                TelegramCloudUploadResult(
                    accountId = "telegram-a",
                    accountName = "Account A",
                    success = true,
                    message = "Encrypted file queued.",
                    stage = TelegramCloudUploadResultStage.QUEUED
                )
            ),
            failure = null,
            stoppedAfterCurrentFile = false
        )

        assertTrue(summary.contains("queued", ignoreCase = true))
        assertTrue(summary.contains("catalogue publication", ignoreCase = true))
        assertFalse(summary.contains("uploaded and verified", ignoreCase = true))
    }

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
