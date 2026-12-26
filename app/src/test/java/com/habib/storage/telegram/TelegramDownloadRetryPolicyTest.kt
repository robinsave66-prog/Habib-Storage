package com.habib.storage.telegram

import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TelegramDownloadRetryPolicyTest {
    @Test
    fun retriesTransientTelegramServerAndFloodErrors() {
        assertTrue(TelegramDownloadRetryPolicy.shouldRetry(1, IllegalStateException("Telegram request failed (500): server error")))
        assertTrue(TelegramDownloadRetryPolicy.shouldRetry(1, IllegalStateException("Telegram request failed (429): too many requests")))
        assertFalse(TelegramDownloadRetryPolicy.shouldRetry(1, IllegalStateException("Telegram request failed (404): not found")))
    }

    @Test
    fun retriesIoFailuresButStopsAtAttemptLimit() {
        assertTrue(TelegramDownloadRetryPolicy.shouldRetry(1, IOException("network interrupted")))
        assertFalse(TelegramDownloadRetryPolicy.shouldRetry(TelegramDownloadRetryPolicy.MAX_ATTEMPTS, IOException("network interrupted")))
    }


    @Test
    fun doesNotRetryStorageFullUntilPreviewCacheCanRecoverSpace() {
        assertFalse(TelegramDownloadRetryPolicy.shouldRetry(1, IOException("ENOSPC: No space left on device")))
        assertFalse(TelegramDownloadRetryPolicy.shouldRetry(1, IOException("Disk quota exceeded")))
    }

    @Test
    fun usesShortBoundedBackoff() {
        assertEquals(1_000L, TelegramDownloadRetryPolicy.delayMillis(1))
        assertEquals(2_000L, TelegramDownloadRetryPolicy.delayMillis(2))
    }
}
