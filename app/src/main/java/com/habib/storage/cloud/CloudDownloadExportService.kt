package com.habib.storage.cloud

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/**
 * Writes a user-requested download directly into the chosen SAF folder.
 * No intermediate plaintext file is created by the app.
 */
class CloudDownloadExportService(context: Context) {
    private val appContext = context.applicationContext
    private val resolver: ContentResolver = appContext.contentResolver

    fun export(
        treeUri: Uri,
        source: InputStream,
        displayName: String,
        mimeType: String?,
        expectedSizeBytes: Long
    ): Uri = try {
        exportInternal(treeUri, displayName, mimeType, expectedSizeBytes) { destination ->
            source.use { input -> input.copyTo(destination, DEFAULT_BUFFER_SIZE) }
        }
    } finally {
        runCatching { source.close() }
    }

    /**
     * Streams generated content (for example, authenticated decryption) directly
     * into the selected SAF document without creating a plaintext cache file.
     * A failed writer or size check removes the incomplete destination document.
     */
    fun exportGenerated(
        treeUri: Uri,
        displayName: String,
        mimeType: String?,
        expectedSizeBytes: Long,
        subfolderName: String? = null,
        writeContent: (OutputStream) -> Unit
    ): Uri = exportInternal(treeUri, displayName, mimeType, expectedSizeBytes, subfolderName, writeContent)

    private fun exportInternal(
        treeUri: Uri,
        displayName: String,
        mimeType: String?,
        expectedSizeBytes: Long,
        subfolderName: String? = null,
        writeContent: (OutputStream) -> Unit
    ): Uri {
        require(expectedSizeBytes >= 0L) { "The expected file size is invalid." }
        require(DocumentsTree.isTreeUri(treeUri)) { "Choose a valid download folder first." }
        require(appContext.contentResolver.persistedUriPermissions.any {
            it.uri == treeUri && it.isWritePermission && it.isReadPermission
        }) { "The selected folder permission has expired. Choose the folder again." }

        val treeDocumentId = DocumentsContract.getTreeDocumentId(treeUri)
        val rootUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, treeDocumentId)
        val rootMime = resolver.query(
            rootUri,
            arrayOf(DocumentsContract.Document.COLUMN_MIME_TYPE),
            null,
            null,
            null
        )?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }
        require(rootMime == DocumentsContract.Document.MIME_TYPE_DIR) {
            "The selected download location is no longer an accessible folder."
        }

        val destinationParentUri = subfolderName?.let { name ->
            require(name in CloudDownloadFolderPolicy.ALLOWED_FOLDER_NAMES) {
                "The download media folder is not supported."
            }
            resolveOrCreateFolder(treeUri, treeDocumentId, rootUri, name)
        } ?: rootUri
        val destinationParentId = if (destinationParentUri == rootUri) treeDocumentId
            else DocumentsContract.getDocumentId(destinationParentUri)
        val safeName = CloudDownloadFileNamePolicy.safeName(displayName)
        val mime = mimeType?.takeIf(String::isNotBlank) ?: "application/octet-stream"
        val existingNames = queryChildNames(treeUri, destinationParentId)
        val uniqueName = CloudDownloadFileNamePolicy.uniqueName(safeName, existingNames)
        val destinationUri = DocumentsContract.createDocument(resolver, destinationParentUri, mime, uniqueName)
            ?: throw IOException("Android could not create the download in the selected folder.")

        try {
            val output = resolver.openOutputStream(destinationUri, "w")
                ?: throw IOException("Android could not open the selected download destination.")
            val counter = CountingOutputStream(output)
            counter.use(writeContent)
            if (counter.count != expectedSizeBytes) {
                throw IOException("Downloaded file size did not match the verified cloud file size.")
            }
            val actualSize = resolver.query(
                destinationUri,
                arrayOf(OpenableColumns.SIZE),
                null,
                null,
                null
            )?.use { cursor ->
                val column = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (cursor.moveToFirst() && column >= 0 && !cursor.isNull(column)) cursor.getLong(column)
                else -1L
            } ?: -1L
            if (actualSize >= 0L && actualSize != expectedSizeBytes) {
                throw IOException("The saved file size could not be verified.")
            }
            return destinationUri
        } catch (failure: Exception) {
            runCatching { DocumentsContract.deleteDocument(resolver, destinationUri) }
            throw failure
        }
    }

    private fun resolveOrCreateFolder(
        treeUri: Uri,
        parentDocumentId: String,
        parentUri: Uri,
        folderName: String
    ): Uri {
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocumentId)
        var conflictingFile = false
        resolver.query(
            children,
            arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE
            ),
            null,
            null,
            null
        )?.use { cursor ->
            val idColumn = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val nameColumn = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            val mimeColumn = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
            if (idColumn >= 0 && nameColumn >= 0 && mimeColumn >= 0) {
                while (cursor.moveToNext()) {
                    if (cursor.getString(nameColumn) == folderName) {
                        if (cursor.getString(mimeColumn) == DocumentsContract.Document.MIME_TYPE_DIR) {
                            return DocumentsContract.buildDocumentUriUsingTree(treeUri, cursor.getString(idColumn))
                        }
                        conflictingFile = true
                    }
                }
            }
        }
        if (conflictingFile) throw IOException(
            "A file named $folderName already exists in the selected download folder. Rename it and try again."
        )
        return DocumentsContract.createDocument(
            resolver, parentUri, DocumentsContract.Document.MIME_TYPE_DIR, folderName
        ) ?: throw IOException("Android could not create the $folderName download folder.")
    }

    private fun queryChildNames(treeUri: Uri, parentDocumentId: String): Set<String> {
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocumentId)
        val names = linkedSetOf<String>()
        resolver.query(
            children,
            arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
            null,
            null,
            null
        )?.use { cursor ->
            val column = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            if (column >= 0) while (cursor.moveToNext()) {
                cursor.getString(column)?.let(names::add)
            }
        }
        return names
    }

    private class CountingOutputStream(output: OutputStream) : FilterOutputStream(output) {
        var count: Long = 0L
            private set

        override fun write(value: Int) {
            out.write(value)
            count = Math.addExact(count, 1L)
        }

        override fun write(buffer: ByteArray, offset: Int, length: Int) {
            out.write(buffer, offset, length)
            count = Math.addExact(count, length.toLong())
        }
    }

    companion object {
        private const val DEFAULT_BUFFER_SIZE = 64 * 1024
    }
}

