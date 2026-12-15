package com.habib.storage.vault

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID

/**
 * SAF implementation for opaque, already-encrypted Vault objects.
 *
 * Each instance is permanently scoped to OriginalVault OR FakeVault. It writes
 * into a private pending directory first and only publishes by moving the fully
 * written document into the namespace's objects directory. Providers that do
 * not support document moves fail closed; this class never falls back to writing
 * directly into the visible objects directory.
 *
 * SAF providers differ in their guarantees. A provider move is not advertised by
 * Android as a cross-provider transaction. Callers must still commit catalogue
 * references only after this method returns successfully and must treat a
 * provider error as a failed write. This adapter is not yet connected to the
 * active Vault import/recovery/password-rotation/backup pipeline.
 */
internal class SafVaultEncryptedObjectBackend(
    context: Context,
    private val treeUri: Uri,
    namespace: String,
    private val hasPersistedReadWriteGrant: (ContentResolver, Uri) -> Boolean = { contentResolver, uri ->
        contentResolver.persistedUriPermissions.any {
            it.uri == uri && it.isReadPermission && it.isWritePermission
        }
    }
) : VaultEncryptedObjectBackend {

    private val resolver: ContentResolver = context.applicationContext.contentResolver
    private val namespaceDirectory: String

    init {
        require(DocumentsContract.isTreeUri(treeUri)) {
            "Select a Storage Access Framework folder for Vault storage."
        }
        require(namespace == ORIGINAL_NAMESPACE || namespace == FAKE_NAMESPACE) {
            "Vault storage must use the OriginalVault or FakeVault namespace."
        }
        namespaceDirectory = namespace

        check(hasPersistedReadWriteGrant(resolver, treeUri)) {
            "Vault folder permission is missing. Select the folder again."
        }
    }

    @Synchronized
    override fun createEncryptedObject(
        objectId: String,
        writeEncryptedBytes: (OutputStream) -> Unit
    ): VaultEncryptedObjectBackend.ObjectInfo {
        VaultEncryptedObjectBackend.requireValidObjectId(objectId)
        var pendingDocument: Uri? = null
        var publishedDocument: Uri? = null

        try {
            val pendingDirectory = resolveDirectory("$namespaceDirectory/pending", create = true)
            val objectsDirectory = resolveDirectory("$namespaceDirectory/objects", create = true)
            val objectName = "$objectId$SUFFIX"

            check(findChildren(objectsDirectory, objectName).isEmpty()) {
                "Encrypted Vault object ID already exists."
            }

            // A unique name in a separate directory keeps incomplete data out of
            // listEncryptedObjects(). The final name is retained during the move.
            pendingDocument = DocumentsContract.createDocument(
                resolver,
                pendingDirectory,
                ENCRYPTED_MIME,
                objectName
            ) ?: throw IOException("Storage provider could not create a pending Vault object.")

            resolver.openOutputStream(pendingDocument, "w")?.use { output ->
                writeEncryptedBytes(output)
                output.flush()
            } ?: throw IOException("Storage provider could not write the encrypted Vault object.")

            val expectedSize = querySize(pendingDocument)
                ?: throw IOException("Storage provider could not verify the pending Vault object.")
            if (expectedSize <= 0L) {
                throw IOException("Encrypted Vault object cannot be empty.")
            }

            // Re-check immediately before publication. SAF does not expose a
            // portable atomic create-if-absent primitive; UUID IDs plus the
            // per-instance lock reduce collision risk, and duplicate results
            // are rejected and cleaned up below.
            check(findChildren(objectsDirectory, objectName).isEmpty()) {
                "Encrypted Vault object ID already exists."
            }

            publishedDocument = DocumentsContract.moveDocument(
                resolver,
                pendingDocument,
                pendingDirectory,
                objectsDirectory
            ) ?: throw IOException("Storage provider does not support safe Vault object publication.")

            val matches = findChildren(objectsDirectory, objectName)
            if (matches.size != 1) {
                throw IOException("Vault object publication could not be verified uniquely.")
            }

            val published = matches.single()
            if (documentId(published) != documentId(publishedDocument) ||
                querySize(published) != expectedSize
            ) {
                throw IOException("Published encrypted Vault object failed verification.")
            }

            pendingDocument = null
            publishedDocument = null
            return VaultEncryptedObjectBackend.ObjectInfo(objectId, expectedSize)
        } catch (failure: Exception) {
            // Delete only the document URI created/moved by this operation.
            // Never delete by display name: duplicate names may belong to another
            // document or another Vault session.
            (publishedDocument ?: pendingDocument)?.let { document ->
                runCatching { DocumentsContract.deleteDocument(resolver, document) }
            }
            throw failure
        }
    }

    override fun openEncryptedObject(objectId: String): InputStream {
        VaultEncryptedObjectBackend.requireValidObjectId(objectId)
        val directory = resolveDirectory("$namespaceDirectory/objects", create = false)
        val matches = findChildren(directory, "$objectId$SUFFIX")
        if (matches.size != 1) {
            throw IOException("Encrypted Vault object is missing or ambiguous.")
        }
        return resolver.openInputStream(matches.single())
            ?: throw IOException("Could not open encrypted Vault object.")
    }

    @Synchronized
    override fun deleteEncryptedObject(objectId: String): Boolean {
        VaultEncryptedObjectBackend.requireValidObjectId(objectId)
        val directory = resolveDirectory("$namespaceDirectory/objects", create = false)
        val matches = findChildren(directory, "$objectId$SUFFIX")
        if (matches.isEmpty()) return false
        if (matches.size != 1) {
            throw IOException("Refusing to delete an ambiguous Vault object.")
        }
        if (!DocumentsContract.deleteDocument(resolver, matches.single())) {
            throw IOException("Storage provider could not delete encrypted Vault object.")
        }
        return true
    }

    override fun listEncryptedObjects(): List<VaultEncryptedObjectBackend.ObjectInfo> {
        val directory = resolveDirectory("$namespaceDirectory/objects", create = false)
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(
            treeUri,
            DocumentsContract.getDocumentId(directory)
        )
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            OpenableColumns.DISPLAY_NAME,
            OpenableColumns.SIZE,
            DocumentsContract.Document.COLUMN_MIME_TYPE
        )
        val objects = ArrayList<VaultEncryptedObjectBackend.ObjectInfo>()

        resolver.query(childrenUri, projection, Bundle.EMPTY, null)?.use { cursor ->
            val nameColumn = cursor.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME)
            val sizeColumn = cursor.getColumnIndex(OpenableColumns.SIZE)
            val mimeColumn = cursor.getColumnIndexOrThrow(
                DocumentsContract.Document.COLUMN_MIME_TYPE
            )

            while (cursor.moveToNext()) {
                if (cursor.getString(mimeColumn) ==
                    DocumentsContract.Document.MIME_TYPE_DIR
                ) continue

                val name = cursor.getString(nameColumn) ?: continue
                if (!name.endsWith(SUFFIX)) continue
                val objectId = name.removeSuffix(SUFFIX)
                if (!isCanonicalObjectId(objectId)) continue

                if (sizeColumn < 0 || cursor.isNull(sizeColumn)) {
                    throw IOException("Storage provider did not report an encrypted object size.")
                }
                val size = cursor.getLong(sizeColumn)
                if (size <= 0L) {
                    throw IOException("Invalid encrypted Vault object size.")
                }
                objects += VaultEncryptedObjectBackend.ObjectInfo(objectId, size)
            }
        } ?: throw IOException("Storage provider could not list Vault objects.")

        val duplicateIds = objects.groupingBy { it.objectId }.eachCount().filterValues { it > 1 }
        if (duplicateIds.isNotEmpty()) {
            throw IOException("Storage provider returned duplicate Vault object IDs.")
        }
        return objects.sortedBy { it.objectId }
    }

    private fun resolveDirectory(path: String, create: Boolean): Uri {
        var current = DocumentsContract.buildDocumentUriUsingTree(
            treeUri,
            DocumentsContract.getTreeDocumentId(treeUri)
        )

        path.split('/').forEach { segment ->
            var matches = findChildren(current, segment)
            if (matches.size > 1) {
                throw IOException("Vault storage directory is ambiguous.")
            }
            var child = matches.singleOrNull()

            if (child == null && create) {
                child = DocumentsContract.createDocument(
                    resolver,
                    current,
                    DocumentsContract.Document.MIME_TYPE_DIR,
                    segment
                ) ?: throw IOException("Storage provider could not create Vault directories.")
            }

            current = child ?: throw IOException("Vault storage directory is unavailable.")
            if (queryMimeType(current) != DocumentsContract.Document.MIME_TYPE_DIR) {
                throw IOException("Vault storage path contains a non-directory document.")
            }
        }
        return current
    }

    private fun findChildren(parent: Uri, displayName: String): List<Uri> {
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(
            treeUri,
            DocumentsContract.getDocumentId(parent)
        )
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            OpenableColumns.DISPLAY_NAME
        )
        val matches = ArrayList<Uri>()

        resolver.query(childrenUri, projection, Bundle.EMPTY, null)?.use { cursor ->
            val idColumn = cursor.getColumnIndexOrThrow(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID
            )
            val nameColumn = cursor.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME)

            while (cursor.moveToNext()) {
                if (cursor.getString(nameColumn) == displayName) {
                    matches += DocumentsContract.buildDocumentUriUsingTree(
                        treeUri,
                        cursor.getString(idColumn)
                    )
                }
            }
        } ?: throw IOException("Storage provider could not inspect a Vault directory.")

        return matches
    }

    private fun querySize(document: Uri): Long? =
        queryDocumentValue(document, OpenableColumns.SIZE) { cursor, index ->
            if (cursor.isNull(index)) null else cursor.getLong(index)
        }

    private fun queryMimeType(document: Uri): String? =
        queryDocumentValue(document, DocumentsContract.Document.COLUMN_MIME_TYPE) { cursor, index ->
            cursor.getString(index)
        }

    private fun <T> queryDocumentValue(
        document: Uri,
        column: String,
        read: (android.database.Cursor, Int) -> T
    ): T? {
        resolver.query(document, arrayOf(column), Bundle.EMPTY, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val index = cursor.getColumnIndex(column)
                if (index >= 0) return read(cursor, index)
            }
        } ?: throw IOException("Storage provider could not verify a Vault document.")
        return null
    }

    private fun documentId(uri: Uri): String = DocumentsContract.getDocumentId(uri)

    private fun isCanonicalObjectId(value: String): Boolean = runCatching {
        UUID.fromString(value).toString() == value
    }.getOrDefault(false)

    private companion object {
        const val ORIGINAL_NAMESPACE = "OriginalVault"
        const val FAKE_NAMESPACE = "FakeVault"
        const val SUFFIX = ".vault"
        const val ENCRYPTED_MIME = "application/octet-stream"
    }
}
