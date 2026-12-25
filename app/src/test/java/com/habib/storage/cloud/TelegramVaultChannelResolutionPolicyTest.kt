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
        assertFalse(
            canCreateReplacementTelegramVaultChannel(
                explicitlyAuthorized = true,
                discoveryComplete = true,
                candidateCount = 0,
                cachedChannelAvailable = true
            )
        )
        assertTrue(
            canCreateReplacementTelegramVaultChannel(
                explicitlyAuthorized = true,
                discoveryComplete = true,
                candidateCount = 0,
                cachedChannelAvailable = false
            )
        )
    }

    @Test
    fun reachableCachedChannelIsBypassedOnlyWhenRecoveryIsAuthorized() {
        assertTrue(shouldUseCachedTelegramVaultChannel(isAvailable = true, recoveryAuthorized = false))
        assertFalse(shouldUseCachedTelegramVaultChannel(isAvailable = true, recoveryAuthorized = true))
        assertFalse(shouldUseCachedTelegramVaultChannel(isAvailable = false, recoveryAuthorized = true))
    }

    @Test
    fun recoverySelectsOriginalChannelByMostFilesThenOldestManifest() {
        val selected = selectPreferredTelegramVaultChannelId(
            listOf(
                TelegramVaultChannelMatch(chatId = 200L, fileCount = 7, manifestDateEpochSeconds = 2_000L),
                TelegramVaultChannelMatch(chatId = 100L, fileCount = 12, manifestDateEpochSeconds = 3_000L),
                TelegramVaultChannelMatch(chatId = 300L, fileCount = 7, manifestDateEpochSeconds = 1_000L)
            )
        )

        // The resolved ID is the only destination returned to the uploader;
        // the duplicate channel IDs are not eligible upload destinations.
        assertEquals(100L, selected)
    }

    @Test
    fun oldestManifestBreaksTieWhenMatchingVaultsContainSameNumberOfFiles() {
        assertEquals(
            300L,
            selectPreferredTelegramVaultChannelId(
                listOf(
                    TelegramVaultChannelMatch(100L, 9, 2_000L),
                    TelegramVaultChannelMatch(300L, 9, 1_000L)
                )
            )
        )
    }

    @Test
    fun noPasswordMatchingChannelIsSelectedAndNoDuplicateCanBecomeUploadTarget() {
        assertEquals(
            null,
            selectPreferredTelegramVaultChannelId(emptyList())
        )
        assertEquals(
            100L,
            selectPreferredTelegramVaultChannelId(
                listOf(
                    TelegramVaultChannelMatch(100L, 5, 1_000L),
                    TelegramVaultChannelMatch(200L, 4, 2_000L)
                )
            )
        )
    }
}
