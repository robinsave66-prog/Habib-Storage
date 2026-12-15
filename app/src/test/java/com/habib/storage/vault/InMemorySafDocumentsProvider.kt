package com.habib.storage.vault

import android.database.Cursor
import android.database.MatrixCursor
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsProvider
import android.provider.OpenableColumns
import java.io.File
import java.io.FileNotFoundException

/** Deterministic DocumentsProvider fixture for SAF backend Robolectric tests. */
class InMemorySafDocumentsProvider : DocumentsProvider() {
    private data class Node(
        val id: String,
        var parentId: String?,
        var name: String,
        var mimeType: String,
        val file: File
    )

    private val nodes = LinkedHashMap<String, Node>()
    private lateinit var root: File
    private var nextId = 1

    override fun onCreate(): Boolean {
        root = File(requireNotNull(context).cacheDir, "saf-provider-test")
        root.mkdirs()
        nodes["root"] = Node("root", null, "Test root", DocumentsContract.Document.MIME_TYPE_DIR, root)
        return true
    }

    override fun queryRoots(projection: Array<out String>?): Cursor {
        val columns = projection ?: arrayOf(
            DocumentsContract.Root.COLUMN_ROOT_ID,
            DocumentsContract.Root.COLUMN_DOCUMENT_ID,
            DocumentsContract.Root.COLUMN_TITLE,
            DocumentsContract.Root.COLUMN_FLAGS,
            DocumentsContract.Root.COLUMN_MIME_TYPES
        )
        return MatrixCursor(columns).apply {
            newRow().apply {
                columns.forEach { column ->
                    add(when (column) {
                        DocumentsContract.Root.COLUMN_ROOT_ID -> "root"
                        DocumentsContract.Root.COLUMN_DOCUMENT_ID -> "root"
                        DocumentsContract.Root.COLUMN_TITLE -> "Test SAF Storage"
                        DocumentsContract.Root.COLUMN_FLAGS -> DocumentsContract.Root.FLAG_SUPPORTS_CREATE
                        DocumentsContract.Root.COLUMN_MIME_TYPES -> "*/*"
                        else -> null
                    })
                }
            }
        }
    }

    override fun isChildDocument(parentDocumentId: String, documentId: String): Boolean {
        if (parentDocumentId == documentId) return nodes.containsKey(documentId)

        var current: String? = nodes[documentId]?.parentId ?: return false
        while (current != null) {
            if (current == parentDocumentId) return true
            current = nodes[current]?.parentId
        }
        return false
    }

    override fun queryDocument(documentId: String, projection: Array<out String>?): Cursor =
        documentCursor(requireNode(documentId), projection)

    override fun queryChildDocuments(
        parentDocumentId: String,
        projection: Array<out String>?,
        sortOrder: String?
    ): Cursor {
        requireNode(parentDocumentId)
        val columns = projection ?: DEFAULT_DOCUMENT_COLUMNS
        return MatrixCursor(columns).apply {
            nodes.values.filter { it.parentId == parentDocumentId }.forEach { node ->
                addDocumentRow(this, columns, node)
            }
        }
    }

    override fun openDocument(
        documentId: String,
        mode: String,
        signal: CancellationSignal?
    ): ParcelFileDescriptor {
        val node = requireNode(documentId)
        if (node.mimeType == DocumentsContract.Document.MIME_TYPE_DIR) {
            throw FileNotFoundException("Cannot open a directory")
        }
        val flags = when (mode) {
            "r" -> ParcelFileDescriptor.MODE_READ_ONLY
            "w", "wt" -> ParcelFileDescriptor.MODE_WRITE_ONLY or
                ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_TRUNCATE
            "rw" -> ParcelFileDescriptor.MODE_READ_WRITE or ParcelFileDescriptor.MODE_CREATE
            else -> throw IllegalArgumentException("Unsupported mode: $mode")
        }
        return ParcelFileDescriptor.open(node.file, flags)
    }

    override fun createDocument(
        parentDocumentId: String,
        mimeType: String,
        displayName: String
    ): String {
        val parent = requireNode(parentDocumentId)
        check(parent.mimeType == DocumentsContract.Document.MIME_TYPE_DIR)
        check(nodes.values.none { it.parentId == parentDocumentId && it.name == displayName }) {
            "Duplicate display name"
        }
        val id = "doc-" + nextId++
        val file = File(root, id)
        if (mimeType == DocumentsContract.Document.MIME_TYPE_DIR) {
            check(file.mkdir())
        } else {
            check(file.createNewFile())
        }
        nodes[id] = Node(id, parentDocumentId, displayName, mimeType, file)
        return id
    }

    override fun deleteDocument(documentId: String) {
        val node = requireNode(documentId)
        check(nodes.values.none { it.parentId == documentId }) { "Directory is not empty" }
        check(node.file.delete())
        nodes.remove(documentId)
    }

    override fun moveDocument(
        sourceDocumentId: String,
        sourceParentDocumentId: String,
        targetParentDocumentId: String
    ): String {
        val node = requireNode(sourceDocumentId)
        check(node.parentId == sourceParentDocumentId)
        val target = requireNode(targetParentDocumentId)
        check(target.mimeType == DocumentsContract.Document.MIME_TYPE_DIR)
        check(nodes.values.none { it.parentId == targetParentDocumentId && it.name == node.name }) {
            "Duplicate display name"
        }
        node.parentId = targetParentDocumentId
        return sourceDocumentId
    }

    private fun documentCursor(node: Node, projection: Array<out String>?): Cursor {
        val columns = projection ?: DEFAULT_DOCUMENT_COLUMNS
        return MatrixCursor(columns).apply { addDocumentRow(this, columns, node) }
    }

    private fun addDocumentRow(cursor: MatrixCursor, columns: Array<out String>, node: Node) {
        cursor.newRow().apply {
            columns.forEach { column ->
                add(when (column) {
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID -> node.id
                    OpenableColumns.DISPLAY_NAME -> node.name
                    DocumentsContract.Document.COLUMN_MIME_TYPE -> node.mimeType
                    OpenableColumns.SIZE -> if (node.mimeType == DocumentsContract.Document.MIME_TYPE_DIR) null else node.file.length()
                    DocumentsContract.Document.COLUMN_FLAGS -> DocumentsContract.Document.FLAG_SUPPORTS_WRITE or
                        DocumentsContract.Document.FLAG_SUPPORTS_DELETE or
                        DocumentsContract.Document.FLAG_SUPPORTS_MOVE
                    DocumentsContract.Document.COLUMN_LAST_MODIFIED -> node.file.lastModified()
                    else -> null
                })
            }
        }
    }

    private fun requireNode(id: String): Node =
        nodes[id] ?: throw FileNotFoundException("Unknown document: $id")

    private companion object {
        val DEFAULT_DOCUMENT_COLUMNS = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            OpenableColumns.DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            OpenableColumns.SIZE,
            DocumentsContract.Document.COLUMN_FLAGS,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED
        )
    }
}
