package com.habib.storage.cloud

/**
 * Pure, account-local mutations for the encrypted Telegram Cloud catalog.
 *
 * These functions never call Telegram or mutate remote objects. Callers must
 * persist the returned snapshot only after the corresponding provider operation
 * has been confirmed. This keeps metadata from claiming a remote rename/delete
 * succeeded when Telegram did not confirm it.
 */
object TelegramCloudCatalogMutations {
    fun renameFile(
        snapshot: TelegramCloudCatalogSnapshot,
        entryId: String,
        newDisplayName: String,
        updatedAtEpochMillis: Long
    ): TelegramCloudCatalogSnapshot {
        require(entryId.isNotBlank()) { "Cloud file identifier is required." }
        require(updatedAtEpochMillis > snapshot.updatedAtEpochMillis) {
            "Cloud catalog update time must move forward."
        }
        val normalizedName = newDisplayName.trim()
        require(normalizedName.isNotEmpty() && normalizedName.length <= 255) {
            "Enter a file name between 1 and 255 characters."
        }
        require('/' !in normalizedName && '\\' !in normalizedName &&
            normalizedName.none { it.code < 0x20 || it.code == 0x7f }) {
            "File name contains unsupported characters."
        }
        require(snapshot.entries.any { it.entryId == entryId }) {
            "Cloud file was not found in this Telegram account."
        }
        return snapshot.copy(
            revision = Math.addExact(snapshot.revision, 1L),
            updatedAtEpochMillis = updatedAtEpochMillis,
            entries = snapshot.entries.map { entry ->
                if (entry.entryId == entryId) entry.copy(displayName = normalizedName) else entry
            }
        )
    }

    /** Remove metadata only after Telegram confirms the matching remote message was deleted. */
    fun removeDeletedFile(
        snapshot: TelegramCloudCatalogSnapshot,
        entryId: String,
        updatedAtEpochMillis: Long
    ): TelegramCloudCatalogSnapshot {
        require(entryId.isNotBlank()) { "Cloud file identifier is required." }
        require(updatedAtEpochMillis > snapshot.updatedAtEpochMillis) {
            "Cloud catalog update time must move forward."
        }
        require(snapshot.entries.any { it.entryId == entryId }) {
            "Cloud file was not found in this Telegram account."
        }
        return snapshot.copy(
            revision = Math.addExact(snapshot.revision, 1L),
            updatedAtEpochMillis = updatedAtEpochMillis,
            entries = snapshot.entries.filterNot { it.entryId == entryId }
        )
    }

    fun renameFolder(
        snapshot: TelegramCloudCatalogSnapshot,
        folderPath: String,
        newFolderName: String,
        updatedAtEpochMillis: Long
    ): TelegramCloudCatalogSnapshot {
        require(folderPath.isNotBlank()) { "Cloud folder path is required." }
        val normalizedName = newFolderName.trim()
        require(normalizedName.isNotEmpty() && normalizedName.length <= 255 &&
            '/' !in normalizedName && '\\' !in normalizedName &&
            normalizedName != "." && normalizedName != ".." &&
            normalizedName.none { it.code < 0x20 || it.code == 0x7f }) {
            "Enter a valid folder name."
        }
        require(updatedAtEpochMillis > snapshot.updatedAtEpochMillis) {
            "Cloud catalog update time must move forward."
        }
        val matching = snapshot.entries.filter { entry ->
            entry.folderPath == folderPath || entry.folderPath.startsWith("$folderPath/")
        }
        require(matching.isNotEmpty()) { "Cloud folder was not found in this Telegram account." }
        val parent = folderPath.substringBeforeLast('/', "")
        val replacement = if (parent.isEmpty()) normalizedName else "$parent/$normalizedName"
        val updatedEntries = snapshot.entries.map { entry ->
            when {
                entry.folderPath == folderPath ->
                    entry.copy(folderPath = replacement)
                entry.folderPath.startsWith("$folderPath/") ->
                    entry.copy(folderPath = replacement + entry.folderPath.removePrefix(folderPath))
                else -> entry
            }
        }
        require(updatedEntries.map { it.opaqueFileName }.distinct().size == updatedEntries.size)
        return snapshot.copy(
            revision = Math.addExact(snapshot.revision, 1L),
            updatedAtEpochMillis = updatedAtEpochMillis,
            entries = updatedEntries
        )
    }
}
