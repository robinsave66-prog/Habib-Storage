package com.habib.storage.cloud

import android.content.Context
import com.habib.storage.vault.VaultFileCrypto
import com.habib.storage.vault.VaultKind
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.UUID

/**
 * Stable identity for one version of a remote encrypted media object.
 * The values are persisted only inside the encrypted cache index.
 */
data class CloudMediaCacheKey(
    val accountId: String,
    val remoteObjectId: String,
    val remoteVersion: String
) {
    init {
        require(accountId.isNotBlank() && accountId.length <= MAX_ID_LENGTH)
        require(remoteObjectId.isNotBlank() && remoteObjectId.length <= MAX_ID_LENGTH)
        require(remoteVersion.isNotBlank() && remoteVersion.length <= MAX_ID_LENGTH)
    }

    companion object { private const val MAX_ID_LENGTH = 4096 }
}

/** Half-open byte range [startInclusive, endExclusive). */
data class CloudMediaByteRange(
    val startInclusive: Long,
    val endExclusive: Long
) {
    init {
        require(startInclusive >= 0L)
        require(endExclusive > startInclusive)
        require(endExclusive - startInclusive <= EncryptedCloudMediaCache.MAX_RANGE_BYTES)
    }

    val length: Long get() = endExclusive - startInclusive
}

data class CloudMediaCachedRange(
    val range: CloudMediaByteRange,
    val encryptedSizeBytes: Long,
    val lastAccessEpochMillis: Long
)

data class CloudMediaCacheSnapshot(
    val encryptedBytes: Long,
    val limitBytes: Long,
    val cachedRangeCount: Int,
    val pinnedObjectCount: Int
)

/**
 * App-private, passphrase-encrypted smart cache for cloud media.
 *
 * Each fetched byte range is stored as its own authenticated VaultFileCrypto
 * container. The index (including account IDs, remote IDs, versions, MIME types,
 * ranges, and cache filenames) is also encrypted. No plaintext preview, segment,
 * filename, or provider metadata is written to disk.
 *
 * This is a storage primitive, not a provider adapter. A provider must supply
 * authenticated response bytes and stable object/version identity before calling
 * putRange(). A range becomes visible only after encryption and read-back
 * authentication succeed and the encrypted index is atomically committed.
 */
