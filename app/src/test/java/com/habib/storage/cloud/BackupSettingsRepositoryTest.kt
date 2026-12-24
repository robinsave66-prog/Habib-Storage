package com.habib.storage.cloud

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class BackupSettingsRepositoryTest {
    private val context: Context
        get() = ApplicationProvider.getApplicationContext()

    @Before
    fun clearPreferences() {
        context.getSharedPreferences("backup_execution_settings", Context.MODE_PRIVATE)
            .edit().clear().commit()
    }

    @Test
    fun persistsAllBackupExecutionPreferences() {
        val expected = BackupSettings(
            mode = BackupSettings.MODE_AUTOMATIC_ONLY,
            wifiEnabled = false,
            chargingRequired = true,
            mobileDataEnabled = true
        )

        BackupSettingsRepository(context).saveSettings(expected)

        assertEquals(expected, BackupSettingsRepository(context).getSettings())
    }

    @Test
    fun returnsDocumentedDefaultsBeforeAnySave() {
        assertEquals(BackupSettings(), BackupSettingsRepository(context).getSettings())
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsUnsupportedBackupMode() {
        BackupSettings(mode = "Unknown Mode")
    }
}
