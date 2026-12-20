package com.habib.storage.cloud

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TelegramCloudChannelSelectionPolicyTest {
    @Test
    fun `does not create a replacement when saved channel is missing`() {
        assertFalse(shouldCreateNewTelegramCloudChannel(
            hasSavedChannelReference = true,
            discoveredCandidateCount = 0,
            discoveryCompleted = true
        ))
    }

    @Test
    fun `does not create a channel when discovery was incomplete`() {
        assertFalse(shouldCreateNewTelegramCloudChannel(
            hasSavedChannelReference = false,
            discoveredCandidateCount = 0,
            discoveryCompleted = false
        ))
    }

    @Test
    fun `allows first channel only after complete empty discovery`() {
        assertTrue(shouldCreateNewTelegramCloudChannel(
            hasSavedChannelReference = false,
            discoveredCandidateCount = 0,
            discoveryCompleted = true
        ))
    }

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