/** Maps Telegram plaintext exports into predictable media folders under the chosen SAF root. */
object CloudDownloadFolderPolicy {
    val ALLOWED_FOLDER_NAMES = setOf("Pictures", "Videos", "Audio", "Files")

    fun folderNameFor(mimeType: String?): String = when {
        mimeType?.startsWith("image/", ignoreCase = true) == true -> "Pictures"
        mimeType?.startsWith("video/", ignoreCase = true) == true -> "Videos"
        mimeType?.startsWith("audio/", ignoreCase = true) == true -> "Audio"
        else -> "Files"
    }
}

/** Filename normalization and collision handling for SAF exports. */
object CloudDownloadFileNamePolicy {
    fun safeName(value: String): String {
        val cleaned = value
            .replace(Regex("[\\u0000-\\u001F\\u007F/\\\\:*?\"<>|]"), "_")
            .trim()
            .trim('.')
        require(cleaned.isNotBlank() && cleaned != "." && cleaned != "..") {
            "A valid download file name is required."
        }
        return cleaned.take(MAX_FILE_NAME_LENGTH)
    }

    fun uniqueName(safeName: String, existingNames: Set<String>): String {
        if (safeName !in existingNames) return safeName
        val dot = safeName.lastIndexOf('.')
        val hasExtension = dot > 0
        val base = if (hasExtension) safeName.substring(0, dot) else safeName
        val extension = if (hasExtension) safeName.substring(dot) else ""
        for (suffix in 2..MAX_COLLISION_SUFFIX) {
            val candidate = "$base ($suffix)$extension"
            if (candidate !in existingNames) return candidate
        }
        throw IOException("Could not choose a unique filename in the selected folder.")
    }

    private const val MAX_FILE_NAME_LENGTH = 180
    private const val MAX_COLLISION_SUFFIX = 9999
}
