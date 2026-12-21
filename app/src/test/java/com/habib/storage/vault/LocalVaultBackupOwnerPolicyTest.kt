package com.habib.storage.vault

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalVaultBackupOwnerPolicyTest {
    @Test
    fun newBackupSetRequiresExactStableVaultIdentity() {
        assertTrue(matches("vault-a", "vault-a", false))
        assertFalse(matches("vault-a", "vault-b", false, setOf("same-file"), setOf("same-file")))
    }

    @Test
    fun legacyBackupCanBeAdoptedOnlyWhenRandomCatalogueIdsOverlap() {
        assertTrue(matches("new-id", "legacy-random-id", true, setOf("same-file"), setOf("same-file")))
        assertTrue(matches("new-id", "legacy-random-id", true, emptySet(), emptySet(), setOf("same-object"), setOf("same-object")))
        assertFalse(matches("new-id", "legacy-random-id", true, setOf("current-file"), setOf("other-file")))
    }

    @Test
    fun emptyOrUnrelatedLegacyVaultCannotClaimAnExistingBackupFolder() {
        assertFalse(matches("vault-a", "legacy", true))
    }

    private fun matches(
        currentId: String,
        backupId: String,
        legacy: Boolean,
        currentFiles: Set<String> = emptySet(),
        backupFiles: Set<String> = emptySet(),
        currentObjects: Set<String> = emptySet(),
        backupObjects: Set<String> = emptySet()
    ) = LocalVaultBackupOwnerPolicy.matches(
        currentId, backupId, legacy, currentFiles, backupFiles, currentObjects, backupObjects
    )
}
