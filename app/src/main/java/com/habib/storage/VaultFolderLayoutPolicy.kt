package com.habib.storage

import com.habib.storage.vault.LocalVaultBackupStatus
import com.habib.storage.vault.VaultKind

/**
 * Which Vault chrome is shown for the current navigation level.
 *
 * The Vault root keeps the full header card, backup status text and the
 * bottom Lock Vault button. Inside an opened folder those parts are hidden
 * so the file list gets almost the whole screen; the same actions stay
 * reachable from the folder bar menu and the backup warning icon.
 */
internal data class VaultFolderLayout(
    val showRootHeader: Boolean,
    val showBackupStatusText: Boolean,
    val showBottomLockButton: Boolean,
    val messageMaxLines: Int
)

internal fun vaultFolderLayout(folderOpen: Boolean): VaultFolderLayout =
    if (folderOpen) {
        VaultFolderLayout(
            showRootHeader = false,
            showBackupStatusText = false,
            showBottomLockButton = false,
            messageMaxLines = 1
        )
    } else {
        VaultFolderLayout(
            showRootHeader = true,
            showBackupStatusText = true,
            showBottomLockButton = true,
            messageMaxLines = 2
        )
    }

/** Folder bar title: leaf folder name with its item count, e.g. "Photos (9)". */
internal fun vaultFolderBarTitle(folder: String, itemCount: Int): String {
    val leaf = folder.substringAfterLast('/').ifBlank { folder }
    // "Pictures" is the encrypted legacy path; the user-facing name is
    // "Photos", matching the Vault root folder list.
    val displayName = if (leaf == "Pictures") "Photos" else leaf
    return "$displayName ($itemCount)"
}

/**
 * Whether the folder bar shows the small backup warning icon. Only the
 * Original Vault has phone-local backup; Fake Vault never warns here.
 */
internal fun vaultBackupWarningVisible(
    kind: VaultKind?,
    backupConfigured: Boolean,
    backupState: String
): Boolean {
    if (kind != VaultKind.ORIGINAL) return false
    if (!backupConfigured) return true
    return backupState == LocalVaultBackupStatus.STATE_PENDING ||
        backupState == LocalVaultBackupStatus.STATE_RUNNING ||
        backupState == LocalVaultBackupStatus.STATE_ERROR
}

internal fun vaultBackupStatusLabel(backupState: String): String = when (backupState) {
    LocalVaultBackupStatus.STATE_PENDING -> "Pending"
    LocalVaultBackupStatus.STATE_RUNNING -> "Backing up"
    LocalVaultBackupStatus.STATE_UP_TO_DATE -> "Up to date"
    LocalVaultBackupStatus.STATE_ERROR -> "Backup error"
    else -> "Not configured"
}
