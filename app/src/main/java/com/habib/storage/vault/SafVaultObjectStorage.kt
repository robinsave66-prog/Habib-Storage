package com.habib.storage.vault

import android.content.ContentResolver
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import java.io.IOException
import java.io.InputStream
import java.util.UUID

/**
 * SAF-backed store for opaque, already-encrypted Vault objects.
 *
 * This adapter is intentionally not wired into the active Vault pipeline yet.
 * It never accepts plaintext filenames and only creates new immutable objects;
 * catalogue replacement and migration require a separate transactional layer.
 */
interface VaultObjectStorage {
    data class ObjectInfo(val name: String, val sizeBytes: Long?)

    fun createEncryptedObject(name: String, encryptedBytes: InputStream): ObjectInfo
    fun openEncryptedObject(name: String): InputStream
    fun deleteEncryptedObject(name: String): Boolean
    fun listEncryptedObjects(): List<ObjectInfo>
}

/**
 * Uses a user-selected SAF tree (for example HabibStorage/OriginalVault/staged).
 * Callers must pass opaque UUID-based names and encrypted bytes only.
 */
class SafVaultObjectStorage(
    context: Context,
    private val treeUri: Uri,
    private val relativeDirectory: String
) : VaultObjectStorage {
    private val resolver: ContentResolver = context.applicationContext.contentResolver

    init {
        require(DocumentsContract.isTreeUri(treeUri)) { "A Storage Access Framework folder must be selected." }
        require(relativeDirectory.isNotBlank()) { "Vault directory is required." }
        validateRelativePath(relativeDirectory)
        val grant = resolver.persistedUriPermissions.firstOrNull { it.uri == treeUri }
        check(grant != null && grant.isReadPermission && grant.isWritePermission) {
            "HabibStorage folder permission is missing. Select the folder again."
        }
    }

    override fun createEncryptedObject(
        name: String,
        encryptedBytes: InputStream
    ): VaultObjectStorage.ObjectInfo {
        validateObjectName(name)
        val parent = resolveDirectory(relativeDirectory, create = true)
        check(findChild(parent, name) == null) { "Encrypted Vault object already exists." }

        val temporaryName = ".tmp-${UUID.randomUUID()}"
        var temporary: Uri? = null
        var publishedForCleanup: Uri? = null
        try {
            temporary = DocumentsContract.createDocument(
                resolver, parent, ENCRYPTED_MIME, temporaryName
            ) ?: throw IOException("Could not create a temporary encrypted Vault object.")

            resolver.openOutputStream(temporary, "w")?.use { output ->
                encryptedBytes.copyTo(output, BUFFER_SIZE)
                output.flush()
            } ?: throw IOException("Could not write the encrypted Vault object.")

            val writtenSize = querySize(temporary)
            check(writtenSize != null && writtenSize > 0L) {
                "Encrypted Vault object verification failed."
            }
            val renamed = DocumentsContract.renameDocument(resolver, temporary, name)
                ?: throw IOException("Storage provider cannot safely publish the encrypted object.")
            publishedForCleanup = renamed
            val published = findChild(parent, name)
                ?: throw IOException("Encrypted Vault object could not be verified after publication.")
            publishedForCleanup = published
            val sameDocument = DocumentsContract.getDocumentId(published) ==
                DocumentsContract.getDocumentId(renamed)
            check(sameDocument && querySize(published) == writtenSize) {
                "Encrypted Vault object changed during publication."
            }
            return VaultObjectStorage.ObjectInfo(name, writtenSize)
        } catch (failure: Exception) {
            val cleanupTarget = publishedForCleanup ?: temporary
            cleanupTarget?.let { runCatching { DocumentsContract.deleteDocument(resolver, it) } }
            throw failure
        } finally {
            runCatching { encryptedBytes.close() }
        }
    }

    override fun openEncryptedObject(name: String): InputStream {
        validateObjectName(name)
        val parent = resolveDirectory(relativeDirectory, create = false)
        val document = findChild(parent, name)
            ?: throw IOException("Encrypted Vault object was not found.")
        return resolver.openInputStream(document)
            ?: throw IOException("Could not open the encrypted Vault object.")
    }

    override fun deleteEncryptedObject(name: String): Boolean {
        validateObjectName(name)
        val parent = resolveDirectory(relativeDirectory, create = false)
        val document = findChild(parent, name) ?: return false
        return DocumentsContract.deleteDocument(resolver, document)
    }

    override fun listEncryptedObjects(): List<VaultObjectStorage.ObjectInfo> {
        val parent = resolveDirectory(relativeDirectory, create = false)
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(
            treeUri, DocumentsContract.getDocumentId(parent)
        )
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            OpenableColumns.DISPLAY_NAME,
            OpenableColumns.SIZE,
            DocumentsContract.Document.COLUMN_MIME_TYPE
        )
        val result = ArrayList<VaultObjectStorage.ObjectInfo>()
        resolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
            while (cursor.moveToNext()) {
                val name = cursor.getString(cursor.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME))
                val mime = cursor.getString(cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_MIME_TYPE))
                if (mime == DocumentsContract.Document.MIME_TYPE_DIR || !isObjectName(name)) continue
                val sizeColumn = cursor.getColumnIndex(OpenableColumns.SIZE)
                val size = if (sizeColumn >= 0 && !cursor.isNull(sizeColumn)) cursor.getLong(sizeColumn) else null
                result += VaultObjectStorage.ObjectInfo(name, size)
            }
        } ?: throw IOException("Could not list encrypted Vault objects.")
        return result
    }

    private fun resolveDirectory(path: String, create: Boolean): Uri {
        var current = DocumentsContract.buildDocumentUriUsingTree(
            treeUri, DocumentsContract.getTreeDocumentId(treeUri)
        )
        path.split('/').forEach { segment ->
            var child = findChild(current, segment)
            if (child == null && create) {
                child = DocumentsContract.createDocument(
                    resolver, current, DocumentsContract.Document.MIME_TYPE_DIR, segment
                )
            }
            current = child ?: throw IOException("HabibStorage Vault directory is unavailable.")
            check(queryMimeType(current) == DocumentsContract.Document.MIME_TYPE_DIR) {
                "A Vault storage path is not a directory."
            }
        }
        return current
    }

    private fun findChild(parent: Uri, name: String): Uri? {
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(
            treeUri, DocumentsContract.getDocumentId(parent)
        )
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            OpenableColumns.DISPLAY_NAME
        )
        resolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
            while (cursor.moveToNext()) {
                if (cursor.getString(cursor.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME)) == name) {
                    val id = cursor.getString(cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DOCUMENT_ID))
                    return DocumentsContract.buildDocumentUriUsingTree(treeUri, id)
                }
            }
        } ?: throw IOException("Storage provider could not inspect a Vault directory.")
        return null
    }

    private fun querySize(uri: Uri): Long? = queryDocumentValue(uri, OpenableColumns.SIZE) { cursor, index ->
        if (cursor.isNull(index)) null else cursor.getLong(index)
    }

    private fun queryMimeType(uri: Uri): String? =
        queryDocumentValue(uri, DocumentsContract.Document.COLUMN_MIME_TYPE) { cursor, index ->
            cursor.getString(index)
        }

    private fun <T> queryDocumentValue(uri: Uri, column: String, read: (Cursor, Int) -> T): T? {
        resolver.query(uri, arrayOf(column), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val index = cursor.getColumnIndex(column)
                if (index >= 0) return read(cursor, index)
            }
        } ?: throw IOException("Storage provider could not verify a Vault object.")
        return null
    }

    private fun validateObjectName(name: String) {
        require(isObjectName(name)) { "Invalid encrypted Vault object name." }
    }

    private fun isObjectName(name: String): Boolean =
        name.matches(Regex("[0-9a-fA-F-]{36}\\.vault")) &&
            runCatching { UUID.fromString(name.removeSuffix(".vault")) }.isSuccess

    private fun validateRelativePath(path: String) {
        path.split('/').forEach { segment ->
            require(segment.matches(Regex("[A-Za-z0-9_-]{1,64}"))) {
                "Invalid internal Vault storage path."
            }
        }
    }

    companion object {
        private const val ENCRYPTED_MIME = "application/octet-stream"
        private const val BUFFER_SIZE = 64 * 1024
    }
}