class EncryptedCloudMediaCache(
    private val privateDirectory: File,
    private val maxCacheBytes: Long = DEFAULT_MAX_CACHE_BYTES,
    private val crypto: VaultFileCrypto = VaultFileCrypto(),
    private val clock: () -> Long = System::currentTimeMillis
) {
    init {
        require(maxCacheBytes > 0L)
    }

    /**
     * Adds one authenticated provider response range. The caller retains ownership
     * of [input] and [vaultPassphrase]; internal passphrase copies are wiped.
     * Overlapping ranges are rejected to keep cache coverage unambiguous.
     */
    @Synchronized
    fun putRange(
        key: CloudMediaCacheKey,
        range: CloudMediaByteRange,
        totalSizeBytes: Long,
        mimeType: String,
        input: InputStream,
        vaultPassphrase: CharArray,
        pinOffline: Boolean = false
    ): CloudMediaCachedRange {
        require(totalSizeBytes > 0L && range.endExclusive <= totalSizeBytes) {
            "Cached range is outside the remote object size."
        }
        require(mimeType.isNotBlank() && mimeType.length <= MAX_MIME_LENGTH)
        require(vaultPassphrase.isNotEmpty())

        ensurePrivateDirectory()
        val index = loadIndex(vaultPassphrase)
        val existing = index.records.firstOrNull { it.key == key }
        if (existing != null) {
            require(existing.totalSizeBytes == totalSizeBytes && existing.mimeType == mimeType) {
                "Remote object metadata changed; use a new remote version for the cache key."
            }
            require(existing.segments.none { overlaps(it.range, range) }) {
                "This byte range is already cached or overlaps another cached range."
            }
        }

        val objectId = UUID.randomUUID().toString()
        val destination = objectFile(objectId)
        val temporary = File(privateDirectory, ".$objectId.tmp")
        val sourceDigest = MessageDigest.getInstance("SHA-256")
        val countedInput = ExactLengthDigestInputStream(input, range.length, sourceDigest)
        try {
            FileOutputStream(temporary).use { output ->
                crypto.encrypt(countedInput, output, vaultPassphrase.copyOf())
                output.flush()
                output.fd.sync()
            }
            if (countedInput.count != range.length || countedInput.hasUnexpectedTrailingByte()) {
                throw IOException("Cloud response length did not match the requested byte range.")
            }
            val digestBytes = sourceDigest.digest()
            val expectedDigest = try { digestBytes.toHex() } finally { digestBytes.fill(0) }
            verifyEncryptedObject(temporary, range.length, expectedDigest, vaultPassphrase)

            try {
                Files.move(temporary.toPath(), destination.toPath(), StandardCopyOption.ATOMIC_MOVE)
            } catch (error: java.nio.file.AtomicMoveNotSupportedException) {
                throw IOException("Atomic cloud-cache publication is not supported.", error)
            }

            val newSegment = CacheSegment(
                range = range,
                objectId = objectId,
                encryptedSizeBytes = destination.length(),
                plaintextSha256 = expectedDigest,
                lastAccessEpochMillis = clock()
            )
            val records = index.records.toMutableList()
            val recordIndex = records.indexOfFirst { it.key == key }
            val updatedRecord = if (recordIndex >= 0) {
                val previous = records[recordIndex]
                previous.copy(
                    pinnedOffline = previous.pinnedOffline || pinOffline,
                    segments = previous.segments + newSegment
                )
            } else {
                CacheRecord(key, mimeType, totalSizeBytes, pinOffline, listOf(newSegment))
            }
            if (pinOffline) {
                val ordered = updatedRecord.segments.sortedBy { it.range.startInclusive }
                var coveredUntil = 0L
                ordered.forEach { segment ->
                    require(segment.range.startInclusive == coveredUntil) {
                        "Offline Save can be pinned only after every byte has been cached."
                    }
                    coveredUntil = segment.range.endExclusive
                }
                require(coveredUntil == totalSizeBytes) {
                    "Offline Save can be pinned only after every byte has been cached."
                }
            }
            if (recordIndex >= 0) records[recordIndex] = updatedRecord else records += updatedRecord

            val evictedObjectIds = mutableListOf<String>()
            var encryptedBytes = records.sumOf { record -> record.segments.sumOf { it.encryptedSizeBytes } }
            val candidates = records.asSequence()
                .filterNot { it.pinnedOffline }
                .flatMap { record -> record.segments.map { record.key to it } }
                .filterNot { it.second.objectId == objectId }
                .sortedBy { it.second.lastAccessEpochMillis }
                .toList()
            for ((candidateKey, candidate) in candidates) {
                if (encryptedBytes <= maxCacheBytes) break
                val recordPosition = records.indexOfFirst { it.key == candidateKey }
                if (recordPosition < 0) continue
                val record = records[recordPosition]
                records[recordPosition] = record.copy(
                    segments = record.segments.filterNot { it.objectId == candidate.objectId }
                )
                evictedObjectIds += candidate.objectId
                encryptedBytes -= candidate.encryptedSizeBytes
            }
            val compacted = records.filter { it.segments.isNotEmpty() }
            if (encryptedBytes > maxCacheBytes) {
                throw IllegalStateException("The cache limit is full; pinned content cannot be evicted.")
            }

            saveIndex(CacheIndex(compacted), vaultPassphrase)
            evictedObjectIds.forEach { id -> runCatching { deleteObject(id) } }
            return CloudMediaCachedRange(range, newSegment.encryptedSizeBytes, newSegment.lastAccessEpochMillis)
        } catch (error: Exception) {
            temporary.delete()
            // The destination is removed only if the index commit did not retain it.
            if (destination.exists()) {
                val committed = runCatching { loadIndex(vaultPassphrase).records.any { record ->
                    record.segments.any { it.objectId == objectId }
                } }.getOrDefault(false)
                if (!committed) destination.delete()
            }
            throw error
        } finally {
            countedInput.clearDigestState()
        }
    }

    /** Lists authenticated-at-insertion ranges for the exact remote object version. */
    @Synchronized
    fun cachedRanges(key: CloudMediaCacheKey, vaultPassphrase: CharArray): List<CloudMediaCachedRange> {
        val record = loadIndex(vaultPassphrase).records.firstOrNull { it.key == key } ?: return emptyList()
        return record.segments.mapNotNull { segment ->
            val file = objectFile(segment.objectId)
            if (!file.isFile || Files.isSymbolicLink(file.toPath())) null
            else CloudMediaCachedRange(segment.range, segment.encryptedSizeBytes, segment.lastAccessEpochMillis)
        }.sortedBy { it.range.startInclusive }
    }

    /**
     * Returns a fully authenticated range in memory. No bytes are returned until
     * the complete encrypted segment authenticates and its stored digest/length match.
     * The caller must clear the returned byte array after rendering/decoding.
     */
    @Synchronized
    fun readRange(
        key: CloudMediaCacheKey,
        range: CloudMediaByteRange,
        vaultPassphrase: CharArray
    ): ByteArray {
        val index = loadIndex(vaultPassphrase)
        val record = index.records.firstOrNull { it.key == key }
            ?: throw IllegalStateException("This cloud media range is not cached.")
        val segment = record.segments.firstOrNull { it.range == range }
            ?: throw IllegalStateException("This cloud media range is not cached.")
        val file = objectFile(segment.objectId)
        if (!file.isFile || Files.isSymbolicLink(file.toPath())) {
            throw IOException("Encrypted cloud-cache segment is missing or unsafe.")
        }

        val output = WipingByteArrayOutputStream()
        val digestOutput = DigestCountingOutputStream(output, range.length)
        try {
            FileInputStream(file).use { encrypted ->
                crypto.decrypt(encrypted, digestOutput, vaultPassphrase.copyOf())
            }
            if (digestOutput.count != range.length ||
                digestOutput.digest().toHex() != segment.plaintextSha256
            ) {
                throw SecurityException("Cloud-cache segment integrity verification failed.")
            }
            val result = output.copyBytes()
            val refreshed = segment.copy(lastAccessEpochMillis = clock())
            val updated = record.copy(segments = record.segments.map {
                if (it.objectId == segment.objectId) refreshed else it
            })
            val updatedIndex = index.copy(records = index.records.map {
                if (it.key == key) updated else it
            })
            // Cache read success is independent from best-effort LRU persistence.
            runCatching { saveIndex(updatedIndex, vaultPassphrase) }
            return result
        } catch (error: Exception) {
            output.wipe()
            throw error
        } finally {
            digestOutput.clear()
            output.wipe()
        }
    }

    /** Pins/unpins the complete object record against automatic cache eviction. */
    @Synchronized
    fun setOfflinePinned(
        key: CloudMediaCacheKey,
        pinned: Boolean,
        vaultPassphrase: CharArray
    ) {
        val index = loadIndex(vaultPassphrase)
        val record = index.records.firstOrNull { it.key == key }
            ?: throw IllegalArgumentException("Cloud media is not present in the smart cache.")
        if (pinned) {
            var coveredUntil = 0L
            record.segments.sortedBy { it.range.startInclusive }.forEach { segment ->
                require(segment.range.startInclusive == coveredUntil) {
                    "Offline Save can be pinned only after every byte has been cached."
                }
                coveredUntil = segment.range.endExclusive
            }
            require(coveredUntil == record.totalSizeBytes) {
                "Offline Save can be pinned only after every byte has been cached."
            }
        }
        saveIndex(
            index.copy(records = index.records.map {
                if (it.key == key) record.copy(pinnedOffline = pinned) else it
            }),
            vaultPassphrase
        )
    }

    /** A pinned item is complete only when authenticated ranges cover the full object. */
    @Synchronized
    fun isCompleteOfflineCopy(key: CloudMediaCacheKey, vaultPassphrase: CharArray): Boolean {
        val record = loadIndex(vaultPassphrase).records.firstOrNull { it.key == key } ?: return false
        if (!record.pinnedOffline || record.segments.isEmpty()) return false
        var cursor = 0L
        for (segment in record.segments.sortedBy { it.range.startInclusive }) {
            val file = runCatching { objectFile(segment.objectId) }.getOrNull() ?: return false
            if (!file.isFile || Files.isSymbolicLink(file.toPath())) return false
            if (segment.range.startInclusive != cursor) return false
            cursor = segment.range.endExclusive
        }
        return cursor == record.totalSizeBytes
    }

    @Synchronized
    fun snapshot(vaultPassphrase: CharArray): CloudMediaCacheSnapshot {
        val records = loadIndex(vaultPassphrase).records
        return CloudMediaCacheSnapshot(
            encryptedBytes = records.sumOf { record -> record.segments.sumOf { it.encryptedSizeBytes } },
            limitBytes = maxCacheBytes,
            cachedRangeCount = records.sumOf { it.segments.size },
            pinnedObjectCount = records.count { it.pinnedOffline }
        )
    }

    /** Clears only this encrypted app-private cache; remote provider objects are untouched. */
    @Synchronized
    fun clear(vaultPassphrase: CharArray) {
        val index = loadIndex(vaultPassphrase)
        saveIndex(CacheIndex(emptyList()), vaultPassphrase)
        index.records.flatMap { it.segments }.forEach { segment ->
            runCatching { deleteObject(segment.objectId) }
        }
    }

    private fun verifyEncryptedObject(
        file: File,
        expectedLength: Long,
        expectedDigest: String,
        vaultPassphrase: CharArray
    ) {
        val output = DigestCountingOutputStream(DiscardingOutputStream, expectedLength)
        try {
            FileInputStream(file).use { encrypted ->
                crypto.decrypt(encrypted, output, vaultPassphrase.copyOf())
            }
            if (output.count != expectedLength || output.digestHex() != expectedDigest) {
                throw SecurityException("Encrypted cloud-cache segment failed read-back verification.")
            }
        } finally {
            output.clear()
        }
    }

    private fun loadIndex(vaultPassphrase: CharArray): CacheIndex {
        val file = indexFile()
        if (!file.exists()) return CacheIndex(emptyList())
        if (!file.isFile || Files.isSymbolicLink(file.toPath())) {
            throw IOException("Unsafe cloud-cache index.")
        }
        val output = WipingByteArrayOutputStream()
        try {
            FileInputStream(file).use { encrypted ->
                crypto.decrypt(encrypted, BoundedOutputStream(output, MAX_INDEX_BYTES), vaultPassphrase.copyOf())
            }
            return decodeIndex(output.copyBytes())
        } finally {
            output.wipe()
        }
    }

    private fun saveIndex(index: CacheIndex, vaultPassphrase: CharArray) {
        ensurePrivateDirectory()
        val encoded = encodeIndex(index)
        require(encoded.size.toLong() <= MAX_INDEX_BYTES) { "Cloud-cache index exceeds the size limit." }
        val temporary = File(privateDirectory, ".index-${UUID.randomUUID()}.tmp")
        try {
            FileOutputStream(temporary).use { output ->
                crypto.encrypt(ByteArrayInputStream(encoded), output, vaultPassphrase.copyOf())
                output.flush()
                output.fd.sync()
            }
            try {
                Files.move(
                    temporary.toPath(),
                    indexFile().toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING
                )
            } catch (error: java.nio.file.AtomicMoveNotSupportedException) {
                throw IOException("Atomic cloud-cache index publication is not supported.", error)
            }
        } finally {
            encoded.fill(0)
            temporary.delete()
        }
    }

    private fun ensurePrivateDirectory() {
        if (!privateDirectory.exists() && !privateDirectory.mkdirs()) {
            throw IOException("Unable to create private cloud-cache directory.")
        }
        if (!privateDirectory.isDirectory || Files.isSymbolicLink(privateDirectory.toPath())) {
            throw IOException("Cloud cache must use a safe app-private directory.")
        }
    }

    private fun indexFile(): File = File(privateDirectory, INDEX_FILE)

    private fun objectFile(objectId: String): File {
        val canonical = try { UUID.fromString(objectId).toString() }
        catch (error: IllegalArgumentException) { throw IllegalArgumentException("Invalid cloud-cache object ID.", error) }
        require(canonical == objectId.lowercase())
        val file = File(privateDirectory, "$canonical.cache")
        require(file.canonicalFile.parentFile == privateDirectory.canonicalFile)
        return file
    }

    private fun deleteObject(objectId: String) {
        val file = objectFile(objectId)
        if (file.exists() && (!file.isFile || Files.isSymbolicLink(file.toPath()) || !file.delete())) {
            throw IOException("Unable to remove encrypted cloud-cache object.")
        }
    }

    private fun encodeIndex(index: CacheIndex): ByteArray {
        require(index.records.size <= MAX_RECORDS)
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.writeInt(INDEX_MAGIC)
            out.writeInt(INDEX_VERSION)
            out.writeInt(index.records.size)
            index.records.forEach { record ->
                out.writeString(record.key.accountId)
                out.writeString(record.key.remoteObjectId)
                out.writeString(record.key.remoteVersion)
                out.writeString(record.mimeType)
                out.writeLong(record.totalSizeBytes)
                out.writeBoolean(record.pinnedOffline)
                out.writeInt(record.segments.size)
                record.segments.forEach { segment ->
                    out.writeLong(segment.range.startInclusive)
                    out.writeLong(segment.range.endExclusive)
                    out.writeString(segment.objectId)
                    out.writeLong(segment.encryptedSizeBytes)
                    out.writeString(segment.plaintextSha256)
                    out.writeLong(segment.lastAccessEpochMillis)
                }
            }
        }
        return bytes.toByteArray()
    }

    private fun decodeIndex(bytes: ByteArray): CacheIndex {
        try {
            DataInputStream(ByteArrayInputStream(bytes)).use { input ->
                if (input.readInt() != INDEX_MAGIC || input.readInt() != INDEX_VERSION) {
                    throw IOException("Unsupported encrypted cloud-cache index.")
                }
                val recordCount = input.readInt()
                if (recordCount !in 0..MAX_RECORDS) throw IOException("Invalid cloud-cache record count.")
                val records = buildList(recordCount) {
                    repeat(recordCount) {
                        val key = CloudMediaCacheKey(input.readString(), input.readString(), input.readString())
                        val mimeType = input.readString()
                        val totalSize = input.readLong()
                        val pinned = input.readBoolean()
                        val segmentCount = input.readInt()
                        if (totalSize <= 0L || segmentCount !in 0..MAX_SEGMENTS_PER_RECORD) {
                            throw IOException("Invalid cloud-cache record.")
                        }
                        val segments = buildList(segmentCount) {
                            repeat(segmentCount) {
                                val range = CloudMediaByteRange(input.readLong(), input.readLong())
                                val objectId = input.readString()
                                val encryptedSize = input.readLong()
                                val digest = input.readString()
                                val accessed = input.readLong()
                                if (encryptedSize <= 0L || !digest.matches(Regex("^[0-9a-f]{64}$")) ||
                                    accessed < 0L || range.endExclusive > totalSize
                                ) throw IOException("Invalid cloud-cache segment.")
                                add(CacheSegment(range, objectId, encryptedSize, digest, accessed))
                            }
                        }
                        if (segments.map { it.objectId }.distinct().size != segments.size ||
                            segments.indices.any { i -> segments.drop(i + 1).any { overlaps(segments[i].range, it.range) } }
                        ) throw IOException("Overlapping or duplicate cloud-cache segments.")
                        add(CacheRecord(key, mimeType, totalSize, pinned, segments))
                    }
                }
                if (records.map { it.key }.distinct().size != records.size || input.read() != -1) {
                    throw IOException("Duplicate cloud-cache record or trailing data.")
                }
                return CacheIndex(records)
            }
        } catch (error: java.io.EOFException) {
            throw IOException("Cloud-cache index is truncated.", error)
        } finally {
            bytes.fill(0)
        }
    }

    private data class CacheIndex(val records: List<CacheRecord>)
    private data class CacheRecord(
        val key: CloudMediaCacheKey,
        val mimeType: String,
        val totalSizeBytes: Long,
        val pinnedOffline: Boolean,
        val segments: List<CacheSegment>
    )
    private data class CacheSegment(
        val range: CloudMediaByteRange,
        val objectId: String,
        val encryptedSizeBytes: Long,
        val plaintextSha256: String,
        val lastAccessEpochMillis: Long
    )

    private class ExactLengthDigestInputStream(
        input: InputStream,
        private val expectedLength: Long,
        private val digest: MessageDigest
    ) : FilterInputStream(input) {
        var count: Long = 0L
            private set

        override fun read(): Int {
            if (count == expectedLength) return -1
            val value = super.read()
            if (value >= 0) {
                count++
                digest.update(value.toByte())
            }
            return value
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            if (count == expectedLength) return -1
            val allowed = minOf(length.toLong(), expectedLength - count).toInt()
            val read = super.read(buffer, offset, allowed)
            if (read > 0) {
                count += read
                digest.update(buffer, offset, read)
            }
            return read
        }

        fun hasUnexpectedTrailingByte(): Boolean = super.read() != -1
        fun clearDigestState() { digest.reset() }
    }

    private class DigestCountingOutputStream(
        private val destination: OutputStream,
        private val expectedLength: Long
    ) : OutputStream() {
        private val digest = MessageDigest.getInstance("SHA-256")
        var count: Long = 0L
            private set

        override fun write(value: Int) {
            ensureCapacity(1)
            destination.write(value)
            digest.update(value.toByte())
            count++
        }

        override fun write(buffer: ByteArray, offset: Int, length: Int) {
            ensureCapacity(length)
            destination.write(buffer, offset, length)
            digest.update(buffer, offset, length)
            count += length
        }

        fun digestHex(): String {
            val bytes = digest.digest()
            return try { bytes.toHex() } finally { bytes.fill(0) }
        }
        fun clear() { digest.reset() }
        private fun ensureCapacity(length: Int) {
            require(length >= 0 && count <= expectedLength - length) {
                "Decrypted cloud-cache range exceeded its expected size."
            }
        }
    }

    private class BoundedOutputStream(
        private val destination: OutputStream,
        private val maximumBytes: Long
    ) : OutputStream() {
        private var count = 0L
        override fun write(value: Int) {
            if (count >= maximumBytes) throw IOException("Cloud-cache index exceeds the size limit.")
            destination.write(value)
            count++
        }
        override fun write(buffer: ByteArray, offset: Int, length: Int) {
            if (length < 0 || count > maximumBytes - length) {
                throw IOException("Cloud-cache index exceeds the size limit.")
            }
            destination.write(buffer, offset, length)
            count += length
        }
    }

    private class WipingByteArrayOutputStream : ByteArrayOutputStream() {
        fun copyBytes(): ByteArray = toByteArray()
        fun wipe() { buf.fill(0); reset() }
    }

    private object DiscardingOutputStream : OutputStream() {
        override fun write(value: Int) = Unit
        override fun write(buffer: ByteArray, offset: Int, length: Int) = Unit
    }

    private fun DataOutputStream.writeString(value: String) {
        val bytes = value.toByteArray(Charsets.UTF_8)
        try {
            require(bytes.size in 1..MAX_STRING_BYTES)
            writeInt(bytes.size)
            write(bytes)
        } finally {
            bytes.fill(0)
        }
    }

    private fun DataInputStream.readString(): String {
        val size = readInt()
        if (size !in 1..MAX_STRING_BYTES) throw IOException("Invalid cloud-cache string length.")
        val bytes = ByteArray(size)
        return try {
            readFully(bytes)
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                .decode(java.nio.ByteBuffer.wrap(bytes)).toString()
        } catch (error: java.nio.charset.CharacterCodingException) {
            throw IOException("Invalid UTF-8 in cloud-cache index.", error)
        } finally {
            bytes.fill(0)
        }
    }

    private fun overlaps(first: CloudMediaByteRange, second: CloudMediaByteRange): Boolean =
        first.startInclusive < second.endExclusive && second.startInclusive < first.endExclusive

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

    companion object {
        const val MAX_RANGE_BYTES = 4L * 1024L * 1024L
        const val DEFAULT_MAX_CACHE_BYTES = 512L * 1024L * 1024L
        private const val INDEX_FILE = "cloud-media-index.vault"
        private const val INDEX_MAGIC = 0x48434D43 // HCMC
        private const val INDEX_VERSION = 1
        private const val MAX_RECORDS = 20_000
        private const val MAX_SEGMENTS_PER_RECORD = 100_000
        private const val MAX_STRING_BYTES = 16_384
        private const val MAX_INDEX_BYTES = 16L * 1024L * 1024L
        private const val MAX_MIME_LENGTH = 256
    }
}

/** Android factory pins cache files under no-backup app-private storage. */
class AndroidCloudMediaCacheFactory(context: Context) {
    private val root = File(context.applicationContext.noBackupFilesDir, "cloud-media-cache")

    /** Original and Decoy Vault cache indexes and encrypted objects never share a directory. */
    fun create(
        kind: VaultKind = VaultKind.ORIGINAL,
        maxCacheBytes: Long = EncryptedCloudMediaCache.DEFAULT_MAX_CACHE_BYTES
    ): EncryptedCloudMediaCache {
        val namespace = when (kind) {
            VaultKind.ORIGINAL -> "original"
            VaultKind.FAKE -> "decoy"
        }
        return EncryptedCloudMediaCache(File(root, namespace), maxCacheBytes)
    }
}
