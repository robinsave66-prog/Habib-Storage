package com.habib.storage.vault

import android.Manifest
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.content.pm.ProviderInfo
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import androidx.test.core.app.ApplicationProvider
import java.io.ByteArrayOutputStream
import java.util.UUID
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SafVaultEncryptedObjectBackendTest {

    private val context: Context
        get() = ApplicationProvider.getApplicationContext()

    @Before
    fun registerDocumentsProvider() {
        // Supply the complete metadata required by DocumentsProvider.attachInfo().
        // The test manifest is not consistently merged into Robolectric's package manager.
        val providerInfo = ProviderInfo().apply {
            authority = AUTHORITY
            exported = true
            readPermission = Manifest.permission.MANAGE_DOCUMENTS
            writePermission = Manifest.permission.MANAGE_DOCUMENTS
            grantUriPermissions = true
        }
        Robolectric.buildContentProvider(InMemorySafDocumentsProvider::class.java)
            .create(providerInfo)
    }

    private val treeUri: Uri
        get() = DocumentsContract.buildTreeDocumentUri(AUTHORITY, ROOT_DOCUMENT_ID)

    private fun backend(namespace: String) : SafVaultEncryptedObjectBackend {
        context.grantUriPermission(
            context.packageName,
            treeUri,
            Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        )
        return SafVaultEncryptedObjectBackend(
        context = context,
        treeUri = treeUri,
        namespace = namespace,
            hasPersistedReadWriteGrant = { _, _ -> true }
        )
    }

    @Test
    fun createsListsOpensAndDeletesEncryptedObject() {
        val backend = backend("OriginalVault")
        val id = UUID.randomUUID().toString()
        val encryptedBytes = byteArrayOf(0x10, 0x20, 0x30, 0x40, 0x50)

        val info = backend.createEncryptedObject(id) { output ->
            output.write(encryptedBytes)
        }

        assertEquals(VaultEncryptedObjectBackend.ObjectInfo(id, encryptedBytes.size.toLong()), info)
        assertEquals(listOf(info), backend.listEncryptedObjects())
        assertArrayEquals(encryptedBytes, backend.openEncryptedObject(id).use { it.readBytes() })
        assertTrue(backend.deleteEncryptedObject(id))
        assertFalse(backend.deleteEncryptedObject(id))
        assertTrue(backend.listEncryptedObjects().isEmpty())
    }

    @Test
    fun keepsOriginalAndFakeVaultObjectsInSeparateNamespaces() {
        val original = backend("OriginalVault")
        val fake = backend("FakeVault")
        val id = UUID.randomUUID().toString()
        val originalBytes = byteArrayOf(1, 2, 3)
        val fakeBytes = byteArrayOf(7, 8, 9, 10)

        original.createEncryptedObject(id) { it.write(originalBytes) }
        fake.createEncryptedObject(id) { it.write(fakeBytes) }

        assertArrayEquals(originalBytes, original.openEncryptedObject(id).use { it.readBytes() })
        assertArrayEquals(fakeBytes, fake.openEncryptedObject(id).use { it.readBytes() })
        assertEquals(listOf(id), original.listEncryptedObjects().map { it.objectId })
        assertEquals(listOf(id), fake.listEncryptedObjects().map { it.objectId })

        original.deleteEncryptedObject(id)
        assertTrue(original.listEncryptedObjects().isEmpty())
        assertArrayEquals(fakeBytes, fake.openEncryptedObject(id).use { it.readBytes() })
    }

    @Test
    fun failedEmptyWriteDoesNotPublishAnObject() {
        val backend = backend("OriginalVault")
        val id = UUID.randomUUID().toString()

        assertThrows(IllegalStateException::class.java) {
            backend.createEncryptedObject(id) { /* deliberately write no bytes */ }
        }

        assertTrue(backend.listEncryptedObjects().isEmpty())
        assertTrue(childrenNamed("OriginalVault/pending", "$id.vault").isEmpty())
    }

    @Test
    fun refusesToOverwriteExistingObject() {
        val backend = backend("OriginalVault")
        val id = UUID.randomUUID().toString()
        val originalBytes = byteArrayOf(11, 12, 13)
        backend.createEncryptedObject(id) { it.write(originalBytes) }

        assertThrows(IllegalStateException::class.java) {
            backend.createEncryptedObject(id) { it.write(byteArrayOf(99)) }
        }

        assertArrayEquals(originalBytes, backend.openEncryptedObject(id).use { it.readBytes() })
        assertEquals(1, backend.listEncryptedObjects().size)
    }

    private fun childrenNamed(directoryPath: String, name: String): List<Uri> {
        var parent = DocumentsContract.buildDocumentUriUsingTree(treeUri, ROOT_DOCUMENT_ID)
        directoryPath.split('/').forEach { segment ->
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(
                treeUri,
                DocumentsContract.getDocumentId(parent)
            )
            val match = context.contentResolver.query(
                children,
                arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, OpenableColumns.DISPLAY_NAME),
                null,
                null,
                null
            )!!.use { cursor ->
                val idColumn = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val nameColumn = cursor.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME)
                var found: Uri? = null
                while (cursor.moveToNext()) {
                    if (cursor.getString(nameColumn) == segment) {
                        found = DocumentsContract.buildDocumentUriUsingTree(
                            treeUri,
                            cursor.getString(idColumn)
                        )
                    }
                }
                found
            } ?: return emptyList()
            parent = match
        }

        val children = DocumentsContract.buildChildDocumentsUriUsingTree(
            treeUri,
            DocumentsContract.getDocumentId(parent)
        )
        return context.contentResolver.query(
            children,
            arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, OpenableColumns.DISPLAY_NAME),
            null,
            null,
            null
        )!!.use { cursor ->
            val idColumn = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val nameColumn = cursor.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME)
            buildList {
                while (cursor.moveToNext()) {
                    if (cursor.getString(nameColumn) == name) {
                        add(
                            DocumentsContract.buildDocumentUriUsingTree(
                                treeUri,
                                cursor.getString(idColumn)
                            )
                        )
                    }
                }
            }
        }
    }

    private companion object {
        const val AUTHORITY = "com.habib.storage.test.documents"
        const val ROOT_DOCUMENT_ID = "root"
    }
}
