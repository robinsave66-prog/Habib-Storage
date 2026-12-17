package com.habib.storage

import android.content.Context
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Keeps a small diagnostic log in app-private storage. It never records passwords,
 * file contents, Telegram message contents, or account identifiers.
 */
internal object CloudGalleryCrashLog {
    private const val LOG_FILE_NAME = "diagnostics.log"
    private const val MAX_LOG_BYTES = 512 * 1024L

    @Synchronized
    fun record(context: Context, label: String, failure: Throwable) {
        runCatching {
            val file = File(context.applicationContext.noBackupFilesDir, LOG_FILE_NAME)
            val trace = StringWriter().also { writer ->
                failure.printStackTrace(PrintWriter(writer))
            }.toString()
            val timestamp = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSZ", Locale.US).format(Date())
            val entry = "\n[$timestamp] $label\n$trace\n"
            if (file.exists() && file.length() > MAX_LOG_BYTES) {
                val previous = file.readText().takeLast((MAX_LOG_BYTES / 2).toInt())
                file.writeText(previous)
            }
            file.appendText(entry)
        }
    }

    fun install(context: Context) {
        val app = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        if (previous is RecordingExceptionHandler) return
        Thread.setDefaultUncaughtExceptionHandler(
            RecordingExceptionHandler(app, previous)
        )
    }

    private class RecordingExceptionHandler(
        private val context: Context,
        private val previous: Thread.UncaughtExceptionHandler?
    ) : Thread.UncaughtExceptionHandler {
        override fun uncaughtException(thread: Thread, error: Throwable) {
            record(context, "Uncaught application crash on thread ${thread.name}", error)
            previous?.uncaughtException(thread, error)
        }
    }
}
