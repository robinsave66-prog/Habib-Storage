package com.habib.storage.cloud

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TelegramCloudChannelSelectionPolicyTest {
    @Test
    fun `keeps saved channel when discovery still finds it`() {
        assertFalse(shouldInvalidateCachedCloudChannel(123L, listOf(456L, 123L)))
    }

    @Test
    fun `invalidates saved channel when it is absent from fresh discovery`() {
        assertTrue(shouldInvalidateCachedCloudChannel(123L, listOf(456L, 789L)))
    }

    @Test
    fun `does not invalidate when there was no saved channel`() {
        assertFalse(shouldInvalidateCachedCloudChannel(null, emptyList()))
    }

    @Test
    fun `does not invalidate when saved channel is rediscovered as the only result`() {
        assertFalse(shouldInvalidateCachedCloudChannel(123L, listOf(123L)))
    }
}
