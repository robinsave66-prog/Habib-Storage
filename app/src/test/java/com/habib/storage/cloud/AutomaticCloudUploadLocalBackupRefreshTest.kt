package com.habib.storage.cloud

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AutomaticCloudUploadLocalBackupRefreshTest {
    @Test
    fun enqueuesLocalBackupAfterSuccessfulAutomaticUpload() {
        var enqueued = false
        val result = runAutomaticCloudUploadAndRefreshLocalBackup(
            upload = { "uploaded" },
            enqueueLocalBackup = { enqueued = true }
        )

        assertEquals("uploaded", result)
        assertTrue(enqueued)
    }

    @Test
    fun enqueuesLocalBackupEvenWhenAutomaticUploadThrowsAfterCatalogueChanges() {
        var enqueued = false
        try {
            runAutomaticCloudUploadAndRefreshLocalBackup(
                upload = { throw IllegalStateException("upload failed") },
                enqueueLocalBackup = { enqueued = true }
            )
        } catch (_: IllegalStateException) {
            // The upload failure remains visible to WorkManager; local refresh is independent.
        }

        assertTrue(enqueued)
    }
}
