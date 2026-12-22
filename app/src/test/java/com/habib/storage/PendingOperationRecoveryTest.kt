package com.habib.storage

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.habib.storage.vault.VaultImportPendingOperation
import com.habib.storage.vault.VaultImportPendingStore
import com.habib.storage.vault.VaultKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Step 2: pending operations survive process recreation (store recreation),
 * carry their execution phase, and can be found/cleared as orphans without
 * a stale token touching a newer operation.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PendingOperationRecoveryTest {
    private val context: Context
        get() = ApplicationProvider.getApplicationContext()

    private fun galleryOperation(
        operation: String = "folder",
        token: String = "gallery-token",
        action: String? = "Move",
        newName: String? = null
    ) = GalleryPendingOperation(
        operation = operation,
        token = token,
        startedAtElapsedRealtime = 50_000L,
        screenOffGeneration = 3,
        mediaUri = Uri.parse("content://media/external/images/media/42"),
        mediaId = 42L,
        mediaName = "photo.jpg",
        album = "Camera",
        sizeBytes = 1234L,
        dateAdded = 1_700_000_000L,
        isVideo = false,
        isAudio = false,
        isTrashed = false,
        durationMs = null,
        action = action,
        newName = newName
    )

    @Test
    fun galleryMovePhaseSurvivesRecreationThroughCopyDone() {
        val store = GalleryPendingOperationStore(context)
        store.save(galleryOperation())
        assertTrue(store.updatePhase(
            "folder", "gallery-token",
            GalleryPendingOperation.PHASE_EXECUTING,
            treeUri = "content://tree/destination"
        ))
        assertTrue(store.updatePhase(
            "folder", "gallery-token",
            GalleryPendingOperation.PHASE_COPY_DONE_AWAITING_REMOVAL,
            targetUri = "content://tree/destination/photo.jpg"
        ))

        // Simulated process death: a brand-new store reads the same record.
        val recreated = GalleryPendingOperationStore(context)
        val restored = recreated.readAny()
        assertEquals("folder", restored?.operation)
        assertEquals(
            GalleryPendingOperation.PHASE_COPY_DONE_AWAITING_REMOVAL,
            restored?.phase
        )
        assertEquals("content://tree/destination", restored?.treeUri)
        assertEquals("content://tree/destination/photo.jpg", restored?.targetUri)
        assertEquals("Move", restored?.action)
    }

    @Test
    fun galleryStaleTokenCannotUpdateOrClearNewerOperation() {
        val store = GalleryPendingOperationStore(context)
        store.save(galleryOperation(token = "current-token"))
        assertFalse(store.updatePhase(
            "folder", "stale-token", GalleryPendingOperation.PHASE_EXECUTING
        ))
        assertFalse(store.clear("folder", "stale-token"))
        assertEquals("current-token", store.readAny()?.token)
        assertEquals(
            GalleryPendingOperation.PHASE_AWAITING_CALLBACK,
            store.readAny()?.phase
        )
        assertTrue(store.clear("folder", "current-token"))
        assertNull(store.readAny())
    }

    @Test
    fun galleryRenameExecutingPhaseAndInvalidActionRejectedOnRead() {
        val store = GalleryPendingOperationStore(context)
        store.save(galleryOperation(
            operation = "rename", token = "rename-token",
            action = null, newName = "renamed.jpg"
        ))
        assertTrue(store.updatePhase(
            "rename", "rename-token", GalleryPendingOperation.PHASE_EXECUTING
        ))
        val restored = GalleryPendingOperationStore(context).readAny()
        assertEquals(GalleryPendingOperation.PHASE_EXECUTING, restored?.phase)
        assertEquals("renamed.jpg", restored?.newName)
        store.clear("rename", "rename-token")

        // A corrupt/legacy folder record with an unknown action must not
        // drive a copy; read rejects it and token-matched clear removes it.
        context.getSharedPreferences("device_gallery_pending_operation_v1", Context.MODE_PRIVATE)
            .edit()
            .putString(
                "pending_operation",
                """{"operation":"folder","token":"bad-token","startedAt":50000,""" +
                    """"screenOffGeneration":3,"mediaUri":"content://media/1","mediaId":1,""" +
                    """"mediaName":"a.jpg","album":"","sizeBytes":1,"dateAdded":1,""" +
                    """"isVideo":false,"isAudio":false,"isTrashed":false,"durationMs":null,""" +
                    """"action":"Foo","newName":null}"""
            )
            .commit()
        assertNull(store.read("folder", "bad-token"))
        assertTrue(store.clear("folder", "bad-token"))
    }

    @Test
    fun installedExportExecutingPhaseSurvivesRecreation() {
        val store = InstalledAppExportPendingStore(context)
        store.savePending(InstalledAppExportPendingOperation(
            token = "export-token",
            startedAtElapsedRealtime = 60_000L,
            screenOffGeneration = 4,
            selectedPackages = setOf("com.example.alpha")
        ))
        assertTrue(store.markExecuting("export-token", "content://docs/backup.zip"))
        assertFalse(store.markExecuting("stale-token", "content://docs/other.zip"))

        val restored = InstalledAppExportPendingStore(context).readAnyPending()
        assertEquals(
            InstalledAppExportPendingOperation.PHASE_EXECUTING, restored?.phase
        )
        assertEquals("content://docs/backup.zip", restored?.destinationUri)
        assertFalse(store.clearPending("stale-token"))
        assertTrue(store.clearPending("export-token"))
        assertNull(store.readAnyPending())
    }

    @Test
    fun vaultImportOrphanReadableAndStaleClearRejected() {
        val store = VaultImportPendingStore(context)
        store.save(VaultImportPendingOperation(
            operationToken = "import-op",
            startedAtElapsedRealtime = 70_000L,
            screenOffGeneration = 5,
            targetFolder = "Pictures",
            source = "documents",
            pickerToken = "picker-token",
            vaultKind = VaultKind.FAKE
        ))
        val restored = VaultImportPendingStore(context).readAny()
        assertEquals("Pictures", restored?.targetFolder)
        assertEquals(70_000L, restored?.startedAtElapsedRealtime)
        assertEquals(VaultKind.FAKE, restored?.vaultKind)
        assertFalse(store.clear("stale-op"))
        assertTrue(store.clear("import-op"))
        assertNull(store.readAny())
    }

    @Test
    fun corruptRecordsAreDetectedAndClearedInEveryStore() {
        // Unparseable JSON: readAny is null but the record is present, so
        // reconciliation must be able to report and clear it.
        context.getSharedPreferences("device_gallery_pending_operation_v1", Context.MODE_PRIVATE)
            .edit().putString("pending_operation", "{not json").commit()
        val gallery = GalleryPendingOperationStore(context)
        assertNull(gallery.readAny())
        assertTrue(gallery.hasCorruptRecord())
        assertTrue(gallery.clearCorruptRecord())
        assertFalse(gallery.hasCorruptRecord())

        context.getSharedPreferences("installed_app_export_pending_v1", Context.MODE_PRIVATE)
            .edit().putString("pending_export", "{not json").commit()
        val installed = InstalledAppExportPendingStore(context)
        assertNull(installed.readAnyPending())
        assertTrue(installed.hasCorruptRecord())
        assertTrue(installed.clearCorruptRecord())
        assertFalse(installed.hasCorruptRecord())

        context.getSharedPreferences("vault_import_pending_operation_v1", Context.MODE_PRIVATE)
            .edit().putString("pending_import", "{not json").commit()
        val vaultImport = VaultImportPendingStore(context)
        assertNull(vaultImport.readAny())
        assertTrue(vaultImport.hasCorruptRecord())
        assertTrue(vaultImport.clearCorruptRecord())
        assertFalse(vaultImport.hasCorruptRecord())

        context.getSharedPreferences("device_gallery_pending_consent_v1", Context.MODE_PRIVATE)
            .edit().putString("pending_consent", "{not json").commit()
        val consent = GalleryPendingConsentStore(context)
        assertNull(consent.read())
        assertTrue(consent.hasCorruptRecord())
        assertTrue(consent.clearCorruptRecord())
        assertFalse(consent.hasCorruptRecord())
    }

    @Test
    fun unknownPhaseIsCorruptNotAwaitingCallback() {
        context.getSharedPreferences("device_gallery_pending_operation_v1", Context.MODE_PRIVATE)
            .edit()
            .putString(
                "pending_operation",
                """{"operation":"folder","token":"phase-token","startedAt":50000,""" +
                    """"screenOffGeneration":3,"mediaUri":"content://media/1","mediaId":1,""" +
                    """"mediaName":"a.jpg","album":"","sizeBytes":1,"dateAdded":1,""" +
                    """"isVideo":false,"isAudio":false,"isTrashed":false,"durationMs":null,""" +
                    """"action":"Move","newName":null,"phase":"mystery"}"""
            )
            .commit()
        val store = GalleryPendingOperationStore(context)
        assertNull(store.readAny())
        assertTrue(store.hasCorruptRecord())
        assertTrue(store.clearCorruptRecord())
    }

    @Test
    fun corruptPermissionVaultKindFailsClosed() {
        // A Fake record with a corrupt kind must never be read as Original.
        context.getSharedPreferences("vault_pending_android_permission_v1", Context.MODE_PRIVATE)
            .edit()
            .putString(
                "pending",
                """{"operation":"copy","token":"perm-token","startedAt":50000,""" +
                    """"screenOffGeneration":3,"fileId":"f1","sourceUris":[],""" +
                    """"importedCount":0,"unsupportedCount":0,""" +
                    """"unlockGenerationAtStart":1,"vaultKind":"FAK"}"""
            )
            .commit()
        val store = VaultPendingPermissionStore(context)
        assertNull(store.read("copy", "perm-token"))
        assertNull(store.readAny())
        assertTrue(store.hasCorruptRecord())
        assertTrue(store.clearCorruptRecord())
        assertFalse(store.hasCorruptRecord())

        // A valid Fake record still reads back as Fake.
        store.save(VaultPendingPermissionResult(
            operation = "copy",
            token = "fake-token",
            startedAtElapsedRealtime = 50_000L,
            screenOffGeneration = 3,
            vaultKind = VaultKind.FAKE
        ))
        assertEquals(VaultKind.FAKE, store.readAny()?.vaultKind)
        assertTrue(store.clear("copy", "fake-token"))
    }
}
