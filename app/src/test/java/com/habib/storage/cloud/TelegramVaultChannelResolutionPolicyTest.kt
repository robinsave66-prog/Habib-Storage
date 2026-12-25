package com.habib.storage.cloud

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TelegramVaultChannelResolutionPolicyTest {

    @Test
    fun existingVaultCandidatePreventsCreationOfAnotherChannel() {
        assertFalse(
            canCreateFirstTelegramVaultChannel(
                hasEverSavedReference = true,
                hasSavedReference = true,
                discoveryComplete = true,
                candidateCount = 1
            )
        )
    }

    @Test
    fun existingVaultNamedPrivateChannelWithoutManifestPreventsCreation() {
        assertFalse(
            canCreateFirstTelegramVaultChannel(
                hasEverSavedReference = false,
                hasSavedReference = false,
                hasPotentialExistingChannel = true,
                discoveryComplete = true,
                candidateCount = 0
            )
        )
    }

    @Test
    fun incompleteDiscoveryFailsClosedInsteadOfCreatingAChannel() {
        assertFalse(
            canCreateFirstTelegramVaultChannel(
                hasEverSavedReference = false,
                hasSavedReference = false,
                discoveryComplete = false,
                candidateCount = 0
            )
        )
    }

    @Test
    fun unavailableCachedChannelKeepsItsReferenceForRetry() {
        assertEquals(
            CachedTelegramVaultChannelDecision.RETAIN_REFERENCE_AND_FAIL,
            cachedTelegramVaultChannelDecision(isAvailable = false)
        )
        assertEquals(
            CachedTelegramVaultChannelDecision.USE_SAVED,
            cachedTelegramVaultChannelDecision(isAvailable = true)
        )
    }

    @Test
    fun replacementChannelRequiresExplicitAuthorizationAndCompleteEmptyDiscovery() {
        assertFalse(
            canCreateReplacementTelegramVaultChannel(
                explicitlyAuthorized = false,
                discoveryComplete = true,
                candidateCount = 0
            )
        )
        assertFalse(
            canCreateReplacementTelegramVaultChannel(
                explicitlyAuthorized = true,
                discoveryComplete = false,
                candidateCount = 0
            )
        )
        assertFalse(
            canCreateReplacementTelegramVaultChannel(
                explicitlyAuthorized = true,
                discoveryComplete = true,
                candidateCount = 1
            )
        )
        assertTrue(
            canCreateReplacementTelegramVaultChannel(
                explicitlyAuthorized = true,
                discoveryComplete = true,
                candidateCount = 0
            )
        )
    }

    @Test
    fun duplicateMatchingChannelsStopUploadWithExplicitDuplicateError() {
        val failure = runCatching {
            selectUniqueTelegramVaultChannelId(listOf(100L, 200L))
        }.exceptionOrNull()

        assertTrue(failure is IllegalArgumentException)
        assertTrue(failure?.message.orEmpty().contains("duplicate", ignoreCase = true))
        assertTrue(failure?.message.orEmpty().contains("More than one", ignoreCase = true))
    }
}
