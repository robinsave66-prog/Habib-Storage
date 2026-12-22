package com.habib.storage

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StartupFailureBoundaryTest {
    @Test
    fun failedPreviewCleanupDoesNotEscapeAndCanBeRetriedOnNextStartup() {
        var attempts = 0
        var logged: Throwable? = null

        val firstAttempt = StartupFailureBoundary.runCleanup(
            cleanup = {
                attempts++
                throw IllegalStateException("preview delete failed")
            },
            onFailure = { logged = it }
        )
        assertFalse(firstAttempt)
        assertEquals(1, attempts)
        assertEquals("preview delete failed", logged?.message)

        val nextStartupAttempt = StartupFailureBoundary.runCleanup(
            cleanup = { attempts++ },
            onFailure = { throw AssertionError("unexpected cleanup failure", it) }
        )
        assertTrue(nextStartupAttempt)
        assertEquals(2, attempts)
    }

    @Test
    fun homeLoadExceptionIsReturnedForStatusDisplayInsteadOfEscaping() = runBlocking {
        val result = StartupFailureBoundary.runHomeLoad<Int> {
            throw IllegalStateException("repository unavailable")
        }

        assertTrue(result.isFailure)
        assertEquals("repository unavailable", result.exceptionOrNull()?.message)
    }
}
