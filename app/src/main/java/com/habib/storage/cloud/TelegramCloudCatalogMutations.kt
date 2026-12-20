package com.habib.storage.cloud

/**
 * Pure mutations and deterministic reconciliation for the encrypted Telegram Cloud
 * catalogue. Snapshots are append-only on Telegram, so every device can publish from
 * an old base. Per-entry timestamps and delete markers make those branches mergeable.
 */
object TelegramCloudCatalogMutations {
    fun mergeConcurrentSnapshots(
        snapshots: List<TelegramCloudCatalogSnapshot>
    ): TelegramCloudCatalogSnapshot? {
        if (snapshots.isEmpty()) return null

        val entriesById = linkedMapOf<String, TelegramCloudCatalogEntry>()
        val tombstonesById = linkedMapOf<String, Long>()
        snapshots.forEach { snapshot ->
            snapshot.deletedEntries.forEach { marker ->
                tombstonesById[marker.entryId] = maxOf(
                    tombstonesById[marker.entryId] ?: 0L,
                    marker.deletedAtEpochMillis
                )
            }
            snapshot.entries.forEach { incoming ->
                val existing = entriesById[incoming.entryId]
                if (existing != null) {
                    val sameRemoteReference =
                        existing.opaqueFileName == incoming.opaqueFileName &&
                            existing.messageId == incoming.messageId &&
                            existing.remoteFileId == incoming.remoteFileId
                    // A migration replaces the remote reference for one logical entry.
                    // Accept only a strictly newer entry version; equal-time conflicts
                    // remain ambiguous and are rejected.
                    require(sameRemoteReference ||
                        existing.modifiedAtEpochMillis != incoming.modifiedAtEpochMillis) {
                        "Telegram Cloud snapshots contain conflicting remote references for one file."
                    }
                }
                val shouldReplace = existing == null ||
                    incoming.modifiedAtEpochMillis > existing.modifiedAtEpochMillis ||
                    (incoming.modifiedAtEpochMillis == existing.modifiedAtEpochMillis &&
                        stableEntryKey(incoming) > stableEntryKey(existing))
                if (shouldReplace) entriesById[incoming.entryId] = incoming
            }
        }

        val liveEntries = entriesById.values
            .filterNot { entry -> tombstonesById.containsKey(entry.entryId) }
            .sortedBy { it.messageId }
        val tombstones = tombstonesById.entries
            .sortedBy { it.key }
            .map { TelegramCloudCatalogTombstone(it.key, it.value) }
        return TelegramCloudCatalogSnapshot(
            revision = snapshots.maxOf { it.revision },
            updatedAtEpochMillis = snapshots.maxOf { it.updatedAtEpochMillis },
            entries = liveEntries,
            deletedEntries = tombstones
        )
    }

    private fun stableEntryKey(entry: TelegramCloudCatalogEntry): String =
        listOf(entry.displayName, entry.mimeType, entry.folderPath, entry.contentFingerprint.orEmpty())
            .joinToString("\u0000")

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
                if (entry.entryId == entryId) entry.copy(
                    displayName = normalizedName,
                    modifiedAtEpochMillis = updatedAtEpochMillis
                ) else entry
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
            entries = snapshot.entries.filterNot { it.entryId == entryId },
            deletedEntries = (snapshot.deletedEntries.filterNot { it.entryId == entryId } +
                TelegramCloudCatalogTombstone(entryId, updatedAtEpochMillis))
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
                    entry.copy(folderPath = replacement, modifiedAtEpochMillis = updatedAtEpochMillis)
                entry.folderPath.startsWith("$folderPath/") ->
                    entry.copy(
                        folderPath = replacement + entry.folderPath.removePrefix(folderPath),
                        modifiedAtEpochMillis = updatedAtEpochMillis
                    )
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
