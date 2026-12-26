package com.habib.storage.cloud

import com.habib.storage.telegram.TelegramCloudCatalogLocator
import com.habib.storage.telegram.TelegramRemoteDocument
import com.habib.storage.telegram.TdLibTelegramPersonalAccountClient
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.UUID
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class TelegramCloudCatalogLoadResult(
    val snapshot: TelegramCloudCatalogSnapshot?,
    val warning: String?
)

internal fun emptyTelegramCloudCatalogLoadResult(
    hasOrdinaryFiles: Boolean,
    nowEpochMillis: Long
): TelegramCloudCatalogLoadResult = if (hasOrdinaryFiles) {
    TelegramCloudCatalogLoadResult(
        snapshot = null,
        warning = "Cloud files are present, but no readable file list was found. The catalogue may be damaged; your files were not deleted. Do not upload or delete until recovery."
    )
} else {
    TelegramCloudCatalogLoadResult(
        snapshot = TelegramCloudCatalogSnapshot(
            revision = 0L,
            updatedAtEpochMillis = maxOf(1L, nowEpochMillis),
            entries = emptyList()
        ),
        warning = null
    )
}

internal data class CloudSnapshotRecoveryResult<T>(
    val value: T?,
    val successfulCandidateIndex: Int?,
    val lastFailure: Exception?
)

internal suspend fun <C, T : Any> recoverFirstReadableCloudSnapshot(
    candidates: List<C>,
    read: suspend (C) -> T
): CloudSnapshotRecoveryResult<T> {
    var lastFailure: Exception? = null
    candidates.forEachIndexed { index, candidate ->
        try {
            return CloudSnapshotRecoveryResult(read(candidate), index, lastFailure)
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            lastFailure = failure
        }
    }
    return CloudSnapshotRecoveryResult(null, null, lastFailure)
}

internal fun requireSafeCloudCatalogForMutation(
    result: TelegramCloudCatalogLoadResult
): TelegramCloudCatalogSnapshot? {
    check(result.snapshot != null || result.warning == null) {
        result.warning ?: "No readable Telegram Cloud file list is available. No changes were made."
    }
    // A damaged historical snapshot is reported separately. Keep it remotely for recovery,
    // but allow operations against the merged, independently verified entries.
    return result.snapshot
}

/**
 * Append-only remote persistence for one encrypted ordinary Telegram Cloud catalogue.
 *
 * Each snapshot is a new opaque Telegram document. Previous snapshots are retained so a
 * failed or interrupted publication never destroys the last readable catalogue.
 */
