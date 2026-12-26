package com.habib.storage.cloud

import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * App-private plaintext preview cache for one Gallery session.
 *
 * Entries are keyed by account + authenticated catalogue entry ID, touched in LRU order,
 * and bounded by [maxBytes]. A new instance starts a new session and wipes stale files.
 */
internal class TelegramCloudPreviewSessionCache(
    private val directory: File,
    private val maxBytes: Long = DEFAULT_MAX_BYTES
) {
    private val entries = LinkedHashMap<String, File>(16, 0.75f, true)
    private class EntryLock {
        val mutex = Mutex()
        var users: Int = 0
    }

    // Includes callers waiting for the mutex, so an entry lock is never removed
    // while another operation can still acquire or be waiting on that same lock.
    private val entryLocks = HashMap<String, EntryLock>()

    // Incremented by clear() so an in-flight loader cannot republish plaintext
    // after a lock, screen-off, or account-change cache purge.
    private var cacheEpoch: Long = 0L

    init {
        require(maxBytes > 0L)
        check(directory.mkdirs() || directory.isDirectory) {
            "Could not create private Telegram Cloud preview cache."
        }
        directory.listFiles()?.forEach { if (it.isFile) it.delete() }
    }

    fun getIfPresent(accountId: String, entryId: String, expectedSizeBytes: Long): File? {
        require(accountId.isNotBlank() && entryId.isNotBlank() && expectedSizeBytes > 0L)
        val key = keyFor(accountId, entryId)
        synchronized(entries) {
            val cached = entries[key] ?: return null
            if (cached.isFile && cached.length() == expectedSizeBytes) return cached
            entries.remove(key)
            cached.delete()
            return null
        }
    }

    suspend fun getOrCreate(
        accountId: String,
        entryId: String,
        expectedSizeBytes: Long,
        extension: String,
        loader: suspend (File) -> Unit
    ): File {
        require(accountId.isNotBlank() && entryId.isNotBlank() && expectedSizeBytes > 0L)
        val key = keyFor(accountId, entryId)
        // Thumbnail, preview, Save to Phone and Save to Vault all share this
        // per-entry gate. Only one loader can touch the target plaintext file.
        return withEntryLock(key) {
            val operationEpoch = synchronized(entries) {
                entries[key]?.let { cached ->
                    if (cached.isFile && cached.length() == expectedSizeBytes) return@withEntryLock cached
                    entries.remove(key)
                    cached.delete()
                }
                cacheEpoch
            }

            val safeExtension = extension.takeIf { it.matches(Regex("^\\\\.[a-z0-9]{1,12}$")) }.orEmpty()
            val target = File(directory, key + safeExtension)
            target.delete()
            try {
                loader(target)
                check(target.isFile && target.length() == expectedSizeBytes) {
                    "Decrypted Telegram Cloud preview failed its authenticated size check."
                }
                synchronized(entries) {
                    // clear() may have run while loader(target) was suspended or
                    // writing. Never allow that stale operation to republish data.
                    check(cacheEpoch == operationEpoch) {
                        "Telegram Cloud preview cache was cleared while the file was being prepared."
                    }
                    if (target.length() <= maxBytes) {
                        entries[key] = target
                        evictOldestUntilWithinLimit()
                    }
                }
                target
            } catch (failure: Exception) {
                target.delete()
                throw failure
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
                if (entryLock.users == 0 && entryLocks[key] === entryLock) {
                    entryLocks.remove(key)
                }
            }
        }
    }

    fun invalidate(accountId: String, entryId: String) {
        val key = keyFor(accountId, entryId)
        synchronized(entries) {
            entries.remove(key)?.delete()
            File(directory, key).delete()
            directory.listFiles()?.filter { it.isFile && it.name.startsWith(key + ".") }
                ?.forEach { it.delete() }
        }
    }

    fun clear() {
        synchronized(entries) {
            cacheEpoch += 1L
            entries.values.forEach { it.delete() }
            entries.clear()
            directory.listFiles()?.forEach { if (it.isFile) it.delete() }
        }
    }

    private fun evictOldestUntilWithinLimit() {
        var totalBytes = entries.values.sumOf { if (it.isFile) it.length() else 0L }
        val iterator = entries.entries.iterator()
        while (totalBytes > maxBytes && iterator.hasNext()) {
            val eldest = iterator.next()
            totalBytes -= if (eldest.value.isFile) eldest.value.length() else 0L
            eldest.value.delete()
            iterator.remove()
        }
    }

    private fun keyFor(accountId: String, entryId: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("$accountId\\u0000$entryId".toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { byte -> "%02x".format(byte) }
    }

    companion object {
        const val DEFAULT_MAX_BYTES = 200L * 1024L * 1024L
    }
}
