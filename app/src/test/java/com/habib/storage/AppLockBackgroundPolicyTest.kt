package com.habib.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Test

class AppLockBackgroundPolicyTest {
    @Test
    fun externalPickerDoesNotLockBeforeTheTenMinuteTimeout() {
        val startedAt = 1_000L
        assertFalse(
            AppLockBackgroundPolicy.hasTimedOut(
                startedAt,
                startedAt + AppLockBackgroundPolicy.TIMEOUT_MILLIS - 1L
            )
        )
    }

    @Test
    fun externalPickerLocksAtTheTenMinuteTimeout() {
        val startedAt = 1_000L
        assertTrue(
            AppLockBackgroundPolicy.hasTimedOut(
                startedAt,
                startedAt + AppLockBackgroundPolicy.TIMEOUT_MILLIS
            )
        )
    }

    @Test
    fun expiredBackgroundSessionLocksOnlyAfterActiveWorkFinishes() {
        val backgroundedAt = 5_000L
        val expiredAt = backgroundedAt + AppLockBackgroundPolicy.TIMEOUT_MILLIS

        assertFalse(AppLockBackgroundPolicy.shouldLockAfterWork(backgroundedAt, expiredAt, hasActiveWork = true))
        assertTrue(AppLockBackgroundPolicy.shouldLockAfterWork(backgroundedAt, expiredAt, hasActiveWork = false))
        assertFalse(AppLockBackgroundPolicy.shouldLockAfterWork(backgroundedAt, expiredAt - 1L, hasActiveWork = false))
    }

    @Test
    fun activeTaskTrackerNotifiesOnlyWhenTheLastTaskFinishes() {
        val notifications = AtomicInteger(0)
        val listener = AppLockActiveTaskTracker.addOnIdleListener { notifications.incrementAndGet() }
        val first = AppLockActiveTaskTracker.begin()
        val second = AppLockActiveTaskTracker.begin()
        try {
            first.close()
            assertEquals(0, notifications.get())
            second.close()
            assertEquals(1, notifications.get())
        } finally {
            first.close()
            second.close()
            listener.close()
        }
    }

    @Test
    fun invalidOrRebootedMonotonicTimestampCannotKeepSessionUnlocked() {
        assertFalse(AppLockBackgroundPolicy.hasTimedOut(0L, 20_000L))
        assertTrue(AppLockBackgroundPolicy.hasTimedOut(20_000L, 1_000L))
    }
}
