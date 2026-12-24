package com.habib.storage.cloud

import java.io.File
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TelegramCloudUploadCatalogMetadataStoreTest {

    private val context get() = RuntimeEnvironment.getApplication()

    @Test
    fun metadataIsEncryptedAndCanBeRestoredOnlyWithCloudPassword() {
        val directory = File(context.filesDir, "telegram_cloud_upload_staging")
        val store = TelegramCloudUploadCatalogMetadataStore(directory)
        val jobId = UUID.randomUUID().toString()
        val password = "cloud-password-123".toCharArray()
        val path = store.write(
            jobId = jobId,
            displayName = "Private family photo.jpg",
            mimeType = "image/jpeg",
            originalSizeBytes = 9876L,
            password = password,
            contentFingerprint = "c".repeat(64)
        )

        val encrypted = File(path).readBytes()
        try {
            val encoded = String(encrypted, Charsets.ISO_8859_1)
            assertFalse(encoded.contains("Private family photo.jpg"))
            assertFalse(encoded.contains("image/jpeg"))
        } finally {
            encrypted.fill(0)
        }

        val restored = store.read(path, jobId, "cloud-password-123".toCharArray())
        assertEquals("Private family photo.jpg", restored.displayName)
        assertEquals("image/jpeg", restored.mimeType)
        assertEquals(9876L, restored.originalSizeBytes)
        assertEquals("c".repeat(64), restored.contentFingerprint)
        assertThrows(Exception::class.java) {
            store.read(path, jobId, "incorrect-password".toCharArray())
        }
        store.delete(path, jobId)
        assertFalse(File(path).exists())
    }

    @Test
    fun metadataCannotBeReadForAnotherJobOrOutsidePrivateDirectory() {
        val directory = File(context.filesDir, "telegram_cloud_upload_staging")
        val store = TelegramCloudUploadCatalogMetadataStore(directory)
        val jobId = UUID.randomUUID().toString()
        val path = store.write(
            jobId, "report.pdf", "application/pdf", 100L, "cloud-password-123".toCharArray()
        )
        assertThrows(IllegalArgumentException::class.java) {
            store.read(path, UUID.randomUUID().toString(), "cloud-password-123".toCharArray())
        }
        val outside = File(context.cacheDir, "outside.hsc").apply { writeBytes(byteArrayOf(1)) }
        assertThrows(IllegalArgumentException::class.java) {
            store.read(outside.absolutePath, jobId, "cloud-password-123".toCharArray())
        }
    }
}
