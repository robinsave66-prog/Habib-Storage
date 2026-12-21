package com.habib.storage.vault

/** Identity comparison shared by new backup sets and safely adopted legacy sets. */
internal object LocalVaultBackupOwnerPolicy {
    fun matches(
        currentVaultId: String,
        backupVaultId: String,
        legacyIdentity: Boolean,
        currentFileIds: Set<String>,
        backupFileIds: Set<String>,
        currentObjectIds: Set<String>,
        backupObjectIds: Set<String>
    ): Boolean {
        if (!legacyIdentity) return currentVaultId == backupVaultId
        return currentFileIds.intersect(backupFileIds).isNotEmpty() ||
            currentObjectIds.intersect(backupObjectIds).isNotEmpty()
    }
}
