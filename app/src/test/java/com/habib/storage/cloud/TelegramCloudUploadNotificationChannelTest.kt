package com.habib.storage.cloud

import android.app.NotificationManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class TelegramCloudUploadNotificationChannelTest {
    @Test
    fun uploadNotificationChannelHasSoundAndDefaultImportance() {
        val context = ApplicationProvider.getApplicationContext<Context>()

        TelegramCloudUploadNotifications.ensureChannel(context)

        val manager = context.getSystemService(NotificationManager::class.java)
        val channel = manager.getNotificationChannel(TelegramCloudUploadNotifications.CHANNEL_ID)
        assertNotNull(channel)
        assertEquals(NotificationManager.IMPORTANCE_DEFAULT, channel!!.importance)
        assertNotNull(channel.sound)
    }
}

    @Test
    fun lateNotificationPermissionResultReportsAndroidGrantInsteadOfPretendingToRejectIt() {
        val granted = TelegramCloudUploadNotifications.permissionResultMessage(
            actualStatus = "Upload progress notifications are enabled.",
            permissionGranted = true,
            expired = true,
            screenOff = false
        )
        assertTrue(granted.contains("Android granted notification permission"))
        assertTrue(granted.contains("turn them off in Android Settings"))
        assertFalse(granted.contains("not accepted"))

        val denied = TelegramCloudUploadNotifications.permissionResultMessage(
            actualStatus = "Notifications are not permitted.",
            permissionGranted = false,
            expired = true,
            screenOff = true
        )
        assertTrue(denied.contains("screen was turned off"))
        assertTrue(denied.contains("Android did not grant notification permission"))
    }
