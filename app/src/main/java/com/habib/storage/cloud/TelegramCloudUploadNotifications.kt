package com.habib.storage.cloud

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.provider.Settings
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.habib.storage.AppUserPreferences

/** Posts foreground upload progress and reports the actual Android notification state. */
internal object TelegramCloudUploadNotifications {
    const val CHANNEL_ID = "telegram_cloud_upload_alerts_v2"
    private const val MANUAL_NOTIFICATION_ID = 71001

    fun permissionStatus(context: Context): String {
        ensureChannel(context)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return "Notifications are not permitted. Allow them in Android Settings to see upload progress."
        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) return "Notifications are disabled for Habib Storage in Android Settings."
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = context.getSystemService(NotificationManager::class.java).getNotificationChannel(CHANNEL_ID)
            if (channel == null || channel.importance == NotificationManager.IMPORTANCE_NONE) return "Telegram upload notifications are disabled. Enable this notification channel in Android Settings."
            if (channel.sound == null) return "Telegram upload notification sound is disabled. Enable sound for this channel in Android Settings."
        }
        return "Upload progress notifications are enabled."
    }

    internal fun permissionResultMessage(
        actualStatus: String,
        permissionGranted: Boolean,
        expired: Boolean,
        screenOff: Boolean,
        processDeath: Boolean = false,
        timedOut: Boolean = false
    ): String {
        if (!expired) return actualStatus
        // True cause, in priority order: process death is never
        // misreported as screen-off or timeout.
        val cause = when {
            processDeath ->
                "The app was restarted while the permission dialog was open."
            screenOff ->
                "The phone screen was turned off while the permission dialog was open."
            timedOut ->
                "The permission dialog remained open for more than ten minutes."
            else ->
                "The permission dialog expired or was interrupted."
        }
        val outcome = if (permissionGranted) {
            "Android granted notification permission. The grant remains active; if you do not want notifications, turn them off in Android Settings."
        } else {
            "Android did not grant notification permission. You can change this later in Android Settings."
        }
        return "$cause $outcome $actualStatus"
    }

    @SuppressLint("MissingPermission")
    fun showProgress(context: Context, message: String) {
        ensureChannel(context)
        if (!canPost(context)) return
        val percent = Regex("(\\d{1,3})%").find(message)?.groupValues?.getOrNull(1)?.toIntOrNull()
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle("Habib Storage · Telegram Cloud")
            .setContentText(message.take(180))
            .setProgress(100, percent?.coerceIn(0, 100) ?: 0, percent == null)
            .setOngoing(true).setOnlyAlertOnce(true)
            .setSilent(!AppUserPreferences(context).areUploadNotificationAlertsEnabled())
            .setPriority(NotificationCompat.PRIORITY_DEFAULT).also { builder ->
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) builder.setSound(Settings.System.DEFAULT_NOTIFICATION_URI)
            }.build()
        runCatching { NotificationManagerCompat.from(context).notify(MANUAL_NOTIFICATION_ID, notification) }
    }

    @SuppressLint("MissingPermission")
    fun showResult(context: Context, title: String, message: String) {
        ensureChannel(context)
        if (!canPost(context)) return
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle(title).setContentText(message.take(180))
            .setOngoing(false).setAutoCancel(true)
            .setSilent(!AppUserPreferences(context).areUploadNotificationAlertsEnabled())
            .setPriority(NotificationCompat.PRIORITY_DEFAULT).also { builder ->
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) builder.setSound(Settings.System.DEFAULT_NOTIFICATION_URI)
            }.build()
        runCatching { NotificationManagerCompat.from(context).notify(MANUAL_NOTIFICATION_ID, notification) }
    }

    private fun canPost(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return false
        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = context.getSystemService(NotificationManager::class.java).getNotificationChannel(CHANNEL_ID)
            if (channel == null || channel.importance == NotificationManager.IMPORTANCE_NONE) return false
        }
        return true
    }

    internal fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = context.getSystemService(NotificationManager::class.java)
        if (manager.getNotificationChannel(CHANNEL_ID) == null) {
            manager.createNotificationChannel(NotificationChannel(CHANNEL_ID, "Telegram Cloud upload alerts", NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = "Sound and alerts for encrypted Telegram Cloud upload progress and results."
                setSound(
                    Settings.System.DEFAULT_NOTIFICATION_URI,
                    AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION).build()
                )
                enableVibration(true)
                setShowBadge(false)
            })
        }
    }
}
