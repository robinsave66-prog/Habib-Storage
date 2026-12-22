package com.habib.storage

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.habib.storage.cloud.TelegramAccountDeletionGate
import com.habib.storage.cloud.TelegramCloudUploadJob
import com.habib.storage.cloud.TelegramCloudUploadJobState
import com.habib.storage.cloud.TelegramCloudUploadNotifications
import com.habib.storage.cloud.TelegramCloudUploadQueueStore
import com.habib.storage.vault.VaultKind
import java.io.File
import org.json.JSONObject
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
 * Step 5: atomic notice replace, corrupt-type safety, watchdog fresh
 * unlock, truthful notification cause, lease stale-save/account gate,
 * UPLOADING expired-lease retry, Vault execution phases.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class Step5NoticeLeaseExecutionTest {

    private val context: Context
        get() = ApplicationProvider.getApplicationContext()

    @Test
    fun replaceNoticeSegmentIsAtomicAndNeverDuplicates() {
        val store = PendingExpiredNoticeStore(context)
        val key = PendingExpiredNoticeStore.KEY_GALLERY
        store.clear(key)
        assertTrue(store.appendNotice(key, "Other outcome."))
        assertTrue(store.appendNotice(key, "Base could not be verified."))
        assertTrue(
            store.replaceNoticeSegment(
                key,
                "Base could not be verified.",
                "Base could not be verified. It was discarded."
            )
        )
        assertEquals(
            "Other outcome. Base could not be verified. It was discarded.",
            store.read(key)
        )
        // Replacing again with the same final segment is a no-op.
        assertTrue(
            store.replaceNoticeSegment(
                key,
                "Base could not be verified.",
                "Base could not be verified. It was discarded."
            )
        )
        assertEquals(
            "Other outcome. Base could not be verified. It was discarded.",
            store.read(key)
        )
        store.clear(key)
    }

    @Test
    fun corruptTypedNoticePreferenceNeverCrashes() {
        val preferences = context.getSharedPreferences(
            "pending_expired_notice_v1", Context.MODE_PRIVATE
        )
        preferences.edit().putInt("notice_gallery", 42).commit()
        val store = PendingExpiredNoticeStore(context)
        assertNull(store.read(PendingExpiredNoticeStore.KEY_GALLERY))
        assertNull(store.consumeNotice(PendingExpiredNoticeStore.KEY_GALLERY))
        assertFalse(
            store.removeNotice(PendingExpiredNoticeStore.KEY_GALLERY, "Anything.")
        )
        // Append recovers by overwriting the corrupt-typed value.
        assertTrue(
            store.appendNotice(PendingExpiredNoticeStore.KEY_GALLERY, "Recovered.")
        )
        assertEquals("Recovered.", store.read(PendingExpiredNoticeStore.KEY_GALLERY))
        store.clear(PendingExpiredNoticeStore.KEY_GALLERY)
    }

    @Test
    fun vaultReplaceNoticeSegmentKeepsKindIsolation() {
        val store = VaultPendingUnlockNoticeStore(context)
        store.clear(VaultKind.ORIGINAL)
        store.clear(VaultKind.FAKE)
        assertTrue(store.appendNotice("Base.", VaultKind.FAKE))
        assertTrue(store.replaceNoticeSegment("Base.", "Base. Final.", VaultKind.FAKE))
        assertEquals("Base. Final.", store.read(VaultKind.FAKE))
        assertNull(store.read(VaultKind.ORIGINAL))
        store.clear(VaultKind.FAKE)
    }

    @Test
    fun watchdogLocksOnlyWithoutFreshUnlock() {
        assertTrue(VaultSessionSecurityPolicy.shouldWatchdogLockApp(3, 3))
        assertFalse(VaultSessionSecurityPolicy.shouldWatchdogLockApp(3, 4))
    }

    @Test
    fun notificationCausePriorityIsProcessDeathThenScreenOff() {
        val processDeath = TelegramCloudUploadNotifications.permissionResultMessage(
            actualStatus = "Status.",
            permissionGranted = false,
            expired = true,
            screenOff = true,
            processDeath = true
        )
        assertTrue(processDeath.contains("app was restarted"))
        assertFalse(processDeath.contains("screen was turned off"))
        val screenOff = TelegramCloudUploadNotifications.permissionResultMessage(
            actualStatus = "Status.",
            permissionGranted = false,
            expired = true,
            screenOff = true,
            processDeath = false
        )
        assertTrue(screenOff.contains("screen was turned off"))
    }

    private fun stagedJob(name: String, accountId: String): TelegramCloudUploadJob {
        val directory = File(context.filesDir, "telegram_cloud_upload_staging")
        check(directory.mkdirs() || directory.isDirectory)
        val file = File(directory, name).apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
        return TelegramCloudUploadJob(
            accountId = accountId,
            channelId = 123L,
            opaqueFileName = file.name,
            stagingPath = file.absolutePath,
            expectedSizeBytes = file.length()
        )
    }

    @Test
    fun staleSaveNeverChangesLease() {
        val store = TelegramCloudUploadQueueStore(context)
        val now = System.currentTimeMillis()
        val job = stagedJob("dddddddddddddddddddddddddddddddd.hsv", "step5-account-a")
            .copy(
                state = TelegramCloudUploadJobState.UPLOADING,
                leaseOwner = "real-owner",
                leaseExpiresAtEpochMillis = now + 60_000L,
                updatedAtEpochMillis = now
            )
        store.save(job)
        // Newer snapshot trying to clear/replace/extend the lease.
        store.save(
            job.copy(
                leaseOwner = null,
                leaseExpiresAtEpochMillis = null,
                uploadedBytes = 2L,
                updatedAtEpochMillis = now + 10_000L
            )
        )
        var reread = store.get(job.jobId)!!
        assertEquals("real-owner", reread.leaseOwner)
        assertEquals(now + 60_000L, reread.leaseExpiresAtEpochMillis)
        store.save(
            job.copy(
                leaseOwner = "stale-owner",
                leaseExpiresAtEpochMillis = now + 999_000L,
                updatedAtEpochMillis = now + 20_000L
            )
        )
        reread = store.get(job.jobId)!!
        assertEquals("real-owner", reread.leaseOwner)
        assertEquals(now + 60_000L, reread.leaseExpiresAtEpochMillis)
        // Explicit release still works.
        assertTrue(store.release(job.jobId, "real-owner"))
        assertNull(store.get(job.jobId)?.leaseOwner)
        store.remove(job.jobId)
    }

    @Test
    fun removeForAccountWithLiveLeaseThrowsAndRemovesNothing() {
        val store = TelegramCloudUploadQueueStore(context)
        val now = System.currentTimeMillis()
        val live = stagedJob("eeeeeeeeeeeeeeeeeeeeeeeeeeeeeeee.hsv", "step5-account-b")
            .copy(
                leaseOwner = "live-owner",
                leaseExpiresAtEpochMillis = now + 60_000L
            )
        val other = stagedJob("ffffffffffffffffffffffffffffffff.hsv", "step5-account-b")
        store.save(live)
        store.save(other)
        assertThrows(IllegalStateException::class.java) {
            store.removeForAccount("step5-account-b")
        }
        assertNotNull(store.get(live.jobId))
        assertNotNull(store.get(other.jobId))
        assertTrue(store.release(live.jobId, "live-owner"))
        assertEquals(2, store.removeForAccount("step5-account-b").size)
    }

    @Test
    fun deletionGateBlocksClaimButNotRenew() {
        val store = TelegramCloudUploadQueueStore(context)
        val accountId = "step5-account-c"
        val job = stagedJob("11111111111111111111111111111111.hsv", accountId)
        store.save(job)
        TelegramAccountDeletionGate.begin(context, accountId)
        try {
            assertNull(store.claim(job.jobId, "new-owner"))
        } finally {
            TelegramAccountDeletionGate.complete(context, accountId)
        }
        val claimed = store.claim(job.jobId, "new-owner")
        assertNotNull(claimed)
        TelegramAccountDeletionGate.begin(context, accountId)
        try {
            // Renewal by the existing owner is not blocked by the gate.
            assertNotNull(store.renewLease(job.jobId, "new-owner"))
            assertNull(store.claim(job.jobId, "another-owner"))
        } finally {
            TelegramAccountDeletionGate.complete(context, accountId)
        }
        assertTrue(store.release(job.jobId, "new-owner"))
        store.remove(job.jobId)
    }

    @Test
    fun uploadingWithExpiredLeaseCanVerifyAndRetry() {
        val store = TelegramCloudUploadQueueStore(context)
        val now = System.currentTimeMillis()
        val job = stagedJob("22222222222222222222222222222222.hsv", "step5-account-d")
            .copy(
                state = TelegramCloudUploadJobState.UPLOADING,
                leaseOwner = "dead-owner",
                leaseExpiresAtEpochMillis = now - 1_000L
            )
        store.save(job)
        // Verify reaches the metadata check (not a state rejection):
        // missing catalogue metadata is the truthful failure.
        val failure = assertThrows(IllegalStateException::class.java) {
            store.verifyStagingAndMetadataForManualRetry(job.jobId)
        }
        assertTrue(failure.message!!.contains("catalogue metadata is missing"))
        // Retry from UPLOADING+expired lease re-keys to QUEUED.
        val uploading = store.get(job.jobId)!!.copy(
            state = TelegramCloudUploadJobState.UPLOADING,
            leaseOwner = "dead-owner",
            leaseExpiresAtEpochMillis = now - 1_000L,
            updatedAtEpochMillis = now + 1_000L
        )
        // Persist the expired-lease UPLOADING state via explicit APIs:
        // save() must not change the lease, so claim+expire is simulated
        // by a fresh record for a second job instead.
        val job2 = stagedJob("33333333333333333333333333333333.hsv", "step5-account-d")
            .copy(
                state = TelegramCloudUploadJobState.UPLOADING,
                leaseOwner = "dead-owner",
                leaseExpiresAtEpochMillis = now - 1_000L
            )
        store.save(job2)
        val retried = store.retry(job2.jobId)
        assertNotNull(retried)
        assertEquals(TelegramCloudUploadJobState.QUEUED, retried!!.state)
        assertNull(retried.leaseOwner)
        store.remove(job.jobId)
        store.remove(job2.jobId)
        assertEquals(TelegramCloudUploadJobState.UPLOADING, uploading.state)
    }

    @Test
    fun vaultExecutionPhaseAndExportedUriSurviveRecreation() {
        val store = VaultPendingPermissionStore(context)
        val record = VaultPendingPermissionResult(
            operation = "move",
            token = "step5-move-token",
            startedAtElapsedRealtime = 12_345L,
            screenOffGeneration = 3,
            fileId = "vault-file",
            phase = VaultPendingPermissionResult.PHASE_COPY_DONE,
            exportedUri = "content://media/external/images/media/9"
        )
        store.save(record)
        assertEquals(
            record,
            VaultPendingPermissionStore(context).read("move", "step5-move-token")
        )
        assertTrue(store.clear("move", "step5-move-token"))
    }

    @Test
    fun legacyVaultRecordMigratesToPermissionPhaseAndUnknownPhaseIsCorrupt() {
        val preferences = context.getSharedPreferences(
            "vault_pending_android_permission_v1", Context.MODE_PRIVATE
        )
        val legacy = JSONObject().apply {
            put("operation", "copy")
            put("token", "step5-legacy-token")
            put("startedAt", 12_345L)
            put("screenOffGeneration", 1)
            put("fileId", "vault-file")
            put("sourceUris", org.json.JSONArray())
            put("importedCount", 0)
            put("unsupportedCount", 0)
            put("unlockGenerationAtStart", 0)
            put("vaultKind", "ORIGINAL")
            put("vaultKindKnown", true)
            put("reported", false)
        }
        preferences.edit().putString("pending", legacy.toString()).commit()
        val migrated = VaultPendingPermissionStore(context)
            .read("copy", "step5-legacy-token")
        assertNotNull(migrated)
        assertEquals(
            VaultPendingPermissionResult.PHASE_PERMISSION, migrated!!.phase
        )
        legacy.put("phase", "mystery")
        preferences.edit().putString("pending", legacy.toString()).commit()
        assertNull(
            VaultPendingPermissionStore(context).read("copy", "step5-legacy-token")
        )
        assertTrue(VaultPendingPermissionStore(context).hasCorruptRecord())
        assertTrue(VaultPendingPermissionStore(context).clearCorruptRecord())
    }
}
