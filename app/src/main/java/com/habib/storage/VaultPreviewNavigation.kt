package com.habib.storage

import com.habib.storage.vault.VaultCatalogFile

/** Resolves adjacent media in the same visible Vault folder without touching encrypted content. */
internal object VaultPreviewNavigation {
    fun adjacent(
        files: List<VaultCatalogFile>,
        currentFileId: String,
        folder: String,
        direction: Int
    ): VaultCatalogFile? {
        require(direction == -1 || direction == 1) { "Direction must be -1 or +1." }
        val candidates = files.filter { file ->
            (file.encryptedFolder == folder ||
                (folder == "Pictures" && file.encryptedFolder == "Photos")) &&
                (file.encryptedMimeType?.startsWith("image/") == true ||
                    file.encryptedMimeType?.startsWith("video/") == true ||
                    file.encryptedMimeType?.equals("application/pdf", ignoreCase = true) == true)
        }
        val currentIndex = candidates.indexOfFirst { it.fileId == currentFileId }
        if (currentIndex < 0) return null
        return candidates.getOrNull(currentIndex + direction)
    }
}
