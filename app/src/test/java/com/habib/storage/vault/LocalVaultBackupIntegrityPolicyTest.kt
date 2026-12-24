package com.habib.storage.vault

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalVaultBackupIntegrityPolicyTest {
    @Test
    fun damagedManifestBlocksNewGenerationAndProtectsExistingFolder() {
        assertFalse(
            LocalVaultBackupIntegrityPolicy.canAppendGeneration(
                manifestCount = 1,
                invalidManifestCount = 1,
                existingDataFileCount = 5
            )
        )
    }

    @Test
    fun orphanedBackupFilesWithoutManifestBlockNewGeneration() {
        assertFalse(
            LocalVaultBackupIntegrityPolicy.canAppendGeneration(
                manifestCount = 0,
                invalidManifestCount = 0,
                existingDataFileCount = 3
            )
        )
    }

    @Test
    fun emptyFolderAllowsFirstGeneration() {
        assertTrue(
            LocalVaultBackupIntegrityPolicy.canAppendGeneration(
                manifestCount = 0,
                invalidManifestCount = 0,
                existingDataFileCount = 0
            )
        )
    }

    @Test
    fun verifiedExistingGenerationAllowsIncrementalAppend() {
        assertTrue(
            LocalVaultBackupIntegrityPolicy.canAppendGeneration(
                manifestCount = 2,
                invalidManifestCount = 0,
                existingDataFileCount = 8
            )
        )
    }
}
