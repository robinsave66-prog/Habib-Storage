package com.habib.storage.vault

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class LocalVaultBackupStatusTest {
    private val context: Application = ApplicationProvider.getApplicationContext()

    @Before
    fun clearStatus() {
        context.getSharedPreferences("local_vault_backup_status", 0)
            .edit()
            .clear()
            .commit()
    }

    @Test
    fun externalRestoreInvalidatesPreviouslyUpToDateBackupAndExplainsWhy() {
        val status = LocalVaultBackupStatus(context)
        status.markSuccess(generation = 7L, files = 3, copiedObjects = 0, copiedBytes = 0L)

        status.markAfterExternalRestore(
            wasConfigured = true,
            reason = "Restored from ZIP; reconnect a new backup folder."
        )

        assertEquals(LocalVaultBackupStatus.STATE_ERROR, status.state())
        assertEquals("Restored from ZIP; reconnect a new backup folder.", status.error())
    }

    @Test
    fun externalRestoreWithoutPreviousLocalBackupRemainsNotConfigured() {
        val status = LocalVaultBackupStatus(context)
        status.markSuccess(generation = 7L, files = 3, copiedObjects = 0, copiedBytes = 0L)

        status.markAfterExternalRestore(
            wasConfigured = false,
            reason = "This reason must not imply a configured backup."
        )

        assertEquals(LocalVaultBackupStatus.STATE_NOT_CONFIGURED, status.state())
        org.junit.Assert.assertNull(status.error())
    }
}
