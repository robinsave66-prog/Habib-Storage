package com.habib.storage

/**
 * Back actions for the Private Vault. Busy operations consume Back without
 * changing navigation; otherwise the deepest open destination is unwound first.
 */
internal enum class VaultBackAction {
    NONE,
    CLOUD_GALLERY,
    RECYCLE_BIN,
    PARENT_FOLDER,
    LOCK_CONFIRMATION
}

internal fun shouldInterceptVaultBack(isBusy: Boolean, isUnlocked: Boolean): Boolean =
    isBusy || isUnlocked

internal fun resolveVaultBackAction(
    isBusy: Boolean,
    isUnlocked: Boolean,
    currentFolder: String?,
    cloudGalleryOpen: Boolean,
    recycleBinOpen: Boolean
): VaultBackAction {
    if (isBusy || !isUnlocked) return VaultBackAction.NONE
    return when {
        cloudGalleryOpen -> VaultBackAction.CLOUD_GALLERY
        recycleBinOpen -> VaultBackAction.RECYCLE_BIN
        currentFolder != null -> VaultBackAction.PARENT_FOLDER
        else -> VaultBackAction.LOCK_CONFIRMATION
    }
}

/** Wipe the in-memory Vault credential before dropping its reference. */
internal fun clearVaultSessionPassphrase(passphrase: CharArray?): CharArray? {
    passphrase?.fill('\u0000')
    return null
}
