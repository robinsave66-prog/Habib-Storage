package com.habib.storage.vault

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalVaultBackupRefreshPolicyTest {

    @Test
    fun reusesLatestGenerationWhenCatalogAndObjectSetAreUnchanged() {
        assertTrue(
            LocalVaultBackupRefreshPolicy.canReuseLatestGeneration(
                forceRecoveryRefresh = false,
                sameObjectSet = true,
                catalogDigestMatches = true
            )
        )
    }

    @Test
    fun publishesNewGenerationWhenRecoveryCredentialsWereReconfigured() {
        assertFalse(
            LocalVaultBackupRefreshPolicy.canReuseLatestGeneration(
                forceRecoveryRefresh = true,
                sameObjectSet = true,
                catalogDigestMatches = true
            )
        )
    }

    @Test
    fun publishesNewGenerationWhenCatalogOrObjectSetChanged() {
        assertFalse(
            LocalVaultBackupRefreshPolicy.canReuseLatestGeneration(
                forceRecoveryRefresh = false,
                sameObjectSet = false,
                catalogDigestMatches = true
            )
        )
        assertFalse(
            LocalVaultBackupRefreshPolicy.canReuseLatestGeneration(
                forceRecoveryRefresh = false,
                sameObjectSet = true,
                catalogDigestMatches = false
            )
        )
    }
}
