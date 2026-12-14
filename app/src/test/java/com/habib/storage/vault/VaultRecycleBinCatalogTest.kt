package com.habib.storage.vault

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class VaultRecycleBinCatalogTest {
    @Test
    fun moveToRecycleBinPersistsEncryptedMetadataWithoutRemovingObjectReference() {
        val directory = Files.createTempDirectory("vault-recycle-bin").toFile()
        try {
            val store = EncryptedVaultCatalogStore(File(directory, "catalog.enc"))
            val original = VaultCatalogFile(
                fileId = "opaque-private-file-id",
                encryptedName = "encrypted-private-name",
                encryptedFolder = "Pictures/Family",
                encryptedMimeType = "encrypted-image-type",
                createdAtEpochMillis = 100L,
                originalSizeBytes = 2_048L,
                encryptedObjectSizeBytes = 2_200L,
                localEncryptedObjectId = "opaque-object-uuid"
            )
            val active = VaultCatalog(
                files = listOf(original),
                folders = VaultCatalog.DEFAULT_FOLDERS + "Pictures/Family"
            )

            val deleted = VaultCatalogMutations.moveToRecycleBin(active, original.fileId, 500L)
            assertTrue(deleted.files.isEmpty())
            assertEquals(1, deleted.recycleBin.size)
            assertEquals("Pictures/Family", deleted.recycleBin.single().originalFolder)
            assertEquals("opaque-object-uuid", deleted.recycleBin.single().file.localEncryptedObjectId)

            store.save(deleted, "recycle bin test passphrase".toCharArray())
            val ciphertext = File(directory, "catalog.enc").readBytes()
            val ciphertextText = String(ciphertext, Charsets.ISO_8859_1)
            assertFalse(ciphertextText.contains("opaque-private-file-id"))
            assertFalse(ciphertextText.contains("opaque-object-uuid"))

            val restored = store.load("recycle bin test passphrase".toCharArray())
            assertEquals(deleted.recycleBin.single().file.fileId, restored.recycleBin.single().file.fileId)
            assertEquals(500L, restored.recycleBin.single().deletedAtEpochMillis)
            assertEquals("Pictures/Family", restored.recycleBin.single().originalFolder)
            assertEquals("opaque-object-uuid", restored.recycleBin.single().file.localEncryptedObjectId)
            ciphertext.fill(0)
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun restoreReturnsEntryToItsOriginalFolderAndRemovesItFromBin() {
        val file = VaultCatalogFile(
            fileId = "restore-me",
            encryptedName = "encrypted-name",
            encryptedFolder = "Videos/Trips",
            createdAtEpochMillis = 1L,
            originalSizeBytes = 10L,
            encryptedObjectSizeBytes = 20L,
            localEncryptedObjectId = "object-restore-me"
        )
        val catalog = VaultCatalog(
            files = emptyList(),
            folders = VaultCatalog.DEFAULT_FOLDERS + "Videos/Trips",
            recycleBin = listOf(VaultRecycleBinEntry(file, "Videos/Trips", 99L))
        )

        val restored = VaultCatalogMutations.restoreFromRecycleBin(catalog, "restore-me")
        assertEquals(1, restored.files.size)
        assertEquals("Videos/Trips", restored.files.single().encryptedFolder)
        assertEquals("object-restore-me", restored.files.single().localEncryptedObjectId)
        assertTrue(restored.recycleBin.isEmpty())
        assertTrue(catalog.files.isEmpty())
        assertEquals(1, catalog.recycleBin.size)
    }

    @Test
    fun restoreUsesFilesFolderWhenOriginalFolderNoLongerExists() {
        val file = VaultCatalogFile(
            fileId = "orphaned-folder-entry",
            encryptedName = "encrypted-name",
            encryptedFolder = "OldFolder",
            createdAtEpochMillis = 1L,
            originalSizeBytes = 10L,
            encryptedObjectSizeBytes = 20L
        )
        val catalog = VaultCatalog(
            recycleBin = listOf(VaultRecycleBinEntry(file, "OldFolder", 2L))
        )

        val restored = VaultCatalogMutations.restoreFromRecycleBin(catalog, file.fileId)
        assertEquals("Files", restored.files.single().encryptedFolder)
        assertTrue(restored.recycleBin.isEmpty())
    }

    @Test
    fun rejectsDuplicateActiveAndRecycleBinIdsAndInvalidDeletionTimes() {
        val file = VaultCatalogFile(
            fileId = "duplicate-id",
            encryptedName = "encrypted-name",
            createdAtEpochMillis = 1L,
            originalSizeBytes = 1L,
            encryptedObjectSizeBytes = 2L
        )
        assertThrows(IllegalArgumentException::class.java) {
            VaultCatalog(
                files = listOf(file),
                recycleBin = listOf(VaultRecycleBinEntry(file, null, 2L))
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            VaultRecycleBinEntry(file, null, -1L)
        }
        assertThrows(IllegalArgumentException::class.java) {
            VaultCatalogMutations.moveToRecycleBin(VaultCatalog(files = listOf(file)), file.fileId, -1L)
        }
    }

    @Test
    fun movingUnknownFileOrRestoringUnknownBinEntryFailsClosed() {
        assertThrows(IllegalArgumentException::class.java) {
            VaultCatalogMutations.moveToRecycleBin(VaultCatalog(), "missing", 1L)
        }
        assertThrows(IllegalArgumentException::class.java) {
            VaultCatalogMutations.restoreFromRecycleBin(VaultCatalog(), "missing")
        }
    }
    @Test
    fun permanentRemovalOnlyReleasesObjectsNoLongerReferencedAnywhereLocally() {
        val activeShared = VaultCatalogFile(
            fileId = "active-copy",
            encryptedName = "active",
            createdAtEpochMillis = 1L,
            originalSizeBytes = 1L,
            encryptedObjectSizeBytes = 2L,
            localEncryptedObjectId = "shared-object"
        )
        val deletedShared = activeShared.copy(fileId = "deleted-copy")
        val deletedUnique = activeShared.copy(fileId = "deleted-unique", localEncryptedObjectId = "unique-object")
        val catalog = VaultCatalog(
            files = listOf(activeShared),
            recycleBin = listOf(
                VaultRecycleBinEntry(deletedShared, null, 2L),
                VaultRecycleBinEntry(deletedUnique, null, 3L)
            )
        )

        val candidates = VaultCatalogMutations.orphanedLocalEncryptedObjectIdsAfterRecycleBinRemoval(
            catalog,
            setOf("deleted-copy", "deleted-unique")
        )
        assertEquals(setOf("unique-object"), candidates)

        val remaining = VaultCatalogMutations.removeFromRecycleBin(catalog, "deleted-unique")
        assertEquals(listOf("deleted-copy"), remaining.recycleBin.map { it.file.fileId })
        assertEquals(setOf("shared-object"), VaultCatalogMutations.orphanedLocalEncryptedObjectIdsAfterRecycleBinRemoval(
            catalog.copy(recycleBin = listOf(VaultRecycleBinEntry(deletedShared, null, 2L))),
            setOf("deleted-copy")
        ))
    }

    @Test
    fun removingUnknownRecycleBinEntryFailsClosed() {
        assertThrows(IllegalArgumentException::class.java) {
            VaultCatalogMutations.removeFromRecycleBin(VaultCatalog(), "missing")
        }
        assertThrows(IllegalArgumentException::class.java) {
            VaultCatalogMutations.orphanedLocalEncryptedObjectIdsAfterRecycleBinRemoval(
                VaultCatalog(),
                setOf("missing")
            )
        }
    }

}
