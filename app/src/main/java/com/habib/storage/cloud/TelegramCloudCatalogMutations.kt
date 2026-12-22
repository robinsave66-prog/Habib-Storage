package com.habib.storage.cloud

import java.util.UUID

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

        val versionsById = linkedMapOf<String, MutableList<TelegramCloudCatalogEntry>>()
        val tombstonesById = linkedMapOf<String, Long>()
        snapshots.forEach { snapshot ->
            snapshot.deletedEntries.forEach { marker ->
                tombstonesById[marker.entryId] = maxOf(
                    tombstonesById[marker.entryId] ?: 0L,
                    marker.deletedAtEpochMillis
                )
            }
            snapshot.entries.forEach { incoming ->
                versionsById.getOrPut(incoming.entryId) { mutableListOf() } += incoming
            }
        }

        val entriesById = linkedMapOf<String, TelegramCloudCatalogEntry>()
        versionsById.forEach { (entryId, versions) ->
            if (entryId in tombstonesById) return@forEach

            // First reconcile versions that point to the same remote object. A normal
            // rename/update keeps that reference and the newest per-entry timestamp wins.
            val latestPerRemoteObject = versions
                .groupBy(::remoteReferenceKey)
                .values
                .map { sameObject ->
                    sameObject.maxWith(
                        compareBy<TelegramCloudCatalogEntry> { it.modifiedAtEpochMillis }
                            .thenBy(::stableEntryKey)
                    )
                }
            val newestTimestamp = latestPerRemoteObject.maxOf { it.modifiedAtEpochMillis }
            val newestVariants = latestPerRemoteObject
                .filter { it.modifiedAtEpochMillis == newestTimestamp }
                .sortedBy(::remoteReferenceKey)

            // Two devices can migrate the same legacy file at the same time and upload
            // different verified encrypted objects with equal device-clock timestamps.
            // Do not make the entire Cloud list unreadable or silently discard either
            // remote file. Keep one under the original ID and give each concurrent
            // alternative a deterministic, stable ID so later merges converge.
            newestVariants.forEachIndexed { index, entry ->
                val resolvedId = if (index == 0) entryId else concurrentVariantId(entryId, entry)
                val resolved = entry.copy(entryId = resolvedId)
                val previous = entriesById[resolvedId]
                if (previous == null ||
                    resolved.modifiedAtEpochMillis > previous.modifiedAtEpochMillis ||
                    (resolved.modifiedAtEpochMillis == previous.modifiedAtEpochMillis &&
                        stableEntryKey(resolved) > stableEntryKey(previous))
                ) {
                    entriesById[resolvedId] = resolved
                }
            }
        }

        val liveEntries = entriesById.values
            .filterNot { entry -> tombstonesById.containsKey(entry.entryId) }
            .sortedWith(compareBy<TelegramCloudCatalogEntry> { it.messageId }.thenBy { it.entryId })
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

    private fun remoteReferenceKey(entry: TelegramCloudCatalogEntry): String =
        "${entry.opaqueFileName}\u0000${entry.messageId}\u0000${entry.remoteFileId}"

    private fun concurrentVariantId(
        originalEntryId: String,
        entry: TelegramCloudCatalogEntry
    ): String = UUID.nameUUIDFromBytes(
        "${originalEntryId}\u0000${remoteReferenceKey(entry)}".toByteArray(Charsets.UTF_8)
    ).toString()

    private fun stableEntryKey(entry: TelegramCloudCatalogEntry): String =
        listOf(entry.displayName, entry.mimeType, entry.folderPath, entry.contentFingerprint.orEmpty())
            .joinToString("\u0000")

    /**
     * Replace an existing logical file after a retry/re-key instead of appending a
     * second catalogue row. The stable entry ID and user-facing metadata are retained.
     * A tombstoned entry is never recreated by an upload retry.
     */
    fun upsertUploadedEntry(
        snapshot: TelegramCloudCatalogSnapshot?,
        incoming: TelegramCloudCatalogEntry,
        updatedAtEpochMillis: Long
    ): TelegramCloudCatalogSnapshot {
        val current = snapshot ?: TelegramCloudCatalogSnapshot(
            revision = 0L,
            updatedAtEpochMillis = 0L,
            entries = emptyList(),
            deletedEntries = emptyList()
        )
        val existing = current.entries.firstOrNull { candidate ->
            candidate.entryId == incoming.entryId ||
                candidate.opaqueFileName == incoming.opaqueFileName ||
                candidate.messageId == incoming.messageId ||
                (incoming.contentFingerprint != null &&
                    candidate.contentFingerprint == incoming.contentFingerprint)
        }
        val stableEntryId = existing?.entryId ?: incoming.entryId
        require(current.deletedEntries.none { it.entryId == stableEntryId }) {
            "This Cloud catalogue entry was deleted and cannot be restored by an upload retry."
        }
        if (existing != null &&
            existing.opaqueFileName == incoming.opaqueFileName &&
            existing.messageId == incoming.messageId &&
            existing.remoteFileId == incoming.remoteFileId
        ) return current

        val updatedAt = maxOf(
            updatedAtEpochMillis,
            current.updatedAtEpochMillis + 1L,
            (existing?.modifiedAtEpochMillis ?: 0L) + 1L
        )
        val replacement = incoming.copy(
            entryId = stableEntryId,
            displayName = existing?.displayName ?: incoming.displayName,
            mimeType = existing?.mimeType ?: incoming.mimeType,
            folderPath = existing?.folderPath ?: incoming.folderPath,
            originalSizeBytes = existing?.originalSizeBytes ?: incoming.originalSizeBytes,
            contentFingerprint = existing?.contentFingerprint ?: incoming.contentFingerprint,
            modifiedAtEpochMillis = updatedAt
        )
        val entries = current.entries.filterNot { candidate ->
            candidate.entryId == stableEntryId ||
                candidate.opaqueFileName == incoming.opaqueFileName ||
                candidate.messageId == incoming.messageId ||
                (incoming.contentFingerprint != null &&
                    candidate.contentFingerprint == incoming.contentFingerprint)
        } + replacement
        return current.copy(
            revision = Math.addExact(current.revision, 1L),
            updatedAtEpochMillis = updatedAt,
            entries = entries,
            deletedEntries = current.deletedEntries
        )
    }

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
