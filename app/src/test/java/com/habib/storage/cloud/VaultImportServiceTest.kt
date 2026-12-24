package com.habib.storage.cloud

import com.habib.storage.vault.VaultCatalogFile
import com.habib.storage.vault.VaultEncryptedStagedFileStore
import java.io.ByteArrayInputStream
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VaultImportServiceTest {
    private val password = "a sufficiently long vault password"

    @Test
    fun stagesBeforeRegisteringAndPersistsSourceMetadataInsideCatalogEntry() {
        val bytes = byteArrayOf(1, 2, 3, 4, 5)
        var stagedFirst = false
        var registered = false
        val service = VaultImportService(
            stage = { input, _ ->
                assertEquals(bytes.toList(), input.readBytes().toList())
                stagedFirst = true
                VaultEncryptedStagedFileStore.StoredObject("opaque-id", 5L, 64L)
            },
            register = { file, staged, _ ->
                assertTrue(stagedFirst)
                assertEquals("photo.jpg", file.encryptedName)
                assertEquals("image/jpeg", file.encryptedMimeType)
                assertEquals(5L, file.originalSizeBytes)
                assertEquals(64L, file.encryptedObjectSizeBytes)
                assertEquals("opaque-id", staged.objectId)
                registered = true
                file.copy(localEncryptedObjectId = staged.objectId)
            },
            clock = { 1234L }
        )

        val result = service.import(
            ByteArrayInputStream(bytes),
            "photo.jpg",
            "image/jpeg",
            password.toCharArray()
        )

        assertTrue(registered)
        assertEquals(1234L, result.createdAtEpochMillis)
        assertEquals("opaque-id", result.localEncryptedObjectId)
    }

    @Test
    fun preservesCallerSuppliedStableFileIdentityForDuplicateSafeImports() {
        val service = VaultImportService(
            stage = { _, _ -> VaultEncryptedStagedFileStore.StoredObject("stable-object", 4L, 48L) },
            register = { file, staged, _ ->
                assertEquals("stable-cloud-file-id", file.fileId)
                file.copy(localEncryptedObjectId = staged.objectId)
            }
        )

        val imported = service.import(
            source = ByteArrayInputStream(byteArrayOf(1, 2, 3, 4)),
            displayName = "cloud-photo.jpg",
            mimeType = "image/jpeg",
            vaultPassphrase = password.toCharArray(),
            folder = "Pictures",
            fileId = "stable-cloud-file-id"
        )

        assertEquals("stable-cloud-file-id", imported.fileId)
        assertEquals("stable-object", imported.localEncryptedObjectId)
    }

    @Test
    fun failedCatalogueRegistrationDoesNotAttemptToDeleteStagedObject() {
        var staged = false
        val service = VaultImportService(
            stage = { _, _ ->
                staged = true
                VaultEncryptedStagedFileStore.StoredObject("retained-object", 10L, 80L)
            },
            register = { _, _, _ -> throw IOException("catalogue unavailable") }
        )

        try {
            service.import(ByteArrayInputStream(ByteArray(10)), "file.bin", null, password.toCharArray())
            throw AssertionError("Expected import to fail")
        } catch (expected: IOException) {
            assertTrue(staged)
        }
    }

    @Test
    fun rejectsBlankNameBeforeStaging() {
        var stageCalled = false
        val service = VaultImportService(
            stage = { _, _ ->
                stageCalled = true
                VaultEncryptedStagedFileStore.StoredObject("id", 1L, 32L)
            },
            register = { file, _, _ -> file }
        )

        try {
            service.import(ByteArrayInputStream(byteArrayOf(1)), " ", null, password.toCharArray())
            throw AssertionError("Expected validation failure")
        } catch (_: IllegalArgumentException) {
            assertFalse(stageCalled)
        }
    }
}
