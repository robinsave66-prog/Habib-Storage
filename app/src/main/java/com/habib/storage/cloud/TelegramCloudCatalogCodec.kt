package com.habib.storage.cloud

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction

/**
 * Metadata for one verified ordinary Cloud Storage copy.
 *
 * Names and folder paths are plaintext only inside the unlocked app. The remote
 * Telegram document is identified by opaqueFileName/messageId/remoteFileId.
 * This model is deliberately separate from every Private Vault catalog.
 */
data class TelegramCloudCatalogEntry(
    val entryId: String,
    val displayName: String,
    val mimeType: String,
    val folderPath: String,
    val originalSizeBytes: Long,
    val encryptedSizeBytes: Long,
    val opaqueFileName: String,
    val messageId: Long,
    val remoteFileId: String,
    val uploadedAtEpochMillis: Long,
    /** SHA-256 of plaintext content, kept only inside the encrypted catalogue. */
    val contentFingerprint: String? = null,
    /** Per-entry logical timestamp used to merge edits made on different devices. */
    val modifiedAtEpochMillis: Long = uploadedAtEpochMillis
)

/** A durable delete marker prevents an older device snapshot from resurrecting a deleted file. */
data class TelegramCloudCatalogTombstone(
    val entryId: String,
    val deletedAtEpochMillis: Long
)

/** One account-scoped snapshot. A separate snapshot is stored per Telegram account. */
data class TelegramCloudCatalogSnapshot(
    val revision: Long,
    val updatedAtEpochMillis: Long,
    val entries: List<TelegramCloudCatalogEntry>,
    val deletedEntries: List<TelegramCloudCatalogTombstone> = emptyList()
)

/**
 * Validates a user-selected Cloud folder path before it is encrypted into the catalogue.
 * Empty means the root folder; nested paths use forward slashes.
 */
internal fun normalizeTelegramCloudFolderPath(path: String): String {
    val normalized = path.trim()
    require(normalized.length <= 1024 && !normalized.startsWith("/") &&
        !normalized.endsWith("/") && '\\' !in normalized &&
        normalized.none { it.code < 0x20 || it.code == 0x7f }) {
        "Cloud folder path is invalid."
    }
    if (normalized.isNotEmpty()) {
        require(normalized.split('/').all { it.isNotBlank() && it != "." && it != ".." }) {
            "Cloud folder path contains an unsafe folder name."
        }
    }
    return normalized
}

/**
 * Versioned encrypted metadata codec for ordinary Telegram Cloud Storage.
 *
 * Only ciphertext is suitable for Telegram upload or durable remote storage.
 * Callers must pass a fresh password array; this codec consumes and clears it.
 */
