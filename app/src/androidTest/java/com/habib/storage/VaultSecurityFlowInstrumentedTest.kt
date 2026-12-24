package com.habib.storage

import android.net.Uri
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.habib.storage.cloud.TelegramCloudUploadJob
import com.habib.storage.cloud.TelegramCloudUploadQueueStore
import com.habib.storage.cloud.TelegramCloudUploadJobState
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** Device-side integration checks using Android SharedPreferences and Uri implementations. */
@RunWith(AndroidJUnit4::class)
class VaultSecurityFlowInstrumentedTest {
    private val context: Context
        get() = ApplicationProvider.getApplicationContext()

    @Test
    fun screenOffGenerationSurvivesRecreationAndPickerLaunchFailureCleansUp() {
        val generation = VaultScreenOffGenerationStore(context)
        val first = generation.incrementAndGet(generation.read())
        val second = VaultScreenOffGenerationStore(context).incrementAndGet(first)
        assertTrue(second > first)

        var beginCount = 0
        var finishCount = 0
        val failure = launchExternalPickerWithCleanup(
            begin = { beginCount++ },
            launch = { throw IllegalStateException("picker launch failed") },
            finish = { finishCount++ }
        )
        assertEquals(1, beginCount)
        assertEquals(1, finishCount)
        assertTrue(failure is IllegalStateException)
    }

    @Test
    fun vaultPermissionCallbackRequiresExactOperationAndTokenAfterRecreation() {
        val store = VaultPendingPermissionStore(context)
        val pending = VaultPendingPermissionResult(
            operation = "source_delete",
            token = "device-source-delete-token",
            startedAtElapsedRealtime = android.os.SystemClock.elapsedRealtime().coerceAtLeast(1L),
            screenOffGeneration = VaultScreenOffGenerationStore(context).read(),
            sourceUris = listOf(
                Uri.parse("content://media/external/images/media/101"),
                Uri.parse("content://media/external/video/media/202")
            ),
            importedCount = 2,
            unsupportedCount = 1
        )
        store.save(pending)
        val recreated = VaultPendingPermissionStore(context)
        assertNull(recreated.read("source_delete", null))
        assertNull(recreated.read("move", pending.token))
        assertNull(recreated.read("source_delete", "stale-token"))
        assertEquals(pending, recreated.read("source_delete", pending.token))
        assertFalse(recreated.clear("source_delete", "stale-token"))
        assertTrue(recreated.clear("source_delete", pending.token))
    }

    @Test
    fun galleryAndInstalledAppCallbacksCannotConsumeReplacementOperation() {
        val gallery = GalleryPendingOperationStore(context)
        val pending = GalleryPendingOperation(
            operation = "rename",
            token = "old-rename-token",
            startedAtElapsedRealtime = android.os.SystemClock.elapsedRealtime().coerceAtLeast(1L),
            screenOffGeneration = VaultScreenOffGenerationStore(context).read(),
            mediaUri = Uri.parse("content://media/external/images/media/303"),
            mediaId = 303L,
            mediaName = "before.jpg",
            album = "Camera",
            sizeBytes = 100L,
            dateAdded = 10L,
            isVideo = false,
            isAudio = false,
            isTrashed = false,
            durationMs = null,
            newName = "after.jpg"
        )
        gallery.save(pending)
        val replacement = pending.copy(token = "new-rename-token", newName = "final.jpg")
        gallery.save(replacement)
        assertNull(gallery.read("rename", pending.token))
        assertEquals(replacement, gallery.read("rename", replacement.token))
        assertFalse(gallery.clear("rename", pending.token))

        val apps = InstalledAppExportPendingStore(context)
        val selected = setOf("com.example.alpha", "com.example.beta")
        apps.savePending(InstalledAppExportPendingOperation(
            token = "installed-export-token",
            startedAtElapsedRealtime = android.os.SystemClock.elapsedRealtime().coerceAtLeast(1L),
            screenOffGeneration = VaultScreenOffGenerationStore(context).read(),
            selectedPackages = selected
        ))
        val recreated = InstalledAppExportPendingStore(context)
        assertNull(recreated.readPending("stale-installed-export"))
        assertEquals(selected, recreated.readPending("installed-export-token")?.selectedPackages)
        assertTrue(recreated.clearPending("installed-export-token"))
    }

    @Test
    fun queueStateSurvivesDeviceStoreRecreationWithoutInventingPublisherLease() {
        val stagingDir = File(context.filesDir, "telegram_cloud_upload_staging").apply { mkdirs() }
        val staged = File(stagingDir, "device-flow-" + System.nanoTime() + ".hsv").apply {
            writeBytes(byteArrayOf(1, 2, 3, 4))
        }
        val job = TelegramCloudUploadJob(
            accountId = "instrumented-account",
            channelId = 123L,
            opaqueFileName = "0123456789abcdef0123456789abcdef.hsv",
            stagingPath = staged.absolutePath,
            expectedSizeBytes = staged.length()
        )
        TelegramCloudUploadQueueStore(context).save(job)
        val restored = TelegramCloudUploadQueueStore(context).get(job.jobId)
        assertEquals(job.jobId, restored?.jobId)
        assertNull(restored?.leaseOwner)
        assertNull(restored?.leaseExpiresAtEpochMillis)
        staged.delete()
    }
}
