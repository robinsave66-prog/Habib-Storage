package com.habib.storage

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.documentfile.provider.DocumentFile

internal data class SelectedDocumentFolder(val uri: Uri, val name: String, val files: List<DocumentMediaItem>) {
    val totalBytes: Long get() = sumSelectedDocumentBytes(files.map { it.sizeBytes })
}

internal class DocumentFolderRepository(private val context: Context) {
    private val preferences = context.getSharedPreferences("documents_folder_v1", Context.MODE_PRIVATE)
    fun selectedTreeUri(): Uri? = preferences.getString(KEY_TREE_URI, null)?.let(Uri::parse)

    fun saveTreeUri(uri: Uri, grantFlags: Int = Intent.FLAG_GRANT_READ_URI_PERMISSION): Boolean =
        try {
            // Documents are opened read-only; do not require a write grant from providers.
            context.contentResolver.takePersistableUriPermission(
                uri, grantFlags and Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
            preferences.edit().putString(KEY_TREE_URI, uri.toString()).commit()
        } catch (_: SecurityException) { false } catch (_: IllegalArgumentException) { false }

    fun loadSelectedFolder(): SelectedDocumentFolder? {
        val treeUri = selectedTreeUri() ?: return null
        if (context.contentResolver.persistedUriPermissions.none { it.uri == treeUri && it.isReadPermission }) return null
        return try {
            val root = DocumentFile.fromTreeUri(context, treeUri) ?: return null
            if (!root.exists() || !root.canRead()) return null
            val found = mutableListOf<DocumentMediaItem>()
            collectFiles(root, found, 0)
            SelectedDocumentFolder(treeUri, root.name?.takeIf { it.isNotBlank() } ?: "Selected folder",
                found.sortedByDescending { it.dateModified })
        } catch (_: SecurityException) { null } catch (_: IllegalArgumentException) { null } catch (_: RuntimeException) { null }
    }

    fun selectedFolderBytes(): Long = loadSelectedFolder()?.totalBytes ?: 0L

    private fun collectFiles(directory: DocumentFile, output: MutableList<DocumentMediaItem>, depth: Int) {
        if (depth > MAX_DEPTH) return
        for (child in directory.listFiles()) {
            try {
                if (child.isDirectory) collectFiles(child, output, depth + 1)
                else if (child.isFile) {
                    val name = child.name ?: continue
                    val mime = child.type ?: mimeTypeForDocumentName(name)
                    if (!isSupportedDocumentFile(name, mime)) continue
                    output += DocumentMediaItem(child.uri, name, child.length().coerceAtLeast(0L),
                        child.lastModified().coerceAtLeast(0L) / 1000L, mime ?: "application/octet-stream")
                }
            } catch (_: SecurityException) { /* Skip an entry whose access was revoked. */ }
            catch (_: RuntimeException) { /* Skip malformed provider entries. */ }
        }
    }

    companion object {
        private const val KEY_TREE_URI = "tree_uri"
        private const val MAX_DEPTH = 32
    }
}

internal val SUPPORTED_DOCUMENT_EXTENSIONS = setOf(
    "pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "txt", "csv",
    "zip", "rar", "7z", "rtf", "odt", "ods", "odp"
)
internal fun isSupportedDocumentFile(name: String, mimeType: String?): Boolean {
    val extension = name.substringAfterLast('.', "").lowercase(java.util.Locale.ROOT)
    return extension in SUPPORTED_DOCUMENT_EXTENSIONS || isSupportedDocumentMimeType(mimeType)
}
internal fun sumSelectedDocumentBytes(fileSizes: Iterable<Long>): Long =
    fileSizes.fold(0L) { total, size -> (total + size.coerceAtLeast(0L)).coerceAtLeast(total) }
internal fun mimeTypeForDocumentName(name: String): String? = when (name.substringAfterLast('.', "").lowercase(java.util.Locale.ROOT)) {
    "pdf" -> "application/pdf"
    "doc" -> "application/msword"
    "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
    "xls" -> "application/vnd.ms-excel"
    "xlsx" -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
    "ppt" -> "application/vnd.ms-powerpoint"
    "pptx" -> "application/vnd.openxmlformats-officedocument.presentationml.presentation"
    "txt" -> "text/plain"
    "csv" -> "text/csv"
    "zip" -> "application/zip"
    "rar" -> "application/vnd.rar"
    "7z" -> "application/x-7z-compressed"
    "rtf" -> "application/rtf"
    "odt" -> "application/vnd.oasis.opendocument.text"
    "ods" -> "application/vnd.oasis.opendocument.spreadsheet"
    "odp" -> "application/vnd.oasis.opendocument.presentation"
    else -> null
}
