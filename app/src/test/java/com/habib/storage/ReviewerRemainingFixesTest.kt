package com.habib.storage

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.habib.storage.cloud.TelegramAccountDeletionGate
import com.habib.storage.cloud.TelegramCloudUploadJob
import com.habib.storage.cloud.TelegramCloudUploadJobState
import com.habib.storage.cloud.TelegramCloudUploadQueueStore
import com.habib.storage.cloud.appendUploadLastErrorNote
import com.habib.storage.cloud.enqueueFailureNote
import com.habib.storage.vault.VaultKind
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Reviewer remaining fixes: enqueue-note truth/dedup, Fake generic
 * corrupt path, second-corrupt duplicate, restored-picker watchdog
 * generation, and live-lock recheck before async-guarded launches.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ReviewerRemainingFixesTest {

    private val context: Context
        get() = ApplicationProvider.getApplicationContext()

    // ---- 1. Enqueue-blocked note: truthful wording + truncated dedup ----

    @Test
    fun enqueueFailureNoteOnlyPromisesAutomaticRetryWhenRetryable() {
        val retryable = enqueueFailureNote(
            TelegramCloudUploadJobState.QUEUED, retryCount = 1,
            accountDeleting = false, reason = "WorkManager unavailable"
        )
        assertTrue(retryable.contains("It will be retried automatically."))

        val retryLimit = enqueueFailureNote(
            TelegramCloudUploadJobState.QUEUED,
            retryCount = TelegramCloudUploadQueueStore.MAX_RETRIES,
            accountDeleting = false,
            reason = "automatic retry limit (3) reached"
        )
        assertTrue(retryLimit.contains("will not be retried automatically"))
        assertTrue(retryLimit.contains("use Retry"))

        val deleting = enqueueFailureNote(
            TelegramCloudUploadJobState.QUEUED, retryCount = 0,
            accountDeleting = true,
            reason = "Telegram account deletion is in progress"
        )
        assertTrue(deleting.contains("will not be retried automatically"))
        assertFalse(deleting.contains("It will be retried automatically."))

        for (state in listOf(
            TelegramCloudUploadJobState.FAILED,
            TelegramCloudUploadJobState.PAUSED,
            TelegramCloudUploadJobState.UPLOADING
        )) {
            val note = enqueueFailureNote(
                state, retryCount = 0, accountDeleting = false,
                reason = "upload is ${state.name.lowercase()}, not queued"
            )
            assertTrue("$state: $note", note.contains("will not be retried automatically"))
            assertFalse("$state: $note", note.contains("It will be retried automatically."))
        }
    }

    @Test
    fun appendUploadLastErrorNoteDedupsOnTruncatedNoteAndKeepsCause() {
        val cause = "Network dropped mid-upload with a very specific reason."
        val longNote = "Upload worker was not restarted: " + "x".repeat(160) +
            " It will not be retried automatically; use Retry to try again."
        var result = appendUploadLastErrorNote(cause, longNote)
        assertTrue(result.contains(cause))
        assertTrue(result.length <= 240)
        // Repeating the same long note must not append another copy or
        // squeeze the real cause out (dedup on the truncated note).
        repeat(5) { result = appendUploadLastErrorNote(result, longNote) }
        assertTrue(result.contains(cause))
        assertEquals(
            1, result.split("Upload worker was not restarted").size - 1
        )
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
    fun recordEnqueueFailureTruthfulAndNotDuplicatedOnRepeat() {
        val store = TelegramCloudUploadQueueStore(context)

        // FAILED: no automatic-retry promise, cause kept, repeat deduped.
        val failed = stagedJob(
            "dddddddddddddddddddddddddddddddd.hsv", "acct-failed"
        ).copy(
            state = TelegramCloudUploadJobState.FAILED,
            lastError = "Earlier real cause."
        )
        store.save(failed)
        repeat(3) {
            assertTrue(
                store.recordEnqueueFailure(
                    failed.jobId, "upload is failed, not queued"
                )
            )
        }
        val failedError = store.get(failed.jobId)!!.lastError!!
        assertTrue(failedError.contains("Earlier real cause."))
        assertTrue(failedError.contains("will not be retried automatically"))
        assertEquals(
            1, failedError.split("Upload worker was not restarted").size - 1
        )

        // QUEUED at the retry limit: no automatic-retry promise.
        val exhausted = stagedJob(
            "eeeeeeeeeeeeeeeeeeeeeeeeeeeeeeee.hsv", "acct-exhausted"
        ).copy(retryCount = TelegramCloudUploadQueueStore.MAX_RETRIES)
        store.save(exhausted)
        assertTrue(
            store.recordEnqueueFailure(
                exhausted.jobId, "automatic retry limit (3) reached"
            )
        )
        assertTrue(
            store.get(exhausted.jobId)!!.lastError!!
                .contains("will not be retried automatically")
        )

        // QUEUED while the account is being deleted: no promise.
        val deleting = stagedJob(
            "ffffffffffffffffffffffffffffffff.hsv", "acct-deleting"
        )
        store.save(deleting)
        TelegramAccountDeletionGate.begin(context, "acct-deleting")
        try {
            assertTrue(
                store.recordEnqueueFailure(
                    deleting.jobId,
                    "Telegram account deletion is in progress"
                )
            )
        } finally {
            TelegramAccountDeletionGate.complete(context, "acct-deleting")
        }
        assertTrue(
            store.get(deleting.jobId)!!.lastError!!
                .contains("will not be retried automatically")
        )

        // QUEUED and retryable: the automatic-retry promise stays.
        val queued = stagedJob(
            "11111111111111111111111111111111.hsv", "acct-queued"
        )
        store.save(queued)
        assertTrue(
            store.recordEnqueueFailure(queued.jobId, "WorkManager unavailable.")
        )
        assertTrue(
            store.get(queued.jobId)!!.lastError!!
                .contains("It will be retried automatically.")
        )
    }

    // ---- 2. Fake generic corrupt path ----

    @Test
    fun genericCorruptReportOnlyShownAndConsumedInOriginalSession() {
        assertEquals(
            CorruptVaultGenericDisplay.SHOW_GENERIC,
            corruptVaultGenericDisplay(VaultKind.ORIGINAL, catalogOpen = true, appLocked = false)
        )
        // Fake session: neutral saved note, segment untouched.
        assertEquals(
            CorruptVaultGenericDisplay.NEUTRAL_SAVED,
            corruptVaultGenericDisplay(VaultKind.FAKE, catalogOpen = true, appLocked = false)
        )
        // No session yet: also neutral, segment kept for Original.
        assertEquals(
            CorruptVaultGenericDisplay.NEUTRAL_SAVED,
            corruptVaultGenericDisplay(null, catalogOpen = false, appLocked = false)
        )
        // App-locked always keeps the segment saved, any session.
        assertEquals(
            CorruptVaultGenericDisplay.KEEP_SAVED,
            corruptVaultGenericDisplay(VaultKind.ORIGINAL, catalogOpen = true, appLocked = true)
        )
        assertEquals(
            CorruptVaultGenericDisplay.KEEP_SAVED,
            corruptVaultGenericDisplay(VaultKind.FAKE, catalogOpen = true, appLocked = true)
        )
    }

    // ---- 3. Second corrupt with the same label: no duplicate sentence ----

    @Test
    fun secondCorruptSameLabelDoesNotDuplicateFinalReport() {
        val base =
            "A previous Vault import could not be verified. Check Vault before retrying."
        val discarded = "$base It was discarded."
        val notDiscarded =
            "$base It could not be discarded. Restart the app, then try again."

        // Identical second outcome: exactly one final report survives.
        assertEquals(
            discarded, replaceNoticeSegmentText(discarded, base, discarded)
        )
        assertEquals(
            "Other notice. $discarded",
            replaceNoticeSegmentText("Other notice. $discarded", base, discarded)
        )
        assertEquals(
            "$discarded Other notice.",
            replaceNoticeSegmentText("$discarded Other notice.", base, discarded)
        )

        // Different second outcome: previous final (base + tail) is
        // replaced whole, no stale tail beside the new report.
        assertEquals(
            notDiscarded,
            replaceNoticeSegmentText(discarded, base, notDiscarded)
        )
        assertEquals(
            "Other notice. $notDiscarded",
            replaceNoticeSegmentText("Other notice. $discarded", base, notDiscarded)
        )
        assertEquals(
            discarded,
            replaceNoticeSegmentText(notDiscarded, base, discarded)
        )

        // Gallery wording tail is replaced whole too.
        val galleryBase =
            "A previous Gallery operation could not be verified; check the file(s) before retrying."
        val galleryFinal = "$galleryBase It was discarded. Gallery was refreshed."
        assertEquals(
            galleryFinal,
            replaceNoticeSegmentText(galleryFinal, galleryBase, galleryFinal)
        )
    }

    @Test
    fun corruptReportSequenceTwiceThroughStoreKeepsOneCopy() {
        val store = PendingExpiredNoticeStore(context)
        val key = PendingExpiredNoticeStore.KEY_PRIVATE_VAULT
        val base =
            "A previous Vault import could not be verified. Check Vault before retrying."
        val report = "$base It was discarded."
        // First corrupt: append base, replace with final report.
        assertTrue(store.appendNotice(key, base))
        assertTrue(store.replaceNoticeSegment(key, base, report))
        assertEquals(report, store.read(key))
        // Second corrupt, same label/outcome: append de-duplicates
        // against the final report, replace keeps one copy.
        assertTrue(store.appendNotice(key, base))
        assertTrue(store.replaceNoticeSegment(key, base, report))
        assertEquals(report, store.read(key))
    }

    // ---- 4. Restored-picker watchdog generation ----

    @Test
    fun restoredPickerWatchdogLocksInitialUnlockButNotFreshUnlock() {
        // Recreated Activity: scheduled while locked at generation 0,
        // initial unlock produces generation 1 and must be locked at
        // expiry; a later lock + fresh unlock (2) must survive.
        val restoredBaseline = VaultSessionSecurityPolicy
            .watchdogUnlockGenerationBaseline(
                currentUnlockGeneration = 0,
                appUnlockedAtSchedule = false,
                restoredPicker = true
            )
        assertEquals(1, restoredBaseline)
        assertTrue(
            VaultSessionSecurityPolicy.shouldWatchdogLockApp(restoredBaseline, 1)
        )
        assertFalse(
            VaultSessionSecurityPolicy.shouldWatchdogLockApp(restoredBaseline, 2)
        )

        // Picker launched while already unlocked: baseline is the
        // current generation; same session locks, fresh unlock survives.
        val launchedBaseline = VaultSessionSecurityPolicy
            .watchdogUnlockGenerationBaseline(
                currentUnlockGeneration = 3,
                appUnlockedAtSchedule = true,
                restoredPicker = false
            )
        assertEquals(3, launchedBaseline)
        assertTrue(
            VaultSessionSecurityPolicy.shouldWatchdogLockApp(launchedBaseline, 3)
        )
        assertFalse(
            VaultSessionSecurityPolicy.shouldWatchdogLockApp(launchedBaseline, 4)
        )

        // Restored but somehow already unlocked: no +1 shift.
        assertEquals(
            5,
            VaultSessionSecurityPolicy.watchdogUnlockGenerationBaseline(
                currentUnlockGeneration = 5,
                appUnlockedAtSchedule = true,
                restoredPicker = true
            )
        )
    }

    // ---- 5. Live-lock recheck before async-guarded launches ----

    @Test
    fun galleryLaunchAfterAsyncGuardRequiresLiveUnlock() {
        assertTrue(galleryLaunchAllowedAfterAsyncGuard(isLiveAppLocked = false))
        assertFalse(galleryLaunchAllowedAfterAsyncGuard(isLiveAppLocked = true))
    }

    @Test
    fun everyAsyncGuardedGalleryLaunchRechecksLiveLock() {
        // Folder picker + restore + delete-confirm + vault_move consent
        // launches must each recheck live lock immediately before launch.
        val sourceRoot = generateSequence(File(System.getProperty("user.dir"))) {
            it.parentFile
        }.map { File(it, "app/src/main/java/com/habib/storage") }
            .firstOrNull { it.isDirectory }
            ?: File("src/main/java/com/habib/storage")
        val source = File(sourceRoot, "DeviceGallery.kt").readText()
        val occurrences = source.split("galleryLaunchBlockedByLock(").size - 1
        // One definition plus at least the four launch call sites.
        assertTrue("occurrences=$occurrences", occurrences >= 5)
    }
}
