package com.habib.storage.cloud

import androidx.test.core.app.ApplicationProvider
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.habib.storage.vault.EncryptedVaultCatalogStore
import com.habib.storage.vault.VaultFileCrypto
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AndroidVaultImportServiceFactoryTest {
    @Test
    fun importUsesNoBackupPrivateStorageAndPersistsEncryptedCatalogueReference() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val service = AndroidVaultImportServiceFactory(context).create()
        val password = "correct horse battery".toCharArray()

        val imported = service.import(
            source = ByteArrayInputStream("private vault import test".toByteArray()),
            displayName = "private-photo.jpg",
            mimeType = "image/jpeg",
            vaultPassphrase = password
        )

        val root = File(context.noBackupFilesDir, "private_vault")
        val stagedDirectory = File(root, "staged")
        val catalogFile = File(root, "catalog.enc")
        assertTrue(root.isDirectory)
        assertTrue(stagedDirectory.isDirectory)
        assertTrue(catalogFile.isFile)
        assertTrue(stagedDirectory.listFiles().orEmpty().any { it.extension == "vault" })
        assertEquals(0, password.count { it != '\u0000' })

        val catalog = EncryptedVaultCatalogStore(catalogFile, VaultFileCrypto())
            .load("correct horse battery".toCharArray())
        val saved = catalog.files.single { it.fileId == imported.fileId }
        assertNotNull(saved.localEncryptedObjectId)
        assertEquals("private-photo.jpg", saved.encryptedName)
        assertEquals("image/jpeg", saved.encryptedMimeType)
        assertEquals(25L, saved.originalSizeBytes)
    }

    @Test
    fun firstOpenCreatesEncryptedVaultAndWrongPasswordCannotOpenIt() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val factory = AndroidVaultImportServiceFactory(context)
        val first = factory.openCatalog("correct horse battery".toCharArray())
        assertTrue(first.files.isEmpty())
        assertTrue(factory.hasVault())

        val reopened = factory.openCatalog("correct horse battery".toCharArray())
        assertTrue(reopened.files.isEmpty())

        try {
            factory.openCatalog("incorrect horse battery".toCharArray())
            fail("Wrong Vault password must not unlock the encrypted catalogue.")
        } catch (_: SecurityException) {
            // Expected: authenticated encryption rejects the wrong password.
        }
    }
    @Test
    fun imagePreviewDecryptsOnlyIntoPrivateCacheAndCanBeDeleted() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val factory = AndroidVaultImportServiceFactory(context)
        val bitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
        val payload = ByteArrayOutputStream().use { output ->
            check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
            output.toByteArray()
        }
        bitmap.recycle()
        val imported = factory.create().import(
            source = ByteArrayInputStream(payload),
            displayName = "private-photo.png",
            mimeType = "image/png",
            vaultPassphrase = "correct horse battery".toCharArray()
        )
        val catalog = factory.openCatalog("correct horse battery".toCharArray())
        val objectId = requireNotNull(catalog.files.single { it.fileId == imported.fileId }.localEncryptedObjectId)

        val preview = factory.decryptImagePreview(objectId, "png", "correct horse battery".toCharArray())
        assertEquals(payload.toList(), preview.readBytes().toList())
        assertEquals(File(context.cacheDir, "private_vault_previews").canonicalFile, preview.parentFile?.canonicalFile)
        assertTrue(preview.isFile)
        assertTrue(preview.extension == "png")
        assertNotNull(BitmapFactory.decodeFile(preview.absolutePath))

        assertTrue(preview.delete())
        assertFalse(preview.exists())
    }


    @Test
    fun videoPreviewDecryptsToPrivateCacheWithVideoExtensionAndCanBeDeleted() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val factory = AndroidVaultImportServiceFactory(context)
        val payload = ByteArray(4096) { (it % 251).toByte() }
        val imported = factory.create().import(
            source = ByteArrayInputStream(payload),
            displayName = "private-clip.mp4",
            mimeType = "video/mp4",
            vaultPassphrase = "correct horse battery".toCharArray()
        )
        val catalog = factory.openCatalog("correct horse battery".toCharArray())
        val objectId = requireNotNull(catalog.files.single { it.fileId == imported.fileId }.localEncryptedObjectId)

        val preview = factory.decryptVideoPreview(objectId, "mp4", "correct horse battery".toCharArray())
        assertEquals(payload.toList(), preview.readBytes().toList())
        assertEquals(File(context.cacheDir, "private_vault_previews").canonicalFile, preview.parentFile?.canonicalFile)
        assertTrue(preview.isFile)
        assertEquals("mp4", preview.extension)

        assertTrue(preview.delete())
        assertFalse(preview.exists())
    }


    @Test
    fun pdfPreviewDecryptsToPrivateCacheAndCanBeDeleted() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val factory = AndroidVaultImportServiceFactory(context)
        val document = android.graphics.pdf.PdfDocument()
        val pageInfo = android.graphics.pdf.PdfDocument.PageInfo.Builder(200, 200, 1).create()
        val page = document.startPage(pageInfo)
        page.canvas.drawText("Private PDF preview", 20f, 40f, android.graphics.Paint())
        document.finishPage(page)
        val payload = ByteArrayOutputStream().use { output ->
            document.writeTo(output)
            output.toByteArray()
        }
        document.close()
        val imported = factory.create().import(
            source = ByteArrayInputStream(payload),
            displayName = "private-document.pdf",
            mimeType = "application/pdf",
            vaultPassphrase = "correct horse battery".toCharArray()
        )
        val catalog = factory.openCatalog("correct horse battery".toCharArray())
        val objectId = requireNotNull(catalog.files.single { it.fileId == imported.fileId }.localEncryptedObjectId)

        val preview = factory.decryptPdfPreview(objectId, "correct horse battery".toCharArray())
        assertEquals(payload.toList(), preview.readBytes().toList())
        assertEquals("pdf", preview.extension)
        assertEquals(File(context.cacheDir, "private_vault_previews").canonicalFile, preview.parentFile?.canonicalFile)
        assertTrue(preview.delete())
        assertFalse(preview.exists())
    }

}
