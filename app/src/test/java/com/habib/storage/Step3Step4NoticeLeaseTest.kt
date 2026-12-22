package com.habib.storage

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.habib.storage.cloud.TelegramCloudUploadJob
import com.habib.storage.cloud.TelegramCloudUploadJobState
import com.habib.storage.cloud.TelegramCloudUploadQueueStore
import com.habib.storage.cloud.appendUploadLastErrorNote
import com.habib.storage.cloud.catalogPendingFallbackError
import com.habib.storage.cloud.hasExpiredLease
import com.habib.storage.cloud.hasLiveLease
import com.habib.storage.cloud.uploadLeaseBlockedReason
import com.habib.storage.vault.VaultKind
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Step 3/4: expired-notice persistence matrix (core paths), reconcile
 * claim, lease expiry policy, lastError preservation.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class Step3Step4NoticeLeaseTest {

    private val context: Context
        get() = ApplicationProvider.getApplicationContext()

    // ---- Notice persist matrix ----

    @Test
    fun pendingExpiredNoticeAppendDedupConsumeOnceAndKeyIsolation() {
        val gallery = PendingExpiredNoticeStore.KEY_GALLERY
        val telegram = PendingExpiredNoticeStore.KEY_TELEGRAM_UPLOAD
        assertTrue(PendingExpiredNoticeStore(context).appendNotice(gallery, "Consent expired."))
        // Same segment again: deduped, still one copy.
        assertTrue(PendingExpiredNoticeStore(context).appendNotice(gallery, "Consent expired."))
        assertTrue(PendingExpiredNoticeStore(context).appendNotice(gallery, "Rename expired."))
        assertEquals(
            "Consent expired. Rename expired.",
            PendingExpiredNoticeStore(context).read(gallery)
        )
        // Other screen key untouched.
        assertNull(PendingExpiredNoticeStore(context).read(telegram))
        // Consume returns once, then empty.
        assertEquals(
            "Consent expired. Rename expired.",
            PendingExpiredNoticeStore(context).consumeNotice(gallery)
        )
        assertNull(PendingExpiredNoticeStore(context).consumeNotice(gallery))
    }

    @Test
    fun pendingExpiredNoticeRemoveSegmentKeepsOtherSegments() {
        val key = PendingExpiredNoticeStore.KEY_DOWNLOAD_LOCATION
        PendingExpiredNoticeStore(context).appendNotice(key, "First expired.")
        PendingExpiredNoticeStore(context).appendNotice(key, "Second expired.")
        assertTrue(
            PendingExpiredNoticeStore(context).removeNotice(key, "First expired.")
        )
        assertEquals("Second expired.", PendingExpiredNoticeStore(context).read(key))
    }

    @Test
    fun vaultUnlockNoticeConsumeIsKindIsolated() {
        val store = VaultPendingUnlockNoticeStore(context)
        store.appendNotice("Fake picker expired.", VaultKind.FAKE)
        store.appendNotice("Original picker expired.", VaultKind.ORIGINAL)
        // Original unlock must not consume the Fake notice (no leak).
        assertEquals(
            "Original picker expired.",
            store.consumeNotice(VaultKind.ORIGINAL)
        )
        assertEquals("Fake picker expired.", store.read(VaultKind.FAKE))
        assertEquals("Fake picker expired.", store.consumeNotice(VaultKind.FAKE))
        assertNull(store.consumeNotice(VaultKind.FAKE))
    }

    @Test
    fun reconcileClaimAdmitsOneReporterPerStore() {
        assertTrue(PendingReconcileClaims.tryClaim("test-store", "token-1"))
        assertFalse(PendingReconcileClaims.tryClaim("test-store", "token-2"))
        assertTrue(PendingReconcileClaims.tryClaim("other-store", "token-2"))
        PendingReconcileClaims.release("test-store", "token-1")
        assertTrue(PendingReconcileClaims.tryClaim("test-store", "token-2"))
        PendingReconcileClaims.release("test-store", "token-2")
        PendingReconcileClaims.release("other-store", "token-2")
    }

    @Test
    fun pickerLaunchEvidencePersistsScreenOffGeneration() {
        PendingPickerLaunchEvidenceStore(context).save(
            "telegram-upload-files", 7, startedAtElapsedRealtime = 123_000L
        )
        assertEquals(
            7,
            PendingPickerLaunchEvidenceStore(context)
                .screenOffGeneration("telegram-upload-files")
        )
        assertEquals(
            123_000L,
            PendingPickerLaunchEvidenceStore(context)
                .startedAtElapsedRealtime("telegram-upload-files")
        )
        PendingPickerLaunchEvidenceStore(context).clear("telegram-upload-files")
        assertNull(
            PendingPickerLaunchEvidenceStore(context)
                .screenOffGeneration("telegram-upload-files")
        )
    }

    // ---- Lease policy / UI reasons ----

    private fun job(
        state: TelegramCloudUploadJobState,
        leaseOwner: String? = null,
        leaseExpiresAt: Long? = null,
        lastError: String? = null
    ): TelegramCloudUploadJob {
        val catalogPending = state == TelegramCloudUploadJobState.CATALOG_PENDING
        return TelegramCloudUploadJob(
            accountId = "telegram-account-1",
            channelId = 123L,
            opaqueFileName = "0123456789abcdef0123456789abcdef.hsv",
            stagingPath = "/tmp/staging.hsv",
            expectedSizeBytes = 4L,
            state = state,
            lastError = lastError,
            leaseOwner = leaseOwner,
            leaseExpiresAtEpochMillis = leaseExpiresAt,
            messageId = if (catalogPending) 9L else null,
            catalogMetadataPath = if (catalogPending) "/tmp/meta.hsc" else null,
            remoteFileId = if (catalogPending) "remote-1" else null,
            remoteSizeBytes = if (catalogPending) 4L else null,
            uploadedAtEpochMillis = if (catalogPending) 1L else null
        )
    }

    @Test
    fun liveLeaseBlocksAndExpiredLeaseRecoversInEveryState() {
        val now = System.currentTimeMillis()
        TelegramCloudUploadJobState.entries.forEach { state ->
            val live = job(state, "owner", now + 60_000L)
            assertTrue("$state live", live.hasLiveLease(now))
            assertFalse("$state live", live.hasExpiredLease(now))
            assertNotNull("$state live reason", uploadLeaseBlockedReason(live, now))
            val expired = job(state, "owner", now - 1L)
            assertFalse("$state expired", expired.hasLiveLease(now))
            assertTrue("$state expired", expired.hasExpiredLease(now))
            assertTrue(
                "$state expired reason",
                uploadLeaseBlockedReason(expired, now)!!.contains("recovering")
            )
            assertNull(uploadLeaseBlockedReason(job(state), now))
        }
        assertTrue(
            uploadLeaseBlockedReason(
                job(TelegramCloudUploadJobState.CATALOG_PENDING, "o", now + 60_000L),
                now
            )!!.contains("publisher is still running")
        )
    }

    @Test
    fun catalogPendingFallbackReasonWhenLastErrorEmpty() {
        val empty = job(TelegramCloudUploadJobState.CATALOG_PENDING, lastError = "  ")
        assertTrue(catalogPendingFallbackError(empty).contains("Retry Sync"))
        val saved = job(
            TelegramCloudUploadJobState.CATALOG_PENDING, lastError = "Real cause."
        )
        assertEquals("Real cause.", catalogPendingFallbackError(saved))
    }

    @Test
    fun lastErrorNoteAppendPreservesRealCause() {
        assertEquals(
            "Real cause. Recovery note.",
            appendUploadLastErrorNote("Real cause.", "Recovery note.")
        )
        assertEquals("Note only.", appendUploadLastErrorNote(null, "Note only."))
        assertEquals(
            "Real cause. Recovery note.",
            appendUploadLastErrorNote("Real cause. Recovery note.", "Recovery note.")
        )
    }

    @Test
    fun deleteConfirmWithLiveLeaseDoesNotCancelWorker() {
        val now = System.currentTimeMillis()
        val live = job(TelegramCloudUploadJobState.FAILED, "owner", now + 60_000L)
        var cancelCount = 0
        assertThrows(IllegalStateException::class.java) {
            runBlocking {
                deleteTelegramCloudUploadJob(
                    jobId = live.jobId,
                    loadJob = { live },
                    cancelAndAwait = { cancelCount++ },
                    releaseCatalogPendingLease = { true },
                    removeAndDelete = { true }
                )
            }
        }
        assertEquals(0, cancelCount)
    }

    @Test
    fun deleteConfirmWithExpiredLeaseProceeds() = runBlocking {
        val now = System.currentTimeMillis()
        val expired = job(TelegramCloudUploadJobState.FAILED, "owner", now - 1L)
        var cancelCount = 0
        var deleteCount = 0
        deleteTelegramCloudUploadJob(
            jobId = expired.jobId,
            loadJob = { expired },
            cancelAndAwait = { cancelCount++ },
            releaseCatalogPendingLease = { true },
            removeAndDelete = { deleteCount++; true }
        )
        assertEquals(1, cancelCount)
        assertEquals(1, deleteCount)
    }

    // ---- Store: lastError preservation + live-lease skip ----

    private fun stagedJob(name: String): TelegramCloudUploadJob {
        val directory = File(context.filesDir, "telegram_cloud_upload_staging")
        check(directory.mkdirs() || directory.isDirectory)
        val file = File(directory, name).apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
        return TelegramCloudUploadJob(
            accountId = "telegram-account-1",
            channelId = 123L,
            opaqueFileName = file.name,
            stagingPath = file.absolutePath,
            expectedSizeBytes = file.length()
        )
    }

    @Test
    fun recoverExpiredLeasePreservesRealLastError() {
        val store = TelegramCloudUploadQueueStore(context)
        val queued = stagedJob("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa.hsv").copy(
            state = TelegramCloudUploadJobState.UPLOADING,
            lastError = "Network dropped mid-upload.",
            leaseOwner = "dead-owner",
            leaseExpiresAtEpochMillis = System.currentTimeMillis() - 1_000L
        )
        store.save(queued)
        val recovered = store.recoverExpiredLeases()
        assertEquals(1, recovered.size)
        val error = recovered.single().lastError!!
        assertTrue(error.contains("Network dropped mid-upload."))
        assertTrue(error.contains("stopped responding"))
    }

    @Test
    fun failVerifiedMissingMetadataSkipsLiveLease() {
        val store = TelegramCloudUploadQueueStore(context)
        val verified = stagedJob("bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb.hsv").copy(
            state = TelegramCloudUploadJobState.VERIFIED,
            leaseOwner = "live-owner",
            leaseExpiresAtEpochMillis = System.currentTimeMillis() + 60_000L
        )
        store.save(verified)
        val failed = store.failVerifiedJobsMissingCatalogMetadata()
        assertTrue(failed.none { it.jobId == verified.jobId })
        assertEquals(
            TelegramCloudUploadJobState.VERIFIED,
            store.get(verified.jobId)?.state
        )
    }

    @Test
    fun enqueueFailureKeepsQueuedAndRecordsReason() {
        val store = TelegramCloudUploadQueueStore(context)
        val queued = stagedJob("cccccccccccccccccccccccccccccccc.hsv").copy(
            lastError = "Earlier cause."
        )
        store.save(queued)
        assertTrue(store.recordEnqueueFailure(queued.jobId, "WorkManager unavailable."))
        val reread = store.get(queued.jobId)!!
        assertEquals(TelegramCloudUploadJobState.QUEUED, reread.state)
        assertTrue(reread.lastError!!.contains("Earlier cause."))
        assertTrue(reread.lastError!!.contains("could not be restarted"))
    }
}
