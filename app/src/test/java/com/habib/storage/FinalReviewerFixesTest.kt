package com.habib.storage

import android.content.Context
import androidx.test.core.app.ApplicationProvider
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
 * Final reviewer fixes, exercised through the production notice
 * stores/helpers (not source strings alone): finalSaved=false
 * warning persistence, Telegram restore wording/duplicate,
 * token-null stale reports, already-reported launch outcomes,
 * corrupt unknown-tail cleanup, and partial shown lifecycle.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class FinalReviewerFixesTest {

    private val context: Context
        get() = ApplicationProvider.getApplicationContext()

    private fun freshStore(key: String): PendingExpiredNoticeStore {
        val store = PendingExpiredNoticeStore(context)
        store.clear(key)
        store.acknowledgeShown(key)
        return store
    }

    // ---- finalSaved=false: warning segment persists beside the base ----

    @Test
    fun corruptFinalUnsavedWarningShowsWithBaseAfterUnlock() {
        val store = freshStore("test-final-unsaved")
        val key = "test-final-unsaved"
        val base = "A previous Vault import could not be verified. " +
            "Check Vault before retrying."
        // Production sequence when replaceCorruptNotice fails: base
        // was appended before clear, warning appended beside it, and
        // while App-locked nothing is consumed.
        assertTrue(store.appendNotice(key, base))
        assertTrue(store.appendNotice(key, CORRUPT_FINAL_UNSAVED_WARNING))
        // Entry after unlock: base + warning together, exactly once.
        assertEquals(
            "$base $CORRUPT_FINAL_UNSAVED_WARNING",
            store.consumeNoticeForDisplay(key)
        )
        assertEquals(
            "$base $CORRUPT_FINAL_UNSAVED_WARNING",
            store.shownUnacknowledged(key)
        )
        // Lock/disposal re-append keeps both, no duplication.
        assertTrue(store.reappendShown(key))
        assertEquals(
            "$base $CORRUPT_FINAL_UNSAVED_WARNING", store.read(key)
        )
    }

    // ---- Telegram restore: no duplicate warning, truthful wording ----

    @Test
    fun telegramRestoreWarningInsideConsumedNoticeIsNotDuplicated() {
        val warning = "Telegram Vault recovery completed. " +
            "The encrypted catalogue was restored."
        val consumed = "Earlier outcome. $warning"
        val joined = joinVaultUnlockMessage(consumed, warning)
        assertEquals(consumed, joined)
        assertEquals(1, joined.split("Telegram Vault recovery completed").size - 1)
        // A distinct unlock message still joins whole.
        assertEquals(
            "Earlier outcome. Vault unlocked.",
            joinVaultUnlockMessage("Earlier outcome.", "Vault unlocked.")
        )
    }

    @Test
    fun telegramManifestRestoredFailureWordingIsTruthful() {
        val afterManifest = telegramRestoreFailureMessage(
            manifestRestored = true, failureMessage = "catalogue locked"
        )
        assertTrue(afterManifest.contains("restored the encrypted catalogue"))
        assertTrue(afterManifest.contains("could not be opened"))
        assertFalse(afterManifest.contains("not overwritten"))
        assertFalse(afterManifest.contains("recovery failed"))

        val beforeManifest = telegramRestoreFailureMessage(
            manifestRestored = false, failureMessage = null
        )
        assertTrue(beforeManifest.contains("not overwritten"))
    }

    // ---- Token-null stale report: content tombstone ----

    @Test
    fun tokenNullReportCannotResurrectAfterConsume() {
        val store = freshStore("test-token-null")
        val key = "test-token-null"
        val report = "An expired result was discarded. No files were changed."
        assertFalse(store.hasReportedNotice(key, null, report))
        assertTrue(store.appendNoticeOnce(key, null, report))
        assertTrue(store.hasReportedNotice(key, null, report))
        // Shown and acknowledged.
        assertEquals(report, store.consumeNoticeForDisplay(key))
        assertTrue(store.acknowledgeShown(key))
        // Stale token-less retry: saved, but never re-appended/shown.
        assertTrue(store.appendNoticeOnce(key, null, report))
        assertEquals(null, store.read(key))
        assertEquals(null, store.consumeNoticeForDisplay(key))
        // A different token-less report still reports.
        assertTrue(store.appendNoticeOnce(key, null, "A different outcome."))
        assertEquals("A different outcome.", store.read(key))
    }

    @Test
    fun vaultTokenNullReportCannotResurrectAfterConsume() {
        val store = VaultPendingUnlockNoticeStore(context)
        store.clear(VaultKind.FAKE)
        store.acknowledgeShown(VaultKind.FAKE)
        val report = "A previous Vault picker outcome was discarded."
        assertTrue(store.appendNoticeOnce(report, VaultKind.FAKE, null))
        assertTrue(store.hasReportedNotice(report, VaultKind.FAKE, null))
        assertEquals(report, store.consumeNoticeForDisplay(VaultKind.FAKE))
        assertTrue(store.acknowledgeShown(VaultKind.FAKE))
        assertTrue(store.appendNoticeOnce(report, VaultKind.FAKE, null))
        assertEquals(null, store.read(VaultKind.FAKE))
    }

    @Test
    fun evidenceLostImportTokenIsEpisodeStableWithoutCurrentTime() {
        val first = evidenceLostImportToken(
            operationToken = null, targetFolder = "Files",
            selectionUris = listOf("content://a/1", "content://a/2")
        )
        // Same episode retried later: identical token.
        assertEquals(
            first,
            evidenceLostImportToken(
                null, "Files", listOf("content://a/1", "content://a/2")
            )
        )
        // Different selection/folder/record: different episode.
        assertFalse(
            first == evidenceLostImportToken(
                null, "Files", listOf("content://a/3")
            )
        )
        assertFalse(
            first == evidenceLostImportToken(
                "record-1", "Files", listOf("content://a/1", "content://a/2")
            )
        )
    }

    // ---- Already-reported Installed/Gallery launch: same tombstone ----

    @Test
    fun launchFailureAndOrphanReconcileShareOneTombstone() {
        val store = freshStore("test-launch-tombstone")
        val key = "test-launch-tombstone"
        val token = "launch-record-token"
        val launchReport = "Could not open the picker: unavailable."
        // Launch failure records the record token itself (no :launch
        // suffix), so the already check and orphan reconcile agree.
        assertFalse(store.hasReportedNotice(key, token, launchReport))
        assertTrue(store.appendNoticeOnce(key, token, launchReport))
        assertTrue(store.hasReportedToken(key, token))
        assertTrue(store.hasReportedNotice(key, token, launchReport))
        // Orphan reconcile with regenerated text cannot duplicate.
        assertTrue(
            store.appendNoticeOnce(key, token, "A previous export was interrupted.")
        )
        assertEquals(launchReport, store.read(key))
    }

    @Test
    fun launchPathsUseRecordTokenNotLaunchSuffixInSource() {
        fun source(name: String): String {
            val root = generateSequence(File(System.getProperty("user.dir"))) {
                it.parentFile
            }.map { File(it, "app/src/main/java/com/habib/storage") }
                .firstOrNull { it.isDirectory }
                ?: File("src/main/java/com/habib/storage")
            return File(root, name).readText()
        }
        // Gallery + Installed launch failures share the record token.
        assertFalse(source("DeviceGallery.kt").contains("\":launch\""))
        assertFalse(
            source("InstalledAppBackupScreen.kt").contains("\":launch\"")
        )
        // Already-reported checks on the Installed cancel/unavailable/
        // mark-executing/launch paths and the Gallery mismatch path.
        val installed = source("InstalledAppBackupScreen.kt")
        assertTrue(installed.split("hasReportedNotice(").size - 1 >= 5)
        assertTrue(
            source("DeviceGallery.kt").contains("mismatchAlready")
        )
    }

    // ---- Corrupt shown cleanup: unknown tail cannot resurrect ----

    @Test
    fun corruptShownUnknownTailIsRemovedLabelScoped() {
        val store = freshStore("test-corrupt-unknown-tail")
        val key = "test-corrupt-unknown-tail"
        val base = "A previous Vault import could not be verified. " +
            "Check Vault before retrying."
        // Older/unknown tail wording in the shown slot, plus another
        // label's segment that must survive.
        val other = "A previous Vault permission operation could not be " +
            "verified. Check Vault before retrying. It was discarded."
        val shownOld = "$other $base It has been removed. Please try again."
        assertTrue(store.markShownUnacknowledged(key, shownOld))
        val newFinal = "$base It could not be discarded. " +
            "Restart the app, then try again."
        assertTrue(store.appendNotice(key, base))
        assertTrue(
            store.replaceCorruptNotice(key, "Vault import", base, newFinal)
        )
        // Shown keeps only the other label; re-append cannot bring
        // the unknown tail back beside the new final report.
        assertEquals(other, store.shownUnacknowledged(key))
        assertTrue(store.reappendShown(key))
        val saved = store.read(key)!!
        // Sentence-level dedup stores the shared "Check Vault before
        // retrying." sentence once (inside newFinal), so the other
        // label survives as its two unique sentences beside newFinal
        // rather than as one contiguous copy of `other`.
        assertEquals(
            "$newFinal A previous Vault permission operation could " +
                "not be verified. It was discarded.",
            saved
        )
        assertFalse(saved.contains("It has been removed"))
        assertFalse(saved.contains("Please try again"))
    }

    // ---- Shown lifecycle: partial display-removal remainder durable ----

    @Test
    fun partialDisplayRemovalKeepsWholeNoticeDurable() {
        val store = freshStore("test-partial-display")
        val key = "test-partial-display"
        assertTrue(store.appendNotice(key, "First part."))
        // Caller displayed the whole notice; only part was in saved.
        assertTrue(
            store.removeNoticeForDisplay(key, "First part. Second part.")
        )
        assertEquals(null, store.read(key))
        assertEquals(
            "First part. Second part.", store.shownUnacknowledged(key)
        )
        // Lock/disposal re-append restores the whole displayed notice.
        assertTrue(store.reappendShown(key))
        assertEquals("First part. Second part.", store.read(key))
    }

    // ---- replaceNoticeSegmentOnce already: final tail never alone ----

    @Test
    fun replaceOnceAlreadyReportedKeepsFinalWhole() {
        val store = freshStore("test-replace-once-already")
        val key = "test-replace-once-already"
        val interim = "A previous outcome is being verified."
        val final = "$interim It was discarded."
        assertTrue(
            store.replaceNoticeSegmentOnce(key, "token-1", interim, final)
        )
        assertEquals(final, store.read(key))
        // Already-reported retry must not strip the interim prefix
        // and leave the tail alone, in saved or shown.
        assertTrue(store.markShownUnacknowledged(key, final))
        assertTrue(
            store.replaceNoticeSegmentOnce(key, "token-1", interim, final)
        )
        assertEquals(final, store.read(key))
        assertEquals(final, store.shownUnacknowledged(key))
    }
}