class TelegramCloudCatalogCodec(
    private val crypto: TelegramCloudFileCrypto = TelegramCloudFileCrypto()
) {
    fun encode(
        snapshot: TelegramCloudCatalogSnapshot,
        password: CharArray
    ): ByteArray {
        try {
            validateSnapshot(snapshot)
            val plaintext = toJson(snapshot).toString().toByteArray(Charsets.UTF_8)
            try {
                require(plaintext.size <= MAX_PLAINTEXT_BYTES) {
                    "Cloud catalog exceeds the supported size limit."
                }
                val encrypted = ByteArrayOutputStream()
                crypto.encrypt(
                    ByteArrayInputStream(plaintext),
                    encrypted,
                    password.copyOf()
                )
                val result = encrypted.toByteArray()
                require(result.size <= MAX_ENCRYPTED_BYTES) {
                    "Encrypted Cloud catalog exceeds the supported size limit."
                }
                return result
            } finally {
                plaintext.fill(0)
            }
        } finally {
            password.fill('\u0000')
        }
    }

    fun decode(
        encryptedCatalog: ByteArray,
        password: CharArray
    ): TelegramCloudCatalogSnapshot {
        try {
            require(encryptedCatalog.isNotEmpty() && encryptedCatalog.size <= MAX_ENCRYPTED_BYTES) {
                "Encrypted Cloud catalog is missing or too large."
            }
            val plaintext = BoundedWipingOutputStream(MAX_PLAINTEXT_BYTES)
            try {
                crypto.decrypt(
                    ByteArrayInputStream(encryptedCatalog),
                    plaintext,
                    password.copyOf()
                )
                val bytes = plaintext.takeAndWipe()
                try {
                    val decoded = Charsets.UTF_8.newDecoder()
                        .onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT)
                        .decode(ByteBuffer.wrap(bytes))
                        .toString()
                    val snapshot = fromJson(JSONObject(decoded))
                    validateSnapshot(snapshot)
                    return snapshot
                } finally {
                    bytes.fill(0)
                }
            } finally {
                plaintext.wipe()
            }
        } finally {
            password.fill('\u0000')
        }
    }

    private fun toJson(snapshot: TelegramCloudCatalogSnapshot): JSONObject =
        JSONObject().apply {
            put("formatVersion", FORMAT_VERSION)
            put("revision", snapshot.revision)
            put("updatedAtEpochMillis", snapshot.updatedAtEpochMillis)
            val array = JSONArray()
            snapshot.entries.forEach { entry ->
                array.put(JSONObject().apply {
                    put("entryId", entry.entryId)
                    put("displayName", entry.displayName)
                    put("mimeType", entry.mimeType)
                    put("folderPath", entry.folderPath)
                    put("originalSizeBytes", entry.originalSizeBytes)
                    put("encryptedSizeBytes", entry.encryptedSizeBytes)
                    put("opaqueFileName", entry.opaqueFileName)
                    put("messageId", entry.messageId)
                    put("remoteFileId", entry.remoteFileId)
                    put("uploadedAtEpochMillis", entry.uploadedAtEpochMillis)
                    entry.contentFingerprint?.let { put("contentFingerprint", it) }
                    put("modifiedAtEpochMillis", entry.modifiedAtEpochMillis)
                })
            }
            put("entries", array)
            val deleted = JSONArray()
            snapshot.deletedEntries.forEach { tombstone ->
                deleted.put(JSONObject().apply {
                    put("entryId", tombstone.entryId)
                    put("deletedAtEpochMillis", tombstone.deletedAtEpochMillis)
                })
            }
            put("deletedEntries", deleted)
        }

    private fun fromJson(root: JSONObject): TelegramCloudCatalogSnapshot {
        require(root.getInt("formatVersion") == FORMAT_VERSION) {
            "Unsupported Telegram Cloud catalog version."
        }
        val array = root.getJSONArray("entries")
        require(array.length() <= MAX_ENTRIES) {
            "Telegram Cloud catalog contains too many entries."
        }
        val entries = buildList(array.length()) {
            for (index in 0 until array.length()) {
                val item = array.getJSONObject(index)
                add(
                    TelegramCloudCatalogEntry(
                        entryId = item.getString("entryId"),
                        displayName = item.getString("displayName"),
                        mimeType = item.getString("mimeType"),
                        folderPath = item.getString("folderPath"),
                        originalSizeBytes = item.getLong("originalSizeBytes"),
                        encryptedSizeBytes = item.getLong("encryptedSizeBytes"),
                        opaqueFileName = item.getString("opaqueFileName"),
                        messageId = item.getLong("messageId"),
                        remoteFileId = item.getString("remoteFileId"),
                        uploadedAtEpochMillis = item.getLong("uploadedAtEpochMillis"),
                        contentFingerprint = item.optString("contentFingerprint")
                            .takeIf { it.isNotBlank() },
                        modifiedAtEpochMillis = if (item.has("modifiedAtEpochMillis")) {
                            item.getLong("modifiedAtEpochMillis")
                        } else {
                            root.getLong("updatedAtEpochMillis")
                        }
                    )
                )
            }
        }
        val deletedEntries = if (root.has("deletedEntries")) {
            val deleted = root.getJSONArray("deletedEntries")
            require(deleted.length() <= MAX_ENTRIES) {
                "Telegram Cloud catalog contains too many delete markers."
            }
            buildList(deleted.length()) {
                for (index in 0 until deleted.length()) {
                    val item = deleted.getJSONObject(index)
                    add(
                        TelegramCloudCatalogTombstone(
                            entryId = item.getString("entryId"),
                            deletedAtEpochMillis = item.getLong("deletedAtEpochMillis")
                        )
                    )
                }
            }
        } else {
            emptyList()
        }
        return TelegramCloudCatalogSnapshot(
            revision = root.getLong("revision"),
            updatedAtEpochMillis = root.getLong("updatedAtEpochMillis"),
            entries = entries,
            deletedEntries = deletedEntries
        )
    }

    private fun validateSnapshot(snapshot: TelegramCloudCatalogSnapshot) {
        require(snapshot.revision >= 0L) { "Cloud catalog revision is invalid." }
        require(snapshot.updatedAtEpochMillis > 0L) { "Cloud catalog timestamp is invalid." }
        require(snapshot.entries.size <= MAX_ENTRIES) {
            "Telegram Cloud catalog contains too many entries."
        }
        val entryIds = HashSet<String>(snapshot.entries.size)
        val remoteObjects = HashSet<String>(snapshot.entries.size)
        snapshot.entries.forEach { entry ->
            require(entry.entryId.matches(ENTRY_ID_PATTERN)) {
                "Cloud catalog entry identifier is invalid."
            }
            require(entryIds.add(entry.entryId)) {
                "Cloud catalog contains a duplicate entry identifier."
            }
            require(entry.displayName.isNotBlank() &&
                entry.displayName.length <= MAX_DISPLAY_NAME_LENGTH &&
                '/' !in entry.displayName && '\\' !in entry.displayName &&
                !entry.displayName.hasControlCharacters()) {
                "Cloud catalog file name is invalid."
            }
            require(entry.mimeType.isNotBlank() && entry.mimeType.length <= MAX_MIME_LENGTH &&
                !entry.mimeType.hasControlCharacters()) {
                "Cloud catalog MIME type is invalid."
            }
            validateFolderPath(entry.folderPath)
            require(entry.originalSizeBytes > 0L && entry.encryptedSizeBytes > 0L) {
                "Cloud catalog file size is invalid."
            }
            require(entry.opaqueFileName.matches(OPAQUE_FILE_PATTERN)) {
                "Cloud catalog remote file name is not opaque."
            }
            require(remoteObjects.add(entry.opaqueFileName)) {
                "Cloud catalog contains a duplicate remote object."
            }
            require(entry.messageId > 0L) { "Cloud catalog Telegram message reference is invalid." }
            require(entry.remoteFileId.isNotBlank() && entry.remoteFileId.length <= MAX_REMOTE_ID_LENGTH &&
                !entry.remoteFileId.hasControlCharacters()) {
                "Cloud catalog Telegram file reference is invalid."
            }
            require(entry.uploadedAtEpochMillis > 0L && entry.modifiedAtEpochMillis > 0L) {
                "Cloud catalog entry timestamp is invalid."
            }
            require(entry.contentFingerprint == null ||
                entry.contentFingerprint.matches(Regex("^[a-f0-9]{64}$"))) {
                "Cloud catalog content fingerprint is invalid."
            }
        }
    }

    private fun validateFolderPath(path: String) {
        require(path.length <= MAX_FOLDER_PATH_LENGTH &&
            !path.startsWith('/') &&
            !path.endsWith('/') &&
            '\\' !in path &&
            !path.hasControlCharacters()) {
            "Cloud catalog folder path is invalid."
        }
        if (path.isNotEmpty()) {
            require(path.split('/').all { it.isNotBlank() && it != "." && it != ".." }) {
                "Cloud catalog folder path contains an unsafe segment."
            }
        }
    }

    private fun String.hasControlCharacters(): Boolean =
        any { it.code < 0x20 || it.code == 0x7f }

    private class BoundedWipingOutputStream(
        private val maximumBytes: Int
    ) : ByteArrayOutputStream() {
        override fun write(value: Int) {
            check(count < maximumBytes) { "Decrypted Cloud catalog exceeds the size limit." }
            super.write(value)
        }

        override fun write(buffer: ByteArray, offset: Int, length: Int) {
            require(offset >= 0 && length >= 0 && offset + length <= buffer.size)
            check(length <= maximumBytes - count) {
                "Decrypted Cloud catalog exceeds the size limit."
            }
            super.write(buffer, offset, length)
        }

        fun takeAndWipe(): ByteArray = toByteArray().also { wipe() }

        fun wipe() {
            buf.fill(0)
            reset()
        }
    }

    companion object {
        private const val FORMAT_VERSION = 1
        private const val MAX_ENTRIES = 20_000
        private const val MAX_PLAINTEXT_BYTES = 8 * 1024 * 1024
        private const val MAX_ENCRYPTED_BYTES = 12 * 1024 * 1024
        private const val MAX_DISPLAY_NAME_LENGTH = 255
        private const val MAX_MIME_LENGTH = 255
        private const val MAX_FOLDER_PATH_LENGTH = 1024
        private const val MAX_REMOTE_ID_LENGTH = 512
        private val ENTRY_ID_PATTERN = Regex("^[a-fA-F0-9-]{16,80}$")
        private val OPAQUE_FILE_PATTERN = Regex("^[a-f0-9-]{16,80}\\.hsv$")
    }
}
