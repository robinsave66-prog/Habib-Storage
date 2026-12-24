package com.habib.storage.cloud

import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.UUID

/** Cloud-password-encrypted metadata needed to publish a worker-completed upload. */
internal class TelegramCloudUploadCatalogMetadataStore(
    private val directory: File,
    private val crypto: TelegramCloudFileCrypto = TelegramCloudFileCrypto()
) {
    fun write(
        jobId: String,
        displayName: String,
        mimeType: String,
        originalSizeBytes: Long,
        password: CharArray,
        folderPath: String = "",
        contentFingerprint: String? = null
    ): String {
        require(jobId.isNotBlank() && displayName.isNotBlank() && mimeType.isNotBlank())
        require(originalSizeBytes > 0L)
        val safeFolderPath = normalizeTelegramCloudFolderPath(folderPath)
        require(contentFingerprint == null || contentFingerprint.matches(Regex("^[a-f0-9]{64}$"))) {
            "Cloud content fingerprint is invalid."
        }
        val file = File(directory, "catalog-meta-" + UUID.nameUUIDFromBytes(jobId.toByteArray()).toString() + ".hsc")
        val json = JSONObject().apply {
            put("version", 1)
            put("displayName", displayName)
            put("mimeType", mimeType)
            put("originalSizeBytes", originalSizeBytes)
            put("folderPath", safeFolderPath)
            contentFingerprint?.let { put("contentFingerprint", it) }
        }.toString().toByteArray(Charsets.UTF_8)
        try {
            check(directory.mkdirs() || directory.isDirectory) { "Could not create private upload metadata storage." }
            FileOutputStream(file).use { output ->
                crypto.encrypt(ByteArrayInputStream(json), output, password.copyOf())
                output.fd.sync()
            }
            check(file.isFile && file.length() > 0L) { "Encrypted upload metadata could not be saved." }
            return file.canonicalPath
        } finally {
            password.fill('\u0000')
            json.fill(0)
        }
    }

    fun read(path: String, expectedJobId: String, password: CharArray): Metadata {
        try {
            val root = directory.canonicalFile
            val file = File(path).canonicalFile
            require(file.parentFile == root && file.name == expectedName(expectedJobId) && file.isFile) {
                "Encrypted upload metadata is missing or outside private storage."
            }
            val plain = ByteArrayOutputStream()
            FileInputStream(file).use { input -> crypto.decrypt(input, plain, password.copyOf()) }
            val bytes = plain.toByteArray()
            try {
                val json = JSONObject(String(bytes, Charsets.UTF_8))
                require(json.getInt("version") == 1) { "Unsupported encrypted upload metadata version." }
                val result = Metadata(
                    displayName = json.getString("displayName"),
                    mimeType = json.getString("mimeType"),
                    originalSizeBytes = json.getLong("originalSizeBytes"),
                    folderPath = normalizeTelegramCloudFolderPath(json.optString("folderPath", "")),
                    contentFingerprint = json.optString("contentFingerprint").takeIf { it.isNotBlank() }
                )
                require(result.displayName.isNotBlank() && result.displayName.length <= 255)
                require(result.mimeType.isNotBlank() && result.mimeType.length <= 255)
                require(result.originalSizeBytes > 0L)
                require(result.contentFingerprint == null ||
                    result.contentFingerprint.matches(Regex("^[a-f0-9]{64}$"))) {
                    "Encrypted upload metadata contains an invalid content fingerprint."
                }
                return result
            } finally {
                bytes.fill(0)
            }
        } finally {
            password.fill('\u0000')
        }
    }

    fun delete(path: String?, expectedJobId: String) {
        if (path == null) return
        val root = directory.canonicalFile
        val file = File(path).canonicalFile
        if (file.parentFile == root && file.name == expectedName(expectedJobId)) {
            file.delete()
        }
    }

    private fun expectedName(jobId: String) =
        "catalog-meta-" + UUID.nameUUIDFromBytes(jobId.toByteArray()).toString() + ".hsc"

    data class Metadata(
        val displayName: String,
        val mimeType: String,
        val originalSizeBytes: Long,
        val folderPath: String = "",
        val contentFingerprint: String? = null
    )
}
