package com.habib.storage

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.habib.storage.vault.VaultImportPendingOperation
import com.habib.storage.vault.VaultImportPendingStore
import com.habib.storage.vault.VaultKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Step 2 follow-up: launch guards never silently overwrite the single
 * pending slot, UNKNOWN provider state is reported truthfully, an
 * executing record is waited for / freed at lease expiry, and an
 * interrupted copy's destination is persisted for size verification.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class Step2GuardRecoveryTest {
    private val context: Context
        get() = ApplicationProvider.getApplicationContext()

    @Test
    fun galleryConsentLaunchGuardBlocksCorruptPendingAndOrphan() {
        assertEquals(
            GalleryConsentLaunchDecision.PROCEED,
            galleryConsentLaunchDecision(false, false, false)
        )
        assertEquals(
            GalleryConsentLaunchDecision.BLOCK_CORRUPT,
            galleryConsentLaunchDecision(true, false, false)
        )
        assertEquals(
            GalleryConsentLaunchDecision.BLOCK_CORRUPT,
            galleryConsentLaunchDecision(true, true, true)
        )
        assertEquals(
            GalleryConsentLaunchDecision.BLOCK_PENDING,
            galleryConsentLaunchDecision(false, true, true)
        )
        // Cross-kind orphan (e.g. vault_move left behind, trash starting)
        // is verified/reported first, never overwritten.
        assertEquals(
            GalleryConsentLaunchDecision.BLOCK_ORPHAN_REPORT,
            galleryConsentLaunchDecision(false, true, false)
        )
    }

    @Test
    fun vaultPermissionLaunchGuardReconcilesOrphanThenProceeds() {
        assertEquals(
            VaultPermissionLaunchDecision.PROCEED,
            vaultPermissionLaunchDecision(false, false, false)
        )
        assertEquals(
            VaultPermissionLaunchDecision.BLOCK_CORRUPT,
            vaultPermissionLaunchDecision(true, true, false)
        )
        assertEquals(
            VaultPermissionLaunchDecision.BLOCK_PENDING,
            vaultPermissionLaunchDecision(false, true, true)
        )
        assertEquals(
            VaultPermissionLaunchDecision.RECONCILE_ORPHAN_THEN_PROCEED,
            vaultPermissionLaunchDecision(false, true, false)
        )
    }

    @Test
    fun consentSaveBackstopRefusesToOverwriteAndClearReportsResult() {
        context.getSharedPreferences("device_gallery_pending_consent_v1", Context.MODE_PRIVATE)
            .edit().remove("pending_consent").commit()
        val store = GalleryPendingConsentStore(context)
        val uri = Uri.parse("content://media/external/images/media/42")
        store.save(listOf(uri), "vault_move", "vault-move-first")

        // A second, cross-kind save must fail closed, keeping the first.
        val overwrite = runCatching { store.save(listOf(uri), "trash", "trash-second") }
        assertTrue(overwrite.isFailure)
        assertEquals("vault_move", store.read()?.action)
        assertEquals("vault-move-first", store.read()?.token)

        assertFalse(store.clear("trash-second"))
        assertEquals("vault_move", store.read()?.action)
        assertTrue(store.clear("vault-move-first"))
        assertEquals(null, store.read())

        // Corrupt record also blocks the backstop until cleared/reported.
        context.getSharedPreferences("device_gallery_pending_consent_v1", Context.MODE_PRIVATE)
            .edit().putString("pending_consent", "{not json").commit()
        assertTrue(store.hasCorruptRecord())
        assertTrue(runCatching { store.save(listOf(uri), "trash", "trash-third") }.isFailure)
        assertTrue(store.clearCorruptRecord())
        store.save(listOf(uri), "trash", "trash-third")
        assertTrue(store.clear("trash-third"))
    }

    @Test
    fun corruptRecordNoteDistinguishesClearedFromCouldNotDiscard() {
        assertEquals(null, galleryCorruptRecordNote("Gallery operation", false, false))
        assertTrue(
            galleryCorruptRecordNote("Gallery operation", true, true)!!
                .contains("It was discarded. Gallery was refreshed.")
        )
        assertTrue(
            galleryCorruptRecordNote("Gallery operation", true, false)!!
                .contains("It could not be discarded. Restart the app, then try again.")
        )
    }

    @Test
    fun consentOutcomeMessageSplitsEveryStateAndNeverClaimsUnknown() {
        val states = listOf(
            GalleryConsentFileState.ACTIVE,
            GalleryConsentFileState.TRASHED,
            GalleryConsentFileState.MISSING,
            GalleryConsentFileState.UNKNOWN
        )
        val folderMove = galleryConsentOutcomeMessage("folder_move", states)
        // TRASHED + MISSING are both successful removal for folder_move.
        assertTrue(folderMove.contains("2 original file(s) confirmed removed"))
        assertTrue(folderMove.contains("1 still present outside Recycle Bin"))
        assertTrue(folderMove.contains("1 in Recycle Bin"))
        assertTrue(folderMove.contains("1 no longer exist"))
        assertTrue(folderMove.contains("1 could not be checked"))

        val permanent = galleryConsentOutcomeMessage("permanent", states)
        assertTrue(permanent.contains("1 file(s) confirmed permanently removed"))
        assertTrue(permanent.contains("not confirmed removed"))

        val vaultMove = galleryConsentOutcomeMessage(
            "vault_move",
            listOf(GalleryConsentFileState.UNKNOWN, GalleryConsentFileState.UNKNOWN)
        )
        assertTrue(vaultMove.contains("0 original file(s) confirmed removed"))
        assertTrue(vaultMove.contains("2 could not be checked"))
        assertFalse(vaultMove.contains("remain"))
    }

    @Test
    fun vaultSourceDeleteMessageSplitsTrashedFromMissing() {
        val message = vaultSourceDeleteOutcomeMessage(
            importedCount = 4,
            states = listOf(
                GalleryConsentFileState.ACTIVE,
                GalleryConsentFileState.TRASHED,
                GalleryConsentFileState.MISSING,
                GalleryConsentFileState.UNKNOWN
            ),
            unsupportedCount = 1,
            proofClearFailed = 1
        )
        assertTrue(message.contains("4 file(s) were encrypted in Vault"))
        assertTrue(message.contains("1 original media file(s) confirmed removed"))
        assertTrue(message.contains("1 remain in Gallery"))
        assertTrue(message.contains("1 are in Recycle Bin"))
        assertTrue(message.contains("1 could not be checked"))
        assertTrue(message.contains("1 source file(s) could not be safely matched"))
        assertTrue(message.contains("Gallery proof for 1 removed file(s) could not be cleared"))
    }

    @Test
    fun executingRecordIsWaitedForThenFreedAtLeaseExpiry() {
        assertEquals(
            GalleryExecutingEntryDecision.WAIT_FOR_TOKEN,
            galleryExecutingEntryDecision(
                GalleryPendingOperation.PHASE_EXECUTING,
                tokenActive = true, slotCurrent = false, expired = false
            )
        )
        // Lease expiry under a live writer never frees the record:
        // it is waited for (and reported), not reconciled away.
        assertEquals(
            GalleryExecutingEntryDecision.WAIT_FOR_TOKEN,
            galleryExecutingEntryDecision(
                GalleryPendingOperation.PHASE_EXECUTING,
                tokenActive = true, slotCurrent = false, expired = true
            )
        )
        assertEquals(
            GalleryExecutingEntryDecision.RECONCILE,
            galleryExecutingEntryDecision(
                GalleryPendingOperation.PHASE_EXECUTING,
                tokenActive = false, slotCurrent = false, expired = false
            )
        )
        assertEquals(
            GalleryExecutingEntryDecision.SKIP_LIVE_PICKER,
            galleryExecutingEntryDecision(
                GalleryPendingOperation.PHASE_AWAITING_CALLBACK,
                tokenActive = false, slotCurrent = true, expired = false
            )
        )
        assertEquals(
            GalleryExecutingEntryDecision.RECONCILE,
            galleryExecutingEntryDecision(
                GalleryPendingOperation.PHASE_COPY_DONE_AWAITING_REMOVAL,
                tokenActive = true, slotCurrent = false, expired = false
            )
        )
    }

    @Test
    fun copyTargetOutcomeAndTargetUriPersistWhileExecuting() {
        assertEquals(
            GalleryCopyTargetOutcome.COMPLETE, galleryCopyTargetOutcome(100L, 100L)
        )
        assertEquals(
            GalleryCopyTargetOutcome.PARTIAL, galleryCopyTargetOutcome(100L, 40L)
        )
        assertEquals(
            GalleryCopyTargetOutcome.UNKNOWN, galleryCopyTargetOutcome(100L, null)
        )
        assertEquals(
            GalleryCopyTargetOutcome.UNKNOWN, galleryCopyTargetOutcome(0L, 100L)
        )
        // Zero-size / oversized / negative targets are never deleted.
        assertEquals(
            GalleryCopyTargetOutcome.UNKNOWN, galleryCopyTargetOutcome(100L, 0L)
        )
        assertEquals(
            GalleryCopyTargetOutcome.UNKNOWN, galleryCopyTargetOutcome(0L, 0L)
        )
        assertEquals(
            GalleryCopyTargetOutcome.OVERSIZED, galleryCopyTargetOutcome(100L, 140L)
        )
        assertEquals(
            GalleryCopyTargetOutcome.UNKNOWN, galleryCopyTargetOutcome(100L, -1L)
        )

        val store = GalleryPendingOperationStore(context)
        store.save(
            GalleryPendingOperation(
                operation = "folder",
                token = "copy-target-token",
                startedAtElapsedRealtime = 50_000L,
                screenOffGeneration = 1,
                mediaUri = Uri.parse("content://media/external/images/media/42"),
                mediaId = 42L,
                mediaName = "photo.jpg",
                album = "Camera",
                sizeBytes = 100L,
                dateAdded = 1L,
                isVideo = false,
                isAudio = false,
                isTrashed = false,
                durationMs = null,
                action = "Move"
            )
        )
        // Destination persisted immediately after creation, still executing.
        assertTrue(
            store.updatePhase(
                "folder", "copy-target-token",
                GalleryPendingOperation.PHASE_EXECUTING,
                targetUri = "content://tree/destination/photo.jpg"
            )
        )
        val restored = GalleryPendingOperationStore(context).readAny()
        assertEquals(GalleryPendingOperation.PHASE_EXECUTING, restored?.phase)
        assertEquals("content://tree/destination/photo.jpg", restored?.targetUri)
        val executingStartedAt = restored!!.executingStartedAtElapsedRealtime
        assertTrue(executingStartedAt > 0L)
        // A later executing update must not extend the lease.
        assertTrue(
            store.updatePhase(
                "folder", "copy-target-token",
                GalleryPendingOperation.PHASE_EXECUTING,
                targetUri = "content://tree/destination/photo.jpg"
            )
        )
        assertEquals(
            executingStartedAt,
            store.readAny()?.executingStartedAtElapsedRealtime
        )
        assertTrue(store.clear("folder", "copy-target-token"))
    }

    @Test
    fun appendNoticeJoinsWithoutDuplicatingAndUnlockMessageSurvives() {
        val store = VaultPendingUnlockNoticeStore(context)
        store.clear(VaultKind.ORIGINAL)
        store.clear(VaultKind.FAKE)
        assertTrue(store.appendNotice("First notice.", VaultKind.ORIGINAL))
        assertTrue(store.appendNotice("Second notice.", VaultKind.ORIGINAL))
        assertTrue(store.appendNotice("First notice.", VaultKind.ORIGINAL))
        assertEquals(
            "First notice. Second notice.", store.read(VaultKind.ORIGINAL)
        )
        assertEquals(null, store.read(VaultKind.FAKE))
        assertFalse(store.appendNotice("  ", VaultKind.ORIGINAL))

        assertEquals(
            "Saved notice. Vault unlocked.",
            joinVaultUnlockMessage("Saved notice.", "Vault unlocked.")
        )
        assertEquals(
            "Vault recovery completed.",
            joinVaultUnlockMessage(null, "Vault recovery completed.")
        )
        assertTrue(store.clear(VaultKind.ORIGINAL))
    }

    @Test
    fun folderMoveConfirmedByTrashedOrMissingButTrashOnlyByTrashed() {
        assertEquals(
            true,
            galleryConsentActionConfirmed("folder_move", GalleryConsentFileState.TRASHED)
        )
        assertEquals(
            true,
            galleryConsentActionConfirmed("folder_move", GalleryConsentFileState.MISSING)
        )
        assertEquals(
            false,
            galleryConsentActionConfirmed("folder_move", GalleryConsentFileState.ACTIVE)
        )
        assertEquals(
            false,
            galleryConsentActionConfirmed("folder_move", GalleryConsentFileState.UNKNOWN)
        )
        assertEquals(
            true,
            galleryConsentActionConfirmed("trash", GalleryConsentFileState.TRASHED)
        )
        assertEquals(
            false,
            galleryConsentActionConfirmed("trash", GalleryConsentFileState.MISSING)
        )
    }

    @Test
    fun executingLeaseMeasuredFromExecutionStartNotPickerStart() {
        val minute = 60_000L
        // Picker opened 30 minutes ago, execution started 1 minute ago.
        assertFalse(
            galleryExecutingLeaseExpired(
                executingStartedAtElapsedRealtime = 30 * minute,
                pickerStartedAtElapsedRealtime = 1 * minute,
                nowElapsedRealtime = 31 * minute
            )
        )
        assertTrue(
            galleryExecutingLeaseExpired(
                executingStartedAtElapsedRealtime = 1 * minute,
                pickerStartedAtElapsedRealtime = 1 * minute,
                nowElapsedRealtime = 31 * minute
            )
        )
        // Legacy record without execution timestamp falls back to picker.
        assertTrue(
            galleryExecutingLeaseExpired(
                executingStartedAtElapsedRealtime = 0L,
                pickerStartedAtElapsedRealtime = 1 * minute,
                nowElapsedRealtime = 31 * minute
            )
        )
    }

    @Test
    fun pendingStoreBackstopsRefuseDifferentTokenOverwrite() {
        val galleryStore = GalleryPendingOperationStore(context)
        galleryStore.readAny()?.let { galleryStore.clear(it.operation, it.token) }
        galleryStore.clearCorruptRecord()
        fun galleryOperation(token: String) = GalleryPendingOperation(
            operation = "folder",
            token = token,
            startedAtElapsedRealtime = 50_000L,
            screenOffGeneration = 1,
            mediaUri = Uri.parse("content://media/external/images/media/42"),
            mediaId = 42L,
            mediaName = "photo.jpg",
            album = "Camera",
            sizeBytes = 100L,
            dateAdded = 1L,
            isVideo = false,
            isAudio = false,
            isTrashed = false,
            durationMs = null,
            action = "Copy"
        )
        galleryStore.save(galleryOperation("gallery-first"))
        // Same token may be re-saved (phase updates); different may not.
        galleryStore.save(galleryOperation("gallery-first"))
        assertTrue(
            runCatching { galleryStore.save(galleryOperation("gallery-second")) }
                .isFailure
        )
        assertEquals("gallery-first", galleryStore.readAny()?.token)
        assertTrue(galleryStore.clear("folder", "gallery-first"))

        val permissionStore = VaultPendingPermissionStore(context)
        permissionStore.readAny()?.let {
            permissionStore.clear(it.operation, it.token)
        }
        permissionStore.clearCorruptRecord()
        fun permission(token: String) = VaultPendingPermissionResult(
            operation = "copy",
            token = token,
            startedAtElapsedRealtime = 50_000L,
            screenOffGeneration = 1
        )
        permissionStore.save(permission("permission-first"))
        assertTrue(
            runCatching { permissionStore.save(permission("permission-second")) }
                .isFailure
        )
        assertEquals("permission-first", permissionStore.readAny()?.token)
        // Reported marking persists and survives re-read.
        assertFalse(permissionStore.readAny()!!.reported)
        assertTrue(permissionStore.markReported("copy", "permission-first"))
        assertTrue(
            VaultPendingPermissionStore(context).readAny()!!.reported
        )
        assertTrue(permissionStore.clear("copy", "permission-first"))

        val importStore = VaultImportPendingStore(context)
        importStore.readAny()?.let { importStore.clear(it.operationToken) }
        importStore.clearCorruptRecord()
        fun importOperation(token: String) = VaultImportPendingOperation(
            operationToken = token,
            startedAtElapsedRealtime = 50_000L,
            screenOffGeneration = 1,
            targetFolder = "Files",
            source = "gallery"
        )
        importStore.save(importOperation("import-first"))
        importStore.save(importOperation("import-first"))
        assertTrue(
            runCatching { importStore.save(importOperation("import-second")) }
                .isFailure
        )
        assertEquals("import-first", importStore.readAny()?.operationToken)
        assertTrue(importStore.clear("import-first"))
    }

    @Test
    fun appendNoticeDedupIsBoundaryBasedNotSubstring() {
        val store = VaultPendingUnlockNoticeStore(context)
        store.clear(VaultKind.ORIGINAL)
        assertTrue(
            store.appendNotice(
                "The copy could not be verified and was kept.",
                VaultKind.ORIGINAL
            )
        )
        // Substring of a longer sentence is not a duplicate.
        assertTrue(store.appendNotice("could not be verified", VaultKind.ORIGINAL))
        assertEquals(
            "The copy could not be verified and was kept. could not be verified",
            store.read(VaultKind.ORIGINAL)
        )
        // Exact segment duplicate is dropped.
        assertTrue(store.appendNotice("could not be verified", VaultKind.ORIGINAL))
        assertEquals(
            "The copy could not be verified and was kept. could not be verified",
            store.read(VaultKind.ORIGINAL)
        )
        // Removing a shown segment leaves the rest for the next unlock.
        assertTrue(
            store.removeNotice(
                "The copy could not be verified and was kept.",
                VaultKind.ORIGINAL
            )
        )
        assertEquals("could not be verified", store.read(VaultKind.ORIGINAL))
        assertFalse(store.removeNotice("not present", VaultKind.ORIGINAL))
        assertTrue(store.clear(VaultKind.ORIGINAL))
    }
}
