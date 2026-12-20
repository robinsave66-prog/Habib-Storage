package com.habib.storage

/** Keeps selection aggregation independent from the currently visible album. */
internal object VaultGallerySelectionPolicy {
    fun selectionAfterAlbumNavigation(
        selectedKeys: Set<String>,
        preserveForVaultImport: Boolean
    ): Set<String> = if (preserveForVaultImport) selectedKeys else emptySet()

    fun <T> selectByKey(
        items: Iterable<T>,
        selectedKeys: Set<String>,
        key: (T) -> String
    ): List<T> = items.filter { key(it) in selectedKeys }
}
