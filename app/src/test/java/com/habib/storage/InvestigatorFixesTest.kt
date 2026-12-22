package com.habib.storage

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.habib.storage.cloud.TelegramCloudUploadNotifications
import com.habib.storage.cloud.TelegramCloudUploadWorker
import com.habib.storage.vault.VaultKind
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Investigator fixes: token-idempotent notices, shown-unacknowledged
 * lifecycle, corrupt label replace, truthful UNKNOWN cause, watchdog
 * generation binding, worker heartbeat lease, Installed wording.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class InvestigatorFixesTest {

    private val context: Context
        get() = ApplicationProvider.getApplicationContext()

    private fun source(fileName: String): String {
        val root = generateSequence(File(System.getProperty("user.dir"))) {
            it.parentFile
        }.map { File(it, "app/src/main/java/com/habib/storage") }
            .firstOrNull { it.isDirectory }
            ?: File("src/main/java/com/habib/storage")
        return File(root, fileName).readText()
    }

    @Test
    fun appendNoticeOnceTombstoneSurvivesConsumeAndBlocksRegeneratedText() {
        val store = PendingExpiredNoticeStore(context)
        val key = PendingExpiredNoticeStore.KEY_GALLERY
        store.clear(key)
        assertTrue(store.appendNoticeOnce(key, "tok-1", "Outcome one."))
        assertTrue(store.hasReportedToken(key, "tok-1"))
        // Shown + consumed: tombstone must survive.
        assertEquals("Outcome one.", store.consumeNoticeForDisplay(key))
        assertTrue(store.hasReportedToken(key, "tok-1"))
        // Regenerated (different) text for the same token: no duplicate.
        assertTrue(store.appendNoticeOnce(key, "tok-1", "Outcome interrupted."))
        assertNull(store.read(key))
        // A different token still reports.
        assertTrue(store.appendNoticeOnce(key, "tok-2", "Outcome two."))
        assertEquals("Outcome two.", store.read(key))
    }

    @Test
    fun appendNoticeOnceTombstoneListIsBounded() {
        val store = PendingExpiredNoticeStore(context)
        val key = PendingExpiredNoticeStore.KEY_TELEGRAM_UPLOAD
        store.clear(key)
        val total = PendingExpiredNoticeStore.MAX_REPORTED_TOKENS + 44
        repeat(total) { i ->
            assertTrue(store.appendNoticeOnce(key, "tok-$i", "Report $i."))
        }
        // Oldest tombstones fall off the bounded list; recent ones stay.
        assertFalse(store.hasReportedToken(key, "tok-0"))
        assertFalse(
            store.hasReportedToken(
                key,
                "tok-${total - PendingExpiredNoticeStore.MAX_REPORTED_TOKENS - 1}"
            )
        )
        assertTrue(store.hasReportedToken(key, "tok-${total - 1}"))
        assertTrue(
            store.hasReportedToken(
                key,
                "tok-${total - PendingExpiredNoticeStore.MAX_REPORTED_TOKENS}"
            )
        )
    }

    @Test
    fun shownUnacknowledgedReappendsOnLockAndAcknowledgesOnLeave() {
        val store = PendingExpiredNoticeStore(context)
        val key = PendingExpiredNoticeStore.KEY_DOWNLOAD_LOCATION
        store.clear(key)
        store.acknowledgeShown(key)
        assertTrue(store.appendNoticeOnce(key, "tok-a", "Saved outcome."))
        assertEquals("Saved outcome.", store.consumeNoticeForDisplay(key))
        assertNull(store.read(key))
        // Lock/disposal: shown notice returns to the saved slot.
        assertTrue(store.reappendShown(key))
        assertEquals("Saved outcome.", store.read(key))
        // Show again, then normal leave acknowledges it for good.
        assertEquals("Saved outcome.", store.consumeNoticeForDisplay(key))
        assertTrue(store.acknowledgeShown(key))
        assertTrue(store.reappendShown(key))
        assertNull(store.read(key))
    }

    @Test
    fun vaultNoticeOnceIsKindBoundAndFakeCannotConsumeOriginal() {
        val store = VaultPendingUnlockNoticeStore(context)
        store.clear(VaultKind.ORIGINAL)
        store.clear(VaultKind.FAKE)
        assertTrue(
            store.appendNoticeOnce("Original outcome.", VaultKind.ORIGINAL, "vtok")
        )
        assertTrue(store.hasReportedToken("vtok", VaultKind.ORIGINAL))
        assertFalse(store.hasReportedToken("vtok", VaultKind.FAKE))
        // Fake session sees nothing of the Original notice.
        assertNull(store.consumeNoticeForDisplay(VaultKind.FAKE))
        assertEquals(
            "Original outcome.", store.consumeNoticeForDisplay(VaultKind.ORIGINAL)
        )
        // Same token regenerated text does not duplicate after consume.
        assertTrue(
            store.appendNoticeOnce("Interrupted.", VaultKind.ORIGINAL, "vtok")
        )
        assertNull(store.read(VaultKind.ORIGINAL))
    }

    @Test
    fun corruptLabelReplaceRemovesInstalledTailsAndStaleOutcome() {
        val store = PendingExpiredNoticeStore(context)
        val key = PendingExpiredNoticeStore.KEY_INSTALLED_EXPORT
        store.clear(key)
        val base = "A previous app export could not be verified. " +
            "The selected destination may contain an empty or incomplete ZIP; " +
            "check it before relying on it."
        val discarded = corruptRecordReport(
            base, cleared = true,
            clearedTail = "It was discarded. Export again when ready.",
            unclearedTail =
                "It could not be discarded. Restart the app, then export again."
        )
        assertTrue(store.appendNotice(key, discarded))
        // Same label, different outcome: whole old segment replaced.
        val kept = corruptRecordReport(
            base, cleared = false,
            clearedTail = "It was discarded. Export again when ready.",
            unclearedTail =
                "It could not be discarded. Restart the app, then export again."
        )
        assertTrue(store.replaceCorruptNotice(key, "app export", base, kept))
        assertEquals(kept, store.read(key))
        assertFalse(store.read(key)!!.contains("It was discarded"))
    }

    @Test
    fun unknownCauseWordingNeverClaimsTenMinutes() {
        assertEquals(
            " or was interrupted",
            galleryExpiryCauseText(GalleryExpiryCause.UNKNOWN)
        )
        val vault = vaultPickerExpiryMessage(VaultPickerExpiryCause.UNKNOWN, 1)
        assertTrue(vault.contains("expired or was interrupted"))
        assertFalse(vault.contains("ten-minute"))
        val external = externalPickerExpiryMessage("folder", false, true)
        assertTrue(external.contains("expired or was interrupted"))
        val notification = TelegramCloudUploadNotifications
            .permissionResultMessage(
                actualStatus = "Status.",
                permissionGranted = false,
                expired = true,
                screenOff = false,
                processDeath = false,
                timedOut = false
            )
        assertTrue(notification.contains("expired or was interrupted"))
        assertFalse(notification.contains("ten minutes"))
        // Proven timeout still says ten minutes.
        val proven = TelegramCloudUploadNotifications.permissionResultMessage(
            actualStatus = "Status.",
            permissionGranted = false,
            expired = true,
            screenOff = false,
            processDeath = false,
            timedOut = true
        )
        assertTrue(proven.contains("more than ten minutes"))
    }

    @Test
    fun pickerExpiryCauseRequiresProofForTimeout() {
        val now = 2_000_000L
        assertEquals(
            PickerExpiryCause.UNKNOWN,
            VaultSessionSecurityPolicy.pickerExpiryCause(
                false, false, 0L, now, evidenceKnown = true
            )
        )
        assertEquals(
            PickerExpiryCause.TIMEOUT,
            VaultSessionSecurityPolicy.pickerExpiryCause(
                false, false,
                now - VaultSessionSecurityPolicy.PICKER_TIMEOUT_MILLIS, now
            )
        )
        assertEquals(
            PickerExpiryCause.SCREEN_OFF,
            VaultSessionSecurityPolicy.pickerExpiryCause(
                false, true, 0L, now
            )
        )
    }

    @Test
    fun watchdogLocksOnlyWhenBothGenerationsKnownAndMatching() {
        assertTrue(
            VaultSessionSecurityPolicy.shouldWatchdogLockApp(3, 3, 7, 7)
        )
        assertFalse(
            VaultSessionSecurityPolicy.shouldWatchdogLockApp(3, 4, 7, 7)
        )
        assertFalse(
            VaultSessionSecurityPolicy.shouldWatchdogLockApp(3, 3, 7, 8)
        )
        assertFalse(
            VaultSessionSecurityPolicy.shouldWatchdogLockApp(
                VaultSessionSecurityPolicy.UNKNOWN_UNLOCK_GENERATION, 1, 7, 7
            )
        )
        assertFalse(
            VaultSessionSecurityPolicy.shouldWatchdogLockApp(
                3, 3,
                VaultSessionSecurityPolicy.UNKNOWN_UNLOCK_GENERATION, 1
            )
        )
    }

    @Test
    fun workerHeartbeatLeaseDurations() {
        assertEquals(15L * 60L * 1000L, TelegramCloudUploadWorker.LEASE_MILLIS)
        assertEquals(60_000L, TelegramCloudUploadWorker.HEARTBEAT_MILLIS)
        val worker = source("cloud/TelegramCloudUploadWorker.kt")
        assertTrue(worker.contains("heartbeat.cancel()"))
        assertTrue(worker.contains("verifyClaimedUploadInputs"))
    }

    @Test
    fun installedOrphanWordingIsTruthfulAboutEmptyFile() {
        val installed = source("InstalledAppBackupScreen.kt")
        assertTrue(installed.contains("empty or incomplete ZIP"))
        assertTrue(
            installed.contains(
                "No archive was confirmed saved; if a destination file " +
                    "was created, it may be empty."
            )
        )
        assertFalse(installed.contains("No archive was saved"))
        assertFalse(installed.contains("may contain an incomplete ZIP"))
    }

    @Test
    fun launchFailureAndCallbackOrderPersistBeforeClearInSource() {
        // Source-order guard: notice append precedes session commit in
        // the shared launch-failure helpers of Gallery and Vault.
        val gallery = source("DeviceGallery.kt")
        val helper = gallery.substringAfter("fun persistGalleryLaunchFailure")
        assertTrue(
            helper.indexOf("appendGalleryExpiredNoticeOnce") <
                helper.indexOf("commitSession()")
        )
        assertTrue(gallery.contains("fun peekGallerySystemDialog"))
        assertTrue(gallery.contains("fun commitGallerySystemDialog"))
        val main = source("MainActivity.kt")
        assertTrue(main.contains("fun peekExternalPickerExpiry"))
        assertTrue(main.contains("fun commitFinishExternalPicker"))
    }
}
