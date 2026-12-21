package com.habib.storage.vault

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalVaultBackupFolderReusePolicyTest {
    @Test
    fun freshVaultCannotClaimFolderContainingPreviousBackup() {
        assertFalse(LocalVaultBackupFolderReusePolicy.canStartFreshSetup(hasExistingBackupContent = true))
    }

    @Test
    fun freshVaultCanUseAnEmptyFolder() {
        assertTrue(LocalVaultBackupFolderReusePolicy.canStartFreshSetup(hasExistingBackupContent = false))
    }

    @Test
    fun externalRestoreCannotReconnectToFolderContainingAnotherVaultBackup() {
        assertFalse(LocalVaultBackupFolderReusePolicy.canReconnectAfterExternalRestore(hasExistingBackupContent = true))
    }

    @Test
    fun externalRestoreCanReconnectOnlyToAnEmptyFolder() {
        assertTrue(LocalVaultBackupFolderReusePolicy.canReconnectAfterExternalRestore(hasExistingBackupContent = false))
    }
}
