package com.habib.storage.cloud

import android.app.NotificationManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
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
