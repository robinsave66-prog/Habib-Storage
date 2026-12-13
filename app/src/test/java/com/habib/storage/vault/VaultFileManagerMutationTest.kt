package com.habib.storage.vault

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class VaultFileManagerMutationTest {
    private fun sampleCatalog(): VaultCatalog {
        val file = VaultCatalogFile(
            fileId = "photo-original",
            encryptedName = "family.jpg",
            encryptedFolder = "Pictures",
            encryptedMimeType = "image/jpeg",
            createdAtEpochMillis = 10L,
            originalSizeBytes = 100L,
            encryptedObjectSizeBytes = 140L,
            localEncryptedObjectId = "shared-encrypted-object"
        )
        return VaultCatalog(files = listOf(file))
    }

    @Test
    fun createsNestedFoldersAndRejectsTraversalOrDuplicates() {
        val root = VaultCatalog()
        val pictures = VaultCatalogMutations.createFolder(root, "Pictures", "Family")
        val nested = VaultCatalogMutations.createFolder(pictures, "Pictures/Family", "2026")
        assertTrue("Pictures/Family/2026" in nested.folders)
        assertThrows(IllegalArgumentException::class.java) {
            VaultCatalogMutations.createFolder(nested, "Pictures", "../escape")
        }
        assertThrows(IllegalArgumentException::class.java) {
            VaultCatalogMutations.createFolder(nested, "Pictures", "Family")
        }
    }

    @Test
    fun movingFileChangesOnlyItsFolderAndKeepsEncryptedObject() {
        val catalog = VaultCatalogMutations.createFolder(sampleCatalog(), "Files", "Archive")
        val moved = VaultCatalogMutations.moveFile(catalog, "photo-original", "Files/Archive")
        val file = moved.files.single()
        assertEquals("Files/Archive", file.encryptedFolder)
        assertEquals("shared-encrypted-object", file.localEncryptedObjectId)
        assertEquals("family.jpg", file.encryptedName)
    }

    @Test
    fun copyingFileCreatesIndependentEntryAndKeepsSharedEncryptedObjectReference() {
        val catalog = VaultCatalogMutations.createFolder(sampleCatalog(), "Pictures", "Favorites")
        val copied = VaultCatalogMutations.copyFile(catalog, "photo-original", "Pictures/Favorites")
        assertEquals(2, copied.files.size)
        val original = copied.files.first { it.fileId == "photo-original" }
        val duplicate = copied.files.first { it.fileId != "photo-original" }
        assertNotEquals(original.fileId, duplicate.fileId)
        assertEquals("shared-encrypted-object", duplicate.localEncryptedObjectId)
        assertEquals("Pictures/Favorites", duplicate.encryptedFolder)
        assertTrue(duplicate.encryptedName.startsWith("family"))
        val afterDeletingOriginalEntry = VaultCatalogMutations.removeLocalEntry(copied, original.fileId)
        assertEquals("shared-encrypted-object", afterDeletingOriginalEntry.files.single().localEncryptedObjectId)
    }

    @Test
    fun requiredFoldersCannotBeDeletedAndNonEmptyFoldersNeedExplicitCleanup() {
        val withFamily = VaultCatalogMutations.createFolder(sampleCatalog(), "Pictures", "Family")
        val catalog = VaultCatalogMutations.moveFile(withFamily, "photo-original", "Pictures/Family")
        assertThrows(IllegalArgumentException::class.java) {
            VaultCatalogMutations.deleteFolder(catalog, "Pictures", true)
        }
        assertThrows(IllegalArgumentException::class.java) {
            VaultCatalogMutations.deleteFolder(catalog, "Pictures/Family", false)
        }
        val withoutFile = VaultCatalogMutations.removeLocalEntry(catalog, "photo-original")
        val empty = VaultCatalogMutations.deleteFolder(withoutFile, "Pictures/Family", false)
        assertTrue("Pictures/Family" !in empty.folders)
        assertTrue(VaultCatalog.DEFAULT_FOLDERS.all { it in empty.folders })
    }

    @Test
    fun encryptedCatalogRoundTripsUserCreatedFolderPaths() {
        val directory = Files.createTempDirectory("vault-folder-schema").toFile()
        try {
            val file = File(directory, "catalog.enc")
            val store = EncryptedVaultCatalogStore(file)
            val catalog = VaultCatalogMutations.createFolder(
                VaultCatalogMutations.createFolder(VaultCatalog(), "Pictures", "Family"),
                "Pictures/Family",
                "2026"
            )
            store.save(catalog, "vault folder test password".toCharArray())
            val restored = store.load("vault folder test password".toCharArray())
            assertEquals(catalog.folders.sorted(), restored.folders.sorted())
            assertEquals(catalog.files, restored.files)
        } finally {
            directory.deleteRecursively()
        }
    }
}
