package com.habib.storage.cloud

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.app.PendingIntent
import com.habib.storage.MainActivity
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
    fun showQueued(context: Context, remainingFiles: Int = 1, totalBytes: Long? = null) {
        val details = buildString {
            totalBytes?.takeIf { it > 0L }?.let { append("Total ${formatBytes(it)}") }
            if (remainingFiles > 1) { if (isNotEmpty()) append(" · "); append("$remainingFiles files remaining") }
        }.takeIf { it.isNotBlank() }
        post(context, "Habib Storage · Telegram Cloud", "Waiting to upload · 0%", 0, true, details)
    }

    @SuppressLint("MissingPermission")
    fun showProgress(context: Context, message: String, progressPercent: Int, uploadedBytes: Long? = null, totalBytes: Long? = null, remainingFiles: Int = 1) {
        val details = buildString {
            if (uploadedBytes != null && totalBytes != null && totalBytes > 0L) append("${formatBytes(uploadedBytes.coerceIn(0L, totalBytes))} / ${formatBytes(totalBytes)}")
            if (remainingFiles > 1) { if (isNotEmpty()) append(" · "); append("$remainingFiles files remaining") }
        }.ifBlank { null }
        post(context, "Habib Storage · Telegram Cloud", message.take(180), progressPercent.coerceIn(0, 100), true, details)
    }

    @SuppressLint("MissingPermission")
    fun showComplete(context: Context, remainingFiles: Int = 0) {
        val details = if (remainingFiles > 0) "$remainingFiles files remaining" else "Telegram received the encrypted file. Cloud Gallery catalogue publication may still be pending."
        post(context, "Habib Storage · Telegram Cloud", "Upload complete · 100%", 100, remainingFiles > 0, details)
    }

    @SuppressLint("MissingPermission")
    fun showNeedsAttention(context: Context, reason: String) {
        post(context, "Upload needs attention", reason.take(240).ifBlank { "Open Upload Manager to review the upload." }, null, false, null)
    }

    @SuppressLint("MissingPermission")
    fun showResult(context: Context, title: String, message: String) {
        showNeedsAttention(context, message.ifBlank { title })
    }

    internal fun buildProgressNotification(context: Context, title: String, text: String, progress: Int?, ongoing: Boolean, subText: String? = null) =
        NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle(title)
            .setContentText(text.take(240))
            .setStyle(NotificationCompat.BigTextStyle().bigText(text.take(240)))
            .setSubText(subText)
            .setContentIntent(uploadManagerPendingIntent(context))
            .apply { if (progress != null) setProgress(100, progress.coerceIn(0, 100), false) }
            .setOngoing(ongoing)
            .setOnlyAlertOnce(ongoing)
            .setAutoCancel(!ongoing)
            .setSilent(!AppUserPreferences(context).areUploadNotificationAlertsEnabled())
            .setPriority(NotificationCompat.PRIORITY_DEFAULT).also { builder ->
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) builder.setSound(Settings.System.DEFAULT_NOTIFICATION_URI)
            }.build()

    private fun post(context: Context, title: String, text: String, progress: Int?, ongoing: Boolean, subText: String?) {
        ensureChannel(context)
        // Keep the runtime permission check in this method so Android Lint can
        // verify the guarded notify() call. A permission can be revoked at any time.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return
        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = context.getSystemService(NotificationManager::class.java).getNotificationChannel(CHANNEL_ID)
            if (channel == null || channel.importance == NotificationManager.IMPORTANCE_NONE) return
        }
        val notification = buildProgressNotification(context, title, text, progress, ongoing, subText)
        runCatching { NotificationManagerCompat.from(context).notify(NOTIFICATION_ID, notification) }
    }

    private fun uploadManagerPendingIntent(context: Context): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).apply {
            putExtra(MainActivity.EXTRA_OPEN_UPLOAD_MANAGER, true)
            addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        return PendingIntent.getActivity(context, NOTIFICATION_ID, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }

    private fun formatBytes(bytes: Long): String {
        val mb = bytes.toDouble() / (1024.0 * 1024.0)
        return if (mb >= 1.0) String.format(java.util.Locale.US, "%.1f MB", mb) else "${(bytes / 1024L).coerceAtLeast(1L)} KB"
    }

    internal const val NOTIFICATION_ID = 71001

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
