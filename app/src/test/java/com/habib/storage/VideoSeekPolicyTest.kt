package com.habib.storage

import org.junit.Assert.assertEquals
import org.junit.Test

class VideoSeekPolicyTest {
    @Test
    fun doubleTapSeeksForwardAndBackwardByFiveSeconds() {
        assertEquals(15_000, videoSeekTarget(10_000, 60_000, seekBackward = false))
        assertEquals(5_000, videoSeekTarget(10_000, 60_000, seekBackward = true))
    }

    @Test
    fun seekDoesNotMoveBeforeStartOrPastDuration() {
        assertEquals(0, videoSeekTarget(2_000, 60_000, seekBackward = true))
        assertEquals(60_000, videoSeekTarget(58_000, 60_000, seekBackward = false))
    }

    @Test
    fun invalidDurationIsTreatedAsZero() {
        assertEquals(0, videoSeekTarget(10_000, -1, seekBackward = false))
    }
}
