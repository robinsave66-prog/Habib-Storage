package com.habib.storage.cloud

import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * App-private plaintext preview cache for one Gallery session.
 * Entries are keyed by account + authenticated catalogue entry ID and bounded by [maxBytes].
 */
internal class TelegramCloudPreviewSessionCache(
    private val directory: File,
    private val maxBytes: Long = DEFAULT_MAX_BYTES,
    private val availableSpace: () -> Long = { directory.usableSpace }
) {
    private val entries = LinkedHashMap<String, File>(16, 0.75f, true)
    private class EntryLock {
        val mutex = Mutex()
        var users: Int = 0
    }
    private val entryLocks = HashMap<String, EntryLock>()
    private val entryGenerations = HashMap<String, Long>()
    private var cacheEpoch: Long = 0L
    // Space promised to concurrent loaders; each operation releases its reservation in finally.
    private var reservedSpaceBytes: Long = 0L

    // Oversized originals are intentionally not LRU entries. Track them separately so
    // they can be removed after their viewer/export/import releases its use.
    private val uncachedEntries = LinkedHashMap<String, File>()
    private val uncachedFiles = LinkedHashSet<File>()
    private val activeUses = HashMap<File, Int>()
    private val activeFilesByKey = HashMap<String, File>()
    private val pendingDeleteFiles = HashSet<File>()

    init {
        require(maxBytes > 0L)
        check(directory.mkdirs() || directory.isDirectory) {
            "Could not create private Telegram Cloud preview cache."
        }
        directory.listFiles()?.forEach { if (it.isFile) it.delete() }
    }

    /** A non-leasing lookup for visibility checks and prompts. */
    fun peekIfPresent(accountId: String, entryId: String, expectedSizeBytes: Long): File? =
        findPresentFile(accountId, entryId, expectedSizeBytes, acquireLease = false)

    /** Compatibility alias for existing non-leasing cache-presence callers. */
    fun getIfPresent(accountId: String, entryId: String, expectedSizeBytes: Long): File? =
        peekIfPresent(accountId, entryId, expectedSizeBytes)

    /**
     * Atomically finds and leases a cached file. The existence/size check and lease
     * increment share the same monitor as release/eviction, so the last old reader
     * cannot delete the file between lookup and acquisition.
     */
    fun getLeasedIfPresent(accountId: String, entryId: String, expectedSizeBytes: Long): File? =
        findPresentFile(accountId, entryId, expectedSizeBytes, acquireLease = true)

    private fun findPresentFile(
        accountId: String,
        entryId: String,
        expectedSizeBytes: Long,
        acquireLease: Boolean
    ): File? {
        require(accountId.isNotBlank() && entryId.isNotBlank() && expectedSizeBytes > 0L)
        val key = keyFor(accountId, entryId)
        synchronized(entries) {
            val cached = entries[key] ?: activeFilesByKey[key]?.takeIf {
                (activeUses[it] ?: 0) > 0
            } ?: return null
            if (!cached.isFile || cached.length() != expectedSizeBytes) {
                if (entries[key] === cached) entries.remove(key)
                activeFilesByKey.remove(key)
                if ((activeUses[cached] ?: 0) > 0) pendingDeleteFiles += cached else cached.delete()
                return null
            }
            if (acquireLease) {
                activeUses[cached] = (activeUses[cached] ?: 0) + 1
                activeFilesByKey[key] = cached
            }
            return cached
        }
    }

    suspend fun getOrCreate(
        accountId: String,
        entryId: String,
        expectedSizeBytes: Long,
        extension: String,
        requiredSpaceBytes: Long = expectedSizeBytes,
        validate: () -> Unit = {},
        onLeaseAcquired: (File) -> Unit = {},
        loader: suspend (File, () -> Unit) -> Unit
    ): File {
        require(accountId.isNotBlank() && entryId.isNotBlank() && expectedSizeBytes > 0L)
        require(requiredSpaceBytes >= expectedSizeBytes) {
            "Required Telegram Cloud preview storage cannot be smaller than its plaintext output."
        }
        val key = keyFor(accountId, entryId)
        // Capture before waiting. An invalidate/clear while queued makes this caller stale.
        val token = synchronized(entries) {
            cacheEpoch to (entryGenerations[key] ?: 0L)
        }
        val operationJob: Job? = currentCoroutineContext()[Job]
        return withEntryLock(key) {
            val checkpoint = {
                operationJob?.ensureActive()
                synchronized(entries) {
                    if (cacheEpoch != token.first ||
                        (entryGenerations[key] ?: 0L) != token.second
                    ) throw CancellationException(
                        "Telegram Cloud preview was invalidated while the file was being prepared."
                    )
                }
                validate()
            }
            checkpoint()
            synchronized(entries) {
                entries[key]?.let { cached ->
                    if (cached.isFile && cached.length() == expectedSizeBytes) {
                        activeUses[cached] = (activeUses[cached] ?: 0) + 1
                        activeFilesByKey[key] = cached
                        onLeaseAcquired(cached)
                        return@withEntryLock cached
                    }
                    entries.remove(key)
                    activeFilesByKey.remove(key)
                    if ((activeUses[cached] ?: 0) > 0) pendingDeleteFiles += cached else cached.delete()
                }
                uncachedEntries[key]?.let { cached ->
                    if (cached.isFile && cached.length() == expectedSizeBytes) {
                        activeUses[cached] = (activeUses[cached] ?: 0) + 1
                        activeFilesByKey[key] = cached
                        onLeaseAcquired(cached)
                        return@withEntryLock cached
                    }
                    uncachedEntries.remove(key)
                    activeFilesByKey.remove(key)
                    if ((activeUses[cached] ?: 0) > 0) pendingDeleteFiles += cached
                    else {
                        uncachedFiles.remove(cached)
                        activeUses.remove(cached)
                        cached.delete()
                    }
                }
                activeFilesByKey[key]?.let { activeFile ->
                    if (activeFile.isFile && activeFile.length() == expectedSizeBytes &&
                        (activeUses[activeFile] ?: 0) > 0
                    ) {
                        activeUses[activeFile] = (activeUses[activeFile] ?: 0) + 1
                        onLeaseAcquired(activeFile)
                        return@withEntryLock activeFile
                    }
                    if ((activeUses[activeFile] ?: 0) > 0) pendingDeleteFiles += activeFile
                    activeFilesByKey.remove(key)
                }
                cleanupUnusedUncachedLocked()
            }

            val safeExtension = extension.takeIf { it.matches(Regex("^\\.[a-z0-9]{1,12}$")) }.orEmpty()
            val target = File(directory, key + "-" + UUID.randomUUID() + safeExtension)
            target.delete()
            var reservationHeld = false
            try {
                checkpoint()
                // Reserve the full physical footprint against other simultaneous loaders.
                synchronized(entries) {
                    val otherReservations = reservedSpaceBytes
                    val requiredWithOthers = safeAdd(requiredSpaceBytes, otherReservations)
                    if (availableSpace() < requiredWithOthers &&
                        !evictOldestUnusedUntilSpace(requiredWithOthers)
                    ) throw insufficientPreviewStorage()
                    reservedSpaceBytes = safeAdd(reservedSpaceBytes, requiredSpaceBytes)
                    reservationHeld = true
                }
                try {
                    loader(target, checkpoint)
                } catch (writeFailure: IOException) {
                    target.delete()
                    if (!isTelegramCloudStorageFull(writeFailure)) throw writeFailure
                    // Retry once when the failed attempt has left enough room, or after
                    // evicting only the oldest unused LRU entries needed to make room.
                    val recovered = synchronized(entries) {
                        val otherReservations = (reservedSpaceBytes - requiredSpaceBytes).coerceAtLeast(0L)
                        val requiredWithOthers = safeAdd(requiredSpaceBytes, otherReservations)
                        availableSpace() >= requiredWithOthers ||
                            evictOldestUnusedUntilSpace(requiredWithOthers)
                    }
                    if (!recovered) throw insufficientPreviewStorage(writeFailure)
                    checkpoint()
                    try {
                        loader(target, checkpoint)
                    } catch (retryFailure: IOException) {
                        target.delete()
                        if (isTelegramCloudStorageFull(retryFailure)) throw insufficientPreviewStorage(retryFailure)
                        throw retryFailure
                    }
                }
                checkpoint()
                check(target.isFile && target.length() == expectedSizeBytes) {
                    "Decrypted Telegram Cloud preview failed its authenticated size check."
                }
                synchronized(entries) {
                    if (cacheEpoch != token.first ||
                        (entryGenerations[key] ?: 0L) != token.second
                    ) throw CancellationException(
                        "Telegram Cloud preview was invalidated before it could be published."
                    )
                    if (target.length() <= maxBytes) {
                        entries[key] = target
                        activeUses[target] = 1
                        activeFilesByKey[key] = target
                        evictOldestUntilWithinLimit()
                    } else {
                        uncachedFiles += target
                        uncachedEntries[key] = target
                        // The returned oversized file is leased to this caller. A queued
                        // same-entry caller acquires its own lease and reuses this result.
                        activeUses[target] = 1
                        activeFilesByKey[key] = target
                    }
                }
                onLeaseAcquired(target)
                target
            } catch (failure: Throwable) {
                // Error (including OOM/linkage errors) must not strand plaintext or a lease/index.
                target.delete()
                synchronized(entries) {
                    entries.entries.removeAll { it.value == target }
                    uncachedFiles.remove(target)
                    uncachedEntries.entries.removeAll { it.value == target }
                    activeUses.remove(target)
                    activeFilesByKey.entries.removeAll { it.value == target }
                    pendingDeleteFiles.remove(target)
                }
                throw failure
            } finally {
                if (reservationHeld) synchronized(entries) {
                    reservedSpaceBytes = (reservedSpaceBytes - requiredSpaceBytes).coerceAtLeast(0L)
                }
            }
        }
    }

    private suspend fun <T> withEntryLock(key: String, block: suspend () -> T): T {
        val entryLock = synchronized(entryLocks) {
            val lock = entryLocks.getOrPut(key) { EntryLock() }
            lock.users += 1
            lock
        }
        try {
            return entryLock.mutex.withLock { block() }
        } finally {
            synchronized(entryLocks) {
                entryLock.users -= 1
                if (entryLock.users == 0 && entryLocks[key] === entryLock) entryLocks.remove(key)
            }
        }
    }

    fun retain(file: File) {
        synchronized(entries) {
            if (!file.isFile) return
            if (file in pendingDeleteFiles) {
                activeUses[file] = (activeUses[file] ?: 0) + 1
                return
            }
            val key = entries.entries.firstOrNull { it.value == file }?.key
                ?: uncachedEntries.entries.firstOrNull { it.value == file }?.key
                ?: activeFilesByKey.entries.firstOrNull { it.value == file }?.key
                ?: return
            activeUses[file] = (activeUses[file] ?: 0) + 1
            activeFilesByKey[key] = file
        }
    }

    fun release(file: File) {
        synchronized(entries) {
            val count = activeUses[file] ?: return
            if (count <= 1) {
                activeUses.remove(file)
                activeFilesByKey.entries.removeAll { it.value == file }
                val pendingDelete = pendingDeleteFiles.remove(file)
                val wasUncached = uncachedFiles.remove(file)
                if (pendingDelete || wasUncached) {
                    uncachedEntries.entries.removeAll { it.value == file }
                    file.delete()
                } else {
                    // Re-run LRU after a protected active file becomes unused.
                    evictOldestUntilWithinLimit()
                }
            } else activeUses[file] = count - 1
        }
    }

    fun invalidate(accountId: String, entryId: String) {
        val key = keyFor(accountId, entryId)
        synchronized(entries) {
            entryGenerations[key] = (entryGenerations[key] ?: 0L) + 1L
            activeFilesByKey.remove(key)
            entries.remove(key)?.let { cached ->
                if ((activeUses[cached] ?: 0) > 0) pendingDeleteFiles += cached
                else cached.delete()
            }
            directory.listFiles()?.filter {
                it.isFile && (it.name.startsWith(key + ".") || it.name.startsWith(key + "-"))
            }?.forEach { file ->
                uncachedEntries.entries.removeAll { entry -> entry.value == file }
                if ((activeUses[file] ?: 0) > 0) {
                    // A player/export/import already owns this completed file. Fence it
                    // from future cache hits now, but delete it when the owner releases it.
                    pendingDeleteFiles += file
                } else {
                    uncachedFiles.remove(file)
                    activeUses.remove(file)
                    file.delete()
                }
            }
        }
    }

    fun clear() {
        synchronized(entries) {
            cacheEpoch += 1L
            entries.values.forEach { it.delete() }
            entries.clear()
            uncachedEntries.clear()
            uncachedFiles.clear()
            activeUses.clear()
            activeFilesByKey.clear()
            pendingDeleteFiles.clear()
            directory.listFiles()?.forEach { if (it.isFile) it.delete() }
        }
    }

    /** Evicts oldest unused LRU files one at a time, stopping as soon as enough space exists. */
    private fun evictOldestUnusedUntilSpace(requiredSpaceBytes: Long): Boolean {
        if (availableSpace() >= requiredSpaceBytes) return true
        val iterator = entries.entries.iterator()
        while (iterator.hasNext() && availableSpace() < requiredSpaceBytes) {
            val file = iterator.next().value
            if ((activeUses[file] ?: 0) > 0) continue
            file.delete()
            activeFilesByKey.entries.removeAll { it.value == file }
            iterator.remove()
        }
        return availableSpace() >= requiredSpaceBytes
    }

    private fun cleanupUnusedUncachedLocked() {
        val iterator = uncachedFiles.iterator()
        while (iterator.hasNext()) {
            val file = iterator.next()
            if ((activeUses[file] ?: 0) == 0) {
                file.delete()
                uncachedEntries.entries.removeAll { it.value == file }
                activeFilesByKey.entries.removeAll { it.value == file }
                iterator.remove()
            }
        }
    }

    private fun evictOldestUntilWithinLimit() {
        var totalBytes = entries.values.sumOf { if (it.isFile) it.length() else 0L }
        val iterator = entries.entries.iterator()
        while (totalBytes > maxBytes && iterator.hasNext()) {
            val eldest = iterator.next()
            if ((activeUses[eldest.value] ?: 0) > 0) {
                // Keep active bytes counted and evict the next oldest unused entry instead.
                continue
            }
            totalBytes -= if (eldest.value.isFile) eldest.value.length() else 0L
            eldest.value.delete()
            iterator.remove()
        }
    }

    private fun safeAdd(left: Long, right: Long): Long =
        if (Long.MAX_VALUE - left < right) Long.MAX_VALUE else left + right

    private fun keyFor(accountId: String, entryId: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("$accountId\\u0000$entryId".toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { byte -> "%02x".format(byte) }
    }

    companion object {
        const val DEFAULT_MAX_BYTES = 1000L * 1024L * 1024L
    }
}

internal fun isTelegramCloudStorageFull(failure: IOException): Boolean {
    var current: Throwable? = failure
    while (current != null) {
        val message = current.message.orEmpty().lowercase()
        if (listOf("no space left on device", "enospc", "disk quota exceeded", "not enough space", "insufficient storage").any(message::contains)) return true
        current = current.cause
    }
    return false
}

private fun insufficientPreviewStorage(cause: IOException? = null): IOException = IOException(
    "Not enough free storage to prepare this Cloud preview. Free up phone storage and try again.",
    cause
)