class TelegramCloudCatalogRemoteStore(
    private val stagingDirectory: File,
    private val codec: TelegramCloudCatalogCodec = TelegramCloudCatalogCodec(),
    private val migrationTemporaryDirectory: File = File(stagingDirectory, "migration-temp")
) {
    /**
     * Reads the latest verified encrypted catalogue snapshot for one Telegram account.
     *
     * The caller must already have authenticated the Telegram account and verified its
     * Cloud password marker. This method only reads the private channel; it never creates
     * a channel, uploads metadata, or changes any remote message.
     */
    suspend fun loadSnapshot(
        client: TdLibTelegramPersonalAccountClient,
        channelId: Long,
        accountId: String,
        password: CharArray,
        knownPendingMessageIds: Set<Long> = emptySet()
    ): TelegramCloudCatalogSnapshot? = loadSnapshotWithStatus(
        client, channelId, accountId, password, knownPendingMessageIds
    ).snapshot

    suspend fun loadSnapshotWithStatus(
        client: TdLibTelegramPersonalAccountClient,
        channelId: Long,
        accountId: String,
        password: CharArray,
        knownPendingMessageIds: Set<Long> = emptySet()
    ): TelegramCloudCatalogLoadResult {
        require(channelId != 0L && accountId.isNotBlank())
        try {
            val accountLock = accountLocks.computeIfAbsent(accountId) { Mutex() }
            return accountLock.withLock {
                loadSnapshotOutcome(client, channelId, password.copyOf(), knownPendingMessageIds)
            }
        } finally {
            password.fill('\u0000')
        }
    }

    /**
     * Renames only the authenticated display name in the encrypted catalogue.
     * The Telegram document/message and its opaque identifiers remain unchanged.
     * The new snapshot is append-only and must pass read-back verification.
     */
    suspend fun renameEntry(
        client: TdLibTelegramPersonalAccountClient,
        channelId: Long,
        accountId: String,
        expectedEntry: TelegramCloudCatalogEntry,
        newDisplayName: String,
        password: CharArray
    ): TelegramCloudCatalogSnapshot {
        require(channelId != 0L && accountId.isNotBlank())
        try {
            val accountLock = accountLocks.computeIfAbsent(accountId) { Mutex() }
            return accountLock.withLock {
                val current = loadLatestSnapshot(client, channelId, password.copyOf())
                    ?: error("The Telegram Cloud catalogue is empty.")
                val latestEntry = current.entries.singleOrNull { it.entryId == expectedEntry.entryId }
                    ?: error("This Cloud file is no longer present. Refresh and try again.")
                check(latestEntry == expectedEntry) {
                    "This Cloud file changed after the gallery was loaded. Refresh before renaming it."
                }
                check(current.revision < Long.MAX_VALUE && current.updatedAtEpochMillis < Long.MAX_VALUE) {
                    "Telegram Cloud catalogue revision or timestamp is exhausted."
                }
                val updated = TelegramCloudCatalogMutations.renameFile(
                    current,
                    expectedEntry.entryId,
                    newDisplayName,
                    maxOf(System.currentTimeMillis(), current.updatedAtEpochMillis + 1L)
                )
                publishSnapshot(client, channelId, updated, password.copyOf())
                updated
            }
        } finally {
            password.fill('\u0000')
        }
    }

    /**
     * Deletes the verified Telegram document first, then removes its account-local
     * catalogue entry. The caller must authenticate the account and password marker.
     */
    suspend fun deleteEntry(
        client: TdLibTelegramPersonalAccountClient,
        channelId: Long,
        accountId: String,
        expectedEntry: TelegramCloudCatalogEntry,
        password: CharArray
    ): TelegramCloudCatalogSnapshot {
        require(channelId != 0L && accountId.isNotBlank())
        try {
            val accountLock = accountLocks.computeIfAbsent(accountId) { Mutex() }
            return accountLock.withLock {
                val current = loadLatestSnapshot(client, channelId, password.copyOf())
                    ?: error("The Telegram Cloud catalogue is empty.")
                val latestEntry = current.entries.singleOrNull { it.entryId == expectedEntry.entryId }
                    ?: error("This Cloud file is no longer present. Refresh and try again.")
                check(latestEntry == expectedEntry) {
                    "This Cloud file changed after the gallery was loaded. Refresh before deleting it."
                }
                check(current.entries.count {
                    it.messageId == expectedEntry.messageId ||
                        it.opaqueFileName == expectedEntry.opaqueFileName
                } == 1) {
                    "The catalogue contains a duplicate remote reference. Deletion was stopped for safety."
                }
                client.deleteVerifiedCloudDocument(
                    channelId = channelId,
                    messageId = expectedEntry.messageId,
                    expectedOpaqueFileName = expectedEntry.opaqueFileName,
                    expectedRemoteFileId = expectedEntry.remoteFileId,
                    expectedEncryptedSizeBytes = expectedEntry.encryptedSizeBytes
                )
                check(current.revision < Long.MAX_VALUE && current.updatedAtEpochMillis < Long.MAX_VALUE) {
                    "Telegram Cloud catalogue revision or timestamp is exhausted."
                }
                val updated = TelegramCloudCatalogMutations.removeDeletedFile(
                    current,
                    expectedEntry.entryId,
                    maxOf(System.currentTimeMillis(), current.updatedAtEpochMillis + 1L)
                )
                publishSnapshot(client, channelId, updated, password.copyOf())
                updated
            }
        } finally {
            password.fill('\u0000')
        }
    }

    suspend fun appendEntry(
        client: TdLibTelegramPersonalAccountClient,
        channelId: Long,
        accountId: String,
        entry: TelegramCloudCatalogEntry,
        password: CharArray,
        // Re-checked inside the account lock immediately before the
        // remote publish; false means the publisher lost its lease
        // and nothing may be published.
        beforePublish: (() -> Boolean)? = null,
        knownPendingMessageIds: Set<Long> = setOf(entry.messageId)
    ): TelegramCloudCatalogSnapshot {
        require(channelId != 0L && accountId.isNotBlank())
        try {
            val accountLock = accountLocks.computeIfAbsent(accountId) { Mutex() }
            return accountLock.withLock {
                val current = loadLatestSnapshot(
                    client, channelId, password.copyOf(), knownPendingMessageIds
                )
                val duplicate = current?.entries?.firstOrNull {
                    it.messageId == entry.messageId || it.opaqueFileName == entry.opaqueFileName
                }
                if (duplicate != null) {
                    check(duplicate.contentFingerprint == entry.contentFingerprint ||
                        duplicate.entryId == entry.entryId) {
                        "The Telegram Cloud catalogue already contains a conflicting reference for this uploaded file."
                    }
                    if (duplicate.messageId == entry.messageId &&
                        duplicate.opaqueFileName == entry.opaqueFileName &&
                        duplicate.remoteFileId == entry.remoteFileId
                    ) {
                        // Duplicate path is still a publish decision:
                        // a lost lease must not be reported as success.
                        check(beforePublish?.invoke() != false) {
                            "Catalogue publication lost its processing lease immediately before publishing; nothing was published and the pending record was retained."
                        }
                        return@withLock current
                            ?: error("The Telegram Cloud catalogue state is unavailable.")
                    }
                }

                check((current?.revision ?: 0L) < Long.MAX_VALUE) {
                    "Telegram Cloud catalogue revision is exhausted."
                }
                check((current?.updatedAtEpochMillis ?: 0L) < Long.MAX_VALUE) {
                    "Telegram Cloud catalogue timestamp is exhausted."
                }
                val updated = TelegramCloudCatalogMutations.upsertUploadedEntry(
                    snapshot = current,
                    incoming = entry,
                    updatedAtEpochMillis = maxOf(System.currentTimeMillis(), entry.uploadedAtEpochMillis)
                )
                check(beforePublish?.invoke() != false) {
                    "Catalogue publication lost its processing lease immediately before publishing; nothing was published and the pending record was retained."
                }
                publishSnapshot(client, channelId, updated, password.copyOf())
                updated
            }
        } finally {
            password.fill('\u0000')
        }
    }

    /**
     * Re-encrypts legacy Cloud documents whose deterministic remote names were
     * derived from password + content fingerprint. The old file remains untouched
     * until the replacement has been uploaded and the new encrypted catalogue has
     * passed remote read-back verification.
     *
     * A private journal and stable staging path allow an interrupted migration to
     * resume without uploading a second copy or losing the original.
     */
    suspend fun migrateLegacyNamedEntries(
        client: TdLibTelegramPersonalAccountClient,
        channelId: Long,
        accountId: String,
        password: CharArray,
        onProgress: (String) -> Unit = {},
        knownPendingMessageIds: Set<Long> = emptySet()
    ): TelegramCloudCatalogSnapshot? {
        require(channelId != 0L && accountId.isNotBlank())
        try {
            val lock = accountLocks.computeIfAbsent(accountId) { Mutex() }
            return lock.withLock {
                ensureStagingDirectory()
                val accountTempDirectory = File(
                    migrationTemporaryDirectory,
                    MessageDigest.getInstance("SHA-256")
                        .digest(accountId.toByteArray(Charsets.UTF_8))
                        .joinToString("") { "%02x".format(it) }
                )
                check(accountTempDirectory.mkdirs() || accountTempDirectory.isDirectory) {
                    "Could not create private temporary storage for Cloud file migration."
                }
                // A force-stop can leave plaintext only in cache. Remove stale work
                // files before resuming; the durable encrypted upload staging is separate.
                accountTempDirectory.listFiles()?.forEach { stale ->
                    if (stale.isFile) stale.delete()
                }
                var current = loadLatestSnapshot(
                    client, channelId, password.copyOf(), knownPendingMessageIds
                ) ?: return@withLock null
                // Persist checkpoints for remaining legacy entries before starting work.
                val legacyEntries = current.entries.filter { isLegacyCloudOpaqueFileName(it.opaqueFileName) }
                for (entry in legacyEntries) {
                    val journalFile = migrationJournalFile(accountId, entry.entryId)
                    if (journalFile.exists()) continue
                    val newName = newTelegramCloudOpaqueFileName()
                    val staged = File(stagingDirectory, newName)
                    val journal = JSONObject().apply {
                        put("version", 1)
                        put("accountId", accountId)
                        put("channelId", channelId)
                        put("entryId", entry.entryId)
                        put("oldOpaqueFileName", entry.opaqueFileName)
                        put("oldMessageId", entry.messageId)
                        put("oldRemoteFileId", entry.remoteFileId)
                        put("oldEncryptedSizeBytes", entry.encryptedSizeBytes)
                        put("newOpaqueFileName", newName)
                        put("stagedPath", staged.canonicalPath)
                    }
                    val temporary = File(stagingDirectory, journalFile.name + ".tmp")
                    FileOutputStream(temporary).use { output ->
                        output.write(journal.toString().toByteArray(Charsets.UTF_8))
                        output.fd.sync()
                    }
                    check(temporary.renameTo(journalFile)) {
                        temporary.delete()
                        "Could not save the Cloud filename migration checkpoint. The original file was preserved."
                    }
                }
                val journals = stagingDirectory.listFiles().orEmpty()
                    .filter { it.name.startsWith("legacy-cloud-migration-") && it.extension == "json" }

                for (journalFile in journals) {
                    val journal = runCatching { JSONObject(journalFile.readText(Charsets.UTF_8)) }.getOrNull()
                        ?: continue
                    if (journal.optInt("version") != 1 ||
                        journal.optString("accountId") != accountId ||
                        journal.optLong("channelId") != channelId) continue
                    val entryId = journal.optString("entryId")
                    val oldName = journal.optString("oldOpaqueFileName")
                    val newName = journal.optString("newOpaqueFileName")
                    val stagedPath = journal.optString("stagedPath")
                    val oldMessageId = journal.optLong("oldMessageId")
                    val oldRemoteId = journal.optString("oldRemoteFileId")
                    val oldSize = journal.optLong("oldEncryptedSizeBytes")
                    if (entryId.isBlank() || !isLegacyCloudOpaqueFileName(oldName) ||
                        !isRandomCloudOpaqueFileName(newName) || oldMessageId <= 0L ||
                        oldRemoteId.isBlank() || oldSize <= 0L || stagedPath.isBlank()) continue

                    val latest = current.entries.singleOrNull { it.entryId == entryId }
                    if (latest?.opaqueFileName == newName) {
                        client.deleteVerifiedCloudDocument(channelId, oldMessageId, oldName, oldRemoteId, oldSize)
                        File(stagedPath).delete()
                        journalFile.delete()
                        continue
                    }
                    if (latest == null || latest.opaqueFileName != oldName ||
                        latest.messageId != oldMessageId || latest.remoteFileId != oldRemoteId ||
                        latest.encryptedSizeBytes != oldSize) continue

                    val staged = File(stagedPath).canonicalFile
                    check(staged.parentFile == stagingDirectory.canonicalFile && staged.name == newName) {
                        "Legacy Cloud migration staging path failed validation."
                    }
                    if (!staged.isFile || staged.length() <= 0L) {
                        createLegacyMigrationCiphertext(
                            client, channelId, latest, staged, password.copyOf(), accountTempDirectory
                        )
                    } else {
                        verifyMigrationCiphertext(
                            staged, latest.originalSizeBytes, password.copyOf(), accountTempDirectory
                        )
                    }

                    onProgress("Securing an older Cloud file…")
                    val uploaded = client.uploadEncryptedDocument(channelId, staged, newName)
                    check(uploaded.chatId == channelId && uploaded.opaqueFileName == newName &&
                        uploaded.sizeBytes == staged.length() && uploaded.messageId > 0L &&
                        uploaded.remoteFileId.isNotBlank()) {
                        "The replacement Cloud file failed Telegram verification. The original was preserved."
                    }

                    check(current.revision < Long.MAX_VALUE && current.updatedAtEpochMillis < Long.MAX_VALUE)
                    val updatedAt = maxOf(System.currentTimeMillis(), current.updatedAtEpochMillis + 1L)
                    val replacement = latest.copy(
                        opaqueFileName = newName,
                        messageId = uploaded.messageId,
                        remoteFileId = uploaded.remoteFileId,
                        encryptedSizeBytes = uploaded.sizeBytes,
                        modifiedAtEpochMillis = updatedAt
                    )
                    val updated = current.copy(
                        revision = Math.addExact(current.revision, 1L),
                        updatedAtEpochMillis = updatedAt,
                        entries = current.entries.map { if (it.entryId == entryId) replacement else it }
                    )
                    publishSnapshot(client, channelId, updated, password.copyOf())
                    current = updated

                    // If this deletion fails, keep the journal so the next open can retry.
                    client.deleteVerifiedCloudDocument(channelId, oldMessageId, oldName, oldRemoteId, oldSize)
                    staged.delete()
                    journalFile.delete()
                }

                current
            }
        } finally {
            password.fill('\u0000')
        }
    }

    private fun migrationJournalFile(accountId: String, entryId: String): File {
        val id = MessageDigest.getInstance("SHA-256")
            .digest("$accountId:$entryId".toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        return File(stagingDirectory, "legacy-cloud-migration-$id.json")
    }

    private suspend fun createLegacyMigrationCiphertext(
        client: TdLibTelegramPersonalAccountClient,
        channelId: Long,
        entry: TelegramCloudCatalogEntry,
        staged: File,
        password: CharArray,
        temporaryDirectory: File
    ) {
        val downloaded = File(temporaryDirectory, "legacy-download-" + UUID.randomUUID() + ".tmp")
        val plaintext = File(temporaryDirectory, "legacy-plain-" + UUID.randomUUID() + ".tmp")
        val encryptedTemp = File(temporaryDirectory, "legacy-encrypted-" + UUID.randomUUID() + ".tmp")
        val crypto = TelegramCloudFileCrypto()
        try {
            val remoteSize = client.downloadVerifiedCloudDocument(
                channelId, entry.messageId, entry.opaqueFileName, entry.remoteFileId,
                entry.encryptedSizeBytes, downloaded
            )
            check(remoteSize == entry.encryptedSizeBytes && downloaded.length() == entry.encryptedSizeBytes) {
                "The original Cloud file failed its remote integrity check."
            }
            FileInputStream(downloaded).use { input ->
                FileOutputStream(plaintext).use { output ->
                    crypto.decrypt(input, output, password.copyOf())
                    output.fd.sync()
                }
            }
            check(plaintext.length() == entry.originalSizeBytes) {
                "The original Cloud file failed its authenticated plaintext size check."
            }
            entry.contentFingerprint?.let { expectedFingerprint ->
                check(sha256File(plaintext) == expectedFingerprint) {
                    "The original Cloud file content fingerprint did not match its encrypted catalogue entry."
                }
            }
            FileInputStream(plaintext).use { input ->
                FileOutputStream(encryptedTemp).use { output ->
                    crypto.encrypt(input, output, password.copyOf())
                    output.fd.sync()
                }
            }
            check(encryptedTemp.isFile && encryptedTemp.length() > 0L) {
                "The replacement encrypted Cloud file could not be created."
            }
            verifyMigrationCiphertext(
                encryptedTemp, entry.originalSizeBytes, password.copyOf(), temporaryDirectory
            )
            check(encryptedTemp.renameTo(staged)) {
                "The replacement encrypted Cloud file could not be committed to durable staging."
            }
        } finally {
            password.fill('\u0000')
            downloaded.delete()
            plaintext.delete()
            encryptedTemp.delete()
        }
    }

    private fun verifyMigrationCiphertext(
        encrypted: File,
        expectedPlaintextSize: Long,
        password: CharArray,
        temporaryDirectory: File
    ) {
        val verification = File(temporaryDirectory, "legacy-verify-" + UUID.randomUUID() + ".tmp")
        try {
            FileInputStream(encrypted).use { input ->
                FileOutputStream(verification).use { output ->
                    TelegramCloudFileCrypto().decrypt(input, output, password.copyOf())
                    output.fd.sync()
                }
            }
            check(verification.length() == expectedPlaintextSize) {
                "The replacement Cloud encryption failed its local read-back check."
            }
        } finally {
            password.fill('\u0000')
            verification.delete()
        }
    }

    private fun sha256File(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        try {
            FileInputStream(file).use { input ->
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (count > 0) digest.update(buffer, 0, count)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        } finally {
            buffer.fill(0)
        }
    }

    private fun isLegacyCloudOpaqueFileName(name: String): Boolean =
        name.matches(Regex("^[a-f0-9]{64}\\.hsv$"))

    private fun isRandomCloudOpaqueFileName(name: String): Boolean =
        name.matches(Regex("^[a-f0-9]{32}\\.hsv$"))

    private suspend fun loadLatestSnapshot(
        client: TdLibTelegramPersonalAccountClient,
        channelId: Long,
        password: CharArray,
        knownPendingMessageIds: Set<Long> = emptySet()
    ): TelegramCloudCatalogSnapshot? {
        val result = loadSnapshotOutcome(client, channelId, password, knownPendingMessageIds)
        return requireSafeCloudCatalogForMutation(result)
    }

    private suspend fun loadSnapshotOutcome(
        client: TdLibTelegramPersonalAccountClient,
        channelId: Long,
        password: CharArray,
        knownPendingMessageIds: Set<Long> = emptySet()
    ): TelegramCloudCatalogLoadResult {
        try {
            // Read the complete append-only history. A second device may have published
            // a sibling snapshot from an older base, so the newest message alone is not
            // sufficient to reconstruct the shared file list.
            val documents = client.findPrivateCloudCatalogDocuments(
                channelId = channelId,
                preferredMessageId = null,
                includeOlderSnapshots = true
            )
            documents.firstOrNull()?.messageId?.let { saveCatalogPosition(channelId, it) }
            if (documents.isEmpty()) {
                return emptyTelegramCloudCatalogLoadResult(
                    hasOrdinaryFiles = client.hasOrdinaryCloudDocuments(channelId, knownPendingMessageIds),
                    nowEpochMillis = System.currentTimeMillis()
                )
            }

            ensureStagingDirectory()
            val readableSnapshots = mutableListOf<TelegramCloudCatalogSnapshot>()
            var unreadableCount = 0
            documents.sortedByDescending { it.messageId }.forEach { document ->
                val downloaded = File(stagingDirectory, "catalog-read-" + UUID.randomUUID() + ".tmp")
                try {
                    val actualSize = client.downloadEncryptedDocument(
                        channelId, document.messageId, downloaded
                    )
                    check(actualSize == document.sizeBytes && downloaded.length() == document.sizeBytes) {
                        "Downloaded Telegram Cloud catalogue failed its remote size check."
                    }
                    val encrypted = downloaded.readBytes()
                    try {
                        readableSnapshots += codec.decode(encrypted, password.copyOf())
                    } finally {
                        encrypted.fill(0)
                    }
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    unreadableCount += 1
                } finally {
                    downloaded.delete()
                }
            }

            if (readableSnapshots.isEmpty()) {
                return TelegramCloudCatalogLoadResult(
                    snapshot = null,
                    warning = "Every saved Cloud file-list version is damaged or unreadable. Your files and remote catalogue copies were not deleted; do not upload, rename or delete until recovery."
                )
            }

            val merged = TelegramCloudCatalogMutations.mergeConcurrentSnapshots(readableSnapshots)
                ?: error("Telegram Cloud catalogue history was empty after verification.")
            return TelegramCloudCatalogLoadResult(
                snapshot = merged,
                warning = if (unreadableCount > 0) {
                    "$unreadableCount saved Cloud file-list version(s) could not be verified. Their remote copies were preserved. Uploads and changes to readable entries can continue; files present only in a damaged version may be absent until it is recovered."
                } else null
            )
        } finally {
            password.fill('\u0000')
        }
    }

    /** Private app-local checkpoint for the newest catalogue Telegram message. */
    private fun catalogPositionFile(channelId: Long): File =
        File(stagingDirectory, "catalog-position-$channelId")

    private fun readCatalogPosition(channelId: Long): Long? =
        runCatching { catalogPositionFile(channelId).takeIf { it.isFile }?.readText()?.trim()?.toLongOrNull() }
            .getOrNull()
            ?.takeIf { it > 0L }

    private fun saveCatalogPosition(channelId: Long, messageId: Long) {
        if (channelId == 0L || messageId <= 0L) return
        runCatching {
            check(stagingDirectory.mkdirs() || stagingDirectory.isDirectory)
            val destination = catalogPositionFile(channelId)
            val temporary = File(stagingDirectory, destination.name + ".tmp")
            FileOutputStream(temporary).use { output ->
                output.write(messageId.toString().toByteArray(Charsets.UTF_8))
                output.fd.sync()
            }
            if (!temporary.renameTo(destination)) {
                temporary.delete()
                destination.writeText(messageId.toString())
            }
        }
    }

    private suspend fun publishSnapshot(
        client: TdLibTelegramPersonalAccountClient,
        channelId: Long,
        snapshot: TelegramCloudCatalogSnapshot,
        password: CharArray
    ) {
        var encrypted: ByteArray? = null
        var staged: File? = null
        try {
            ensureStagingDirectory()
            val encoded = codec.encode(snapshot, password.copyOf())
            encrypted = encoded
            val stagedFile = File(stagingDirectory, TelegramCloudCatalogLocator.newOpaqueFileName())
            staged = stagedFile
            FileOutputStream(stagedFile).use { output ->
                output.write(encoded)
                output.fd.sync()
            }
            check(stagedFile.length() in 1L..(12L * 1024L * 1024L)) {
                "Encrypted Telegram Cloud catalogue has an invalid size."
            }
            val uploaded = client.uploadEncryptedDocument(channelId, stagedFile, stagedFile.name)
            check(
                uploaded.chatId == channelId &&
                    uploaded.opaqueFileName == stagedFile.name &&
                    uploaded.sizeBytes == stagedFile.length()
            ) { "Telegram did not confirm the encrypted Cloud catalogue upload." }

            val verificationFile = File(stagingDirectory, "catalog-verify-" + UUID.randomUUID() + ".tmp")
            try {
                val downloadedSize = client.downloadEncryptedDocument(
                    channelId,
                    uploaded.messageId,
                    verificationFile
                )
                check(downloadedSize == uploaded.sizeBytes) {
                    "Telegram Cloud catalogue read-back size verification failed."
                }
                val readBack = verificationFile.readBytes()
                try {
                    val verified = codec.decode(readBack, password.copyOf())
                    check(verified == snapshot) {
                        "Telegram Cloud catalogue read-back did not match the committed snapshot."
                    }
                } finally {
                    readBack.fill(0)
                }
            } finally {
                verificationFile.delete()
            }
            // Compact only after the new checkpoint has passed a remote read-back.
            // Every readable historical snapshot must be represented by this exact
            // merged checkpoint; unreadable snapshots are never deleted.
            compactCatalogHistory(client, channelId, snapshot, password.copyOf())
        } finally {
            password.fill('\u0000')
            encrypted?.fill(0)
            staged?.delete()
        }
    }

    private suspend fun compactCatalogHistory(
        client: TdLibTelegramPersonalAccountClient,
        channelId: Long,
        expectedSnapshot: TelegramCloudCatalogSnapshot,
        password: CharArray
    ) {
        try {
            val documents = client.findPrivateCloudCatalogDocuments(
                channelId = channelId,
                preferredMessageId = null,
                includeOlderSnapshots = true
            )
            if (documents.size <= MAX_RETAINED_READABLE_SNAPSHOTS) return

            val readable = mutableListOf<Pair<TelegramRemoteDocument, TelegramCloudCatalogSnapshot>>()
            for (document in documents) {
                val downloaded = File(stagingDirectory, "catalog-compact-" + UUID.randomUUID() + ".tmp")
                try {
                    val actualSize = client.downloadEncryptedDocument(channelId, document.messageId, downloaded)
                    check(actualSize == document.sizeBytes && downloaded.length() == document.sizeBytes) {
                        "Catalog compaction download failed its size verification."
                    }
                    val encryptedBytes = downloaded.readBytes()
                    try {
                        readable += document to codec.decode(encryptedBytes, password.copyOf())
                    } finally {
                        encryptedBytes.fill(0)
                    }
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // Keep every unreadable remote snapshot untouched for later recovery.
                } finally {
                    downloaded.delete()
                }
            }

            if (readable.size <= MAX_RETAINED_READABLE_SNAPSHOTS) return
            val merged = TelegramCloudCatalogMutations.mergeConcurrentSnapshots(readable.map { it.second })
                ?: return
            if (merged != expectedSnapshot) return

            val retainedMessageIds = readable
                .sortedByDescending { it.first.messageId }
                .take(MAX_RETAINED_READABLE_SNAPSHOTS)
                .mapTo(mutableSetOf()) { it.first.messageId }

            readable.asSequence()
                .map { it.first }
                .filterNot { it.messageId in retainedMessageIds }
                .forEach { obsolete ->
                    // This API verifies the reserved catalogue filename, remote id and
                    // encrypted size again before deleting only this metadata message.
                    runCatching { client.deleteVerifiedCloudCatalogSnapshot(obsolete) }
                }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Compaction is maintenance after a verified publish. A cleanup/network
            // failure must not turn a committed upload/rename/delete into a failed one.
        } finally {
            password.fill('\u0000')
        }
    }

    private fun ensureStagingDirectory() {
        check(stagingDirectory.mkdirs() || stagingDirectory.isDirectory) {
            "Could not create private Telegram Cloud catalogue staging storage."
        }
    }

    private companion object {
        const val MAX_RETAINED_READABLE_SNAPSHOTS = 5
        val accountLocks = ConcurrentHashMap<String, Mutex>()
    }
}
