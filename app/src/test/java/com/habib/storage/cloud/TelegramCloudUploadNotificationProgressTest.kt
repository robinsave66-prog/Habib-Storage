package com.habib.storage.cloud

import android.app.Notification
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class TelegramCloudUploadNotificationProgressTest {
    private val context: Context
        get() = ApplicationProvider.getApplicationContext()

    @Test
    fun queuedNotificationUsesZeroPercentAndSharedUploadManagerAction() {
        val notification = TelegramCloudUploadNotifications.buildProgressNotification(
            context = context,
            title = "Habib Storage · Telegram Cloud",
            text = "Waiting to upload · 0%",
            progress = 0,
            ongoing = true,
            subText = "Total 30.0 MB"
        )

        assertEquals("Waiting to upload · 0%", notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        assertEquals(0, notification.extras.getInt(Notification.EXTRA_PROGRESS))
        assertEquals(100, notification.extras.getInt(Notification.EXTRA_PROGRESS_MAX))
        assertNotNull(notification.contentIntent)
        assertTrue(notification.flags and Notification.FLAG_ONGOING_EVENT != 0)
    }

    @Test
    fun progressUsesNumericPercentEvenWhenMessageHasNoPercentText() {
        val notification = TelegramCloudUploadNotifications.buildProgressNotification(
            context = context,
            title = "Habib Storage · Telegram Cloud",
            text = "Uploading to Account 01",
            progress = 45,
            ongoing = true,
            subText = "12.0 MB / 30.0 MB · 2 files remaining"
        )

        assertEquals("Uploading to Account 01", notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        assertEquals(45, notification.extras.getInt(Notification.EXTRA_PROGRESS))
        assertEquals("12.0 MB / 30.0 MB · 2 files remaining", notification.extras.getCharSequence(Notification.EXTRA_SUB_TEXT).toString())
    }

    @Test
    fun completionUsesOneHundredPercentAndStopsOngoingState() {
        val notification = TelegramCloudUploadNotifications.buildProgressNotification(
            context = context,
            title = "Habib Storage · Telegram Cloud",
            text = "Upload complete · 100%",
            progress = 100,
            ongoing = false
        )

        assertEquals("Upload complete · 100%", notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        assertEquals(100, notification.extras.getInt(Notification.EXTRA_PROGRESS))
        assertTrue(notification.flags and Notification.FLAG_ONGOING_EVENT == 0)
    }

    @Test
    fun failedUploadShowsItsReasonWithoutAProgressBar() {
        val notification = TelegramCloudUploadNotifications.buildProgressNotification(
            context = context,
            title = "Upload needs attention",
            text = "Telegram account needs sign-in.",
            progress = null,
            ongoing = false
        )

        assertEquals("Telegram account needs sign-in.", notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        assertEquals(0, notification.extras.getInt(Notification.EXTRA_PROGRESS_MAX, 0))
        assertEquals(0, notification.extras.getInt(Notification.EXTRA_PROGRESS, 0))
        assertTrue(notification.flags and Notification.FLAG_ONGOING_EVENT == 0)
    }

    @Test
    fun queueAndWorkerShareTheSameStableNotificationId() {
        assertEquals(71001, TelegramCloudUploadNotifications.NOTIFICATION_ID)
    }
}
