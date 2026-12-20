package com.habib.storage

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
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
    fun invalidOrRebootedMonotonicTimestampCannotKeepSessionUnlocked() {
        assertFalse(AppLockBackgroundPolicy.hasTimedOut(0L, 20_000L))
        assertTrue(AppLockBackgroundPolicy.hasTimedOut(20_000L, 1_000L))
    }
}
