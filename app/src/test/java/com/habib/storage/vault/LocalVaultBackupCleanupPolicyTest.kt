package com.habib.storage.vault

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalVaultBackupCleanupPolicyTest {
    @Test
    fun unreadableManifestPreventsAllPruningEvenWhenAnotherGenerationIsReadable() {
        assertFalse(LocalVaultBackupCleanupPolicy.canPrune(
            readableManifestCount = 1,
            unreadableManifestCount = 1
        ))
    }

    @Test
    fun noReadableManifestPreventsPruning() {
        assertFalse(LocalVaultBackupCleanupPolicy.canPrune(
            readableManifestCount = 0,
            unreadableManifestCount = 3
        ))
    }

    @Test
    fun pruningIsAllowedOnlyWhenEveryManifestWasVerified() {
        assertTrue(LocalVaultBackupCleanupPolicy.canPrune(
            readableManifestCount = 2,
            unreadableManifestCount = 0
        ))
    }
}
