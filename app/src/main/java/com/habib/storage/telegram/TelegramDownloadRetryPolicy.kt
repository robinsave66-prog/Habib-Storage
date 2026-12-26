package com.habib.storage.telegram

import com.habib.storage.cloud.isTelegramCloudStorageFull
import java.io.IOException

/**
 * Bounded retry policy for transient Telegram download failures.
 * TDLib owns partial-file state; retries re-request the same remote file ID.
 */
object TelegramDownloadRetryPolicy {
    const val MAX_ATTEMPTS = 3

    fun shouldRetry(attempt: Int, failure: Exception): Boolean {
        if (attempt >= MAX_ATTEMPTS || isTelegramCloudStorageFull(failure)) return false
        if (failure is IOException) return true
        val code = TELEGRAM_ERROR_CODE.find(failure.message.orEmpty())
            ?.groupValues
            ?.getOrNull(1)
            ?.toIntOrNull()
            ?: return false
        return code == 429 || code >= 500
    }

    fun delayMillis(attempt: Int): Long = when (attempt) {
        1 -> 1_000L
        else -> 2_000L
    }

    private val TELEGRAM_ERROR_CODE = Regex("Telegram request failed \\((\\d+)\\)")
}
