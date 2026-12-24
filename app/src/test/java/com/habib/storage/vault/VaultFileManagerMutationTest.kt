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
    fun movingActiveEntryDeletesObjectOnlyWhenNoActiveOrRecycleBinReferenceRemains() {
        val original = sampleCatalog()
        assertEquals(setOf("shared-encrypted-object"),
            VaultCatalogMutations.orphanedLocalEncryptedObjectIdsAfterActiveRemoval(original, "photo-original"))
        val activeShared = original.copy(files = original.files + original.files.single().copy(fileId = "second-active"))
        assertTrue(VaultCatalogMutations.orphanedLocalEncryptedObjectIdsAfterActiveRemoval(activeShared, "photo-original").isEmpty())
        val recycledShared = original.copy(recycleBin = listOf(
            VaultRecycleBinEntry(original.files.single().copy(fileId = "recycled-photo"), "Pictures", 40L)))
        assertTrue(VaultCatalogMutations.orphanedLocalEncryptedObjectIdsAfterActiveRemoval(recycledShared, "photo-original").isEmpty())
    }

    @Test
    fun movingActiveEntryWithoutLocalObjectDoesNotDeleteAndMissingEntryFails() {
        val withoutLocalObject = sampleCatalog().copy(files = listOf(sampleCatalog().files.single().copy(localEncryptedObjectId = null)))
        assertTrue(VaultCatalogMutations.orphanedLocalEncryptedObjectIdsAfterActiveRemoval(withoutLocalObject, "photo-original").isEmpty())
        assertThrows(IllegalArgumentException::class.java) {
            VaultCatalogMutations.orphanedLocalEncryptedObjectIdsAfterActiveRemoval(withoutLocalObject, "missing")
        }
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
    fun renamingFolderUpdatesNestedPathsActiveFilesAndRecycleBinRestoreLocation() {
        val root = VaultCatalogMutations.createFolder(VaultCatalog(), "Pictures", "Family")
        val nested = VaultCatalogMutations.createFolder(root, "Pictures/Family", "2026")
        val file = sampleCatalog().files.single().copy(encryptedFolder = "Pictures/Family/2026")
        val recycled = VaultRecycleBinEntry(file.copy(fileId = "recycled-photo"), "Pictures/Family/2026", 50L)
        val catalog = nested.copy(files = listOf(file), recycleBin = listOf(recycled))

        val renamed = VaultCatalogMutations.renameFolder(catalog, "Pictures/Family", "Memories")

        assertTrue("Pictures/Memories" in renamed.folders)
        assertTrue("Pictures/Memories/2026" in renamed.folders)
        assertTrue("Pictures/Family" !in renamed.folders)
        assertEquals("Pictures/Memories/2026", renamed.files.single().encryptedFolder)
        assertEquals("Pictures/Memories/2026", renamed.recycleBin.single().originalFolder)
        assertEquals("Pictures/Memories/2026", renamed.recycleBin.single().file.encryptedFolder)
        assertEquals("shared-encrypted-object", renamed.files.single().localEncryptedObjectId)
    }

    @Test
    fun renamingFolderPreservesUnicodeAndReplacementSymbolsInEveryNestedPath() {
        val root = VaultCatalogMutations.createFolder(VaultCatalog(), "Pictures", "Family")
        val nested = VaultCatalogMutations.createFolder(root, "Pictures/Family", "2026")
        val file = sampleCatalog().files.single().copy(encryptedFolder = "Pictures/Family/2026")
        val catalog = nested.copy(files = listOf(file))

        val renamed = VaultCatalogMutations.renameFolder(catalog, "Pictures/Family", "স্মৃতি $1")

        assertTrue("Pictures/স্মৃতি $1" in renamed.folders)
        assertTrue("Pictures/স্মৃতি $1/2026" in renamed.folders)
        assertEquals("Pictures/স্মৃতি $1/2026", renamed.files.single().encryptedFolder)
    }

    @Test
    fun renamingFolderRejectsRequiredFoldersMissingFoldersAndSiblingDuplicates() {
        val root = VaultCatalogMutations.createFolder(VaultCatalog(), "Pictures", "Family")
        val withSibling = VaultCatalogMutations.createFolder(root, "Pictures", "Friends")
        assertThrows(IllegalArgumentException::class.java) {
            VaultCatalogMutations.renameFolder(withSibling, "Pictures", "Photos")
        }
        assertThrows(IllegalArgumentException::class.java) {
            VaultCatalogMutations.renameFolder(withSibling, "Pictures/Family", "friends")
        }
        assertThrows(IllegalArgumentException::class.java) {
            VaultCatalogMutations.renameFolder(withSibling, "Pictures/Family", "../escape")
        }
        assertThrows(IllegalArgumentException::class.java) {
            VaultCatalogMutations.renameFolder(withSibling, "Missing", "New")
        }
    }

    @Test
    fun renamingFolderToItsCurrentNameIsAnIdempotentNoOp() {
        val catalog = VaultCatalogMutations.createFolder(VaultCatalog(), "Pictures", "Family")
        assertEquals(catalog, VaultCatalogMutations.renameFolder(catalog, "Pictures/Family", "Family"))
    }

    @Test
    fun deletingFolderTreeRemovesOnlyEmptyFoldersAndBlocksActiveOrRecycledFiles() {
        val root = VaultCatalogMutations.createFolder(VaultCatalog(), "Pictures", "Family")
        val nested = VaultCatalogMutations.createFolder(root, "Pictures/Family", "2026")
        val emptyTree = VaultCatalogMutations.deleteFolder(nested, "Pictures/Family", true)
        assertTrue("Pictures/Family" !in emptyTree.folders)
        assertTrue("Pictures/Family/2026" !in emptyTree.folders)

        val withActiveFile = nested.copy(files = listOf(
            sampleCatalog().files.single().copy(encryptedFolder = "Pictures/Family/2026")
        ))
        assertThrows(IllegalArgumentException::class.java) {
            VaultCatalogMutations.deleteFolder(withActiveFile, "Pictures/Family", true)
        }

        val withRecycledFile = nested.copy(recycleBin = listOf(
            VaultRecycleBinEntry(
                sampleCatalog().files.single().copy(encryptedFolder = "Pictures/Family/2026"),
                "Pictures/Family/2026",
                100L
            )
        ))
        assertThrows(IllegalArgumentException::class.java) {
            VaultCatalogMutations.deleteFolder(withRecycledFile, "Pictures/Family", true)
        }
    }

    @Test
    fun renamingFileChangesOnlyItsEncryptedCatalogNameAndRejectsDuplicates() {
        val catalog = sampleCatalog()
        val renamed = VaultCatalogMutations.renameFile(catalog, "photo-original", "holiday.png")
        val file = renamed.files.single()
        assertEquals("holiday.png", file.encryptedName)
        assertEquals("Pictures", file.encryptedFolder)
        assertEquals("shared-encrypted-object", file.localEncryptedObjectId)
        assertEquals("photo-original", file.fileId)
    }

    @Test
    fun renamingFileRejectsBlankPathLikeAndDuplicateNames() {
        val sample = sampleCatalog()
        val catalog = sample.copy(files = sample.files + sample.files.single().copy(
            fileId = "other-file", encryptedName = "other.jpg"
        ))
        assertThrows(IllegalArgumentException::class.java) {
            VaultCatalogMutations.renameFile(catalog, "photo-original", " ")
        }
        assertThrows(IllegalArgumentException::class.java) {
            VaultCatalogMutations.renameFile(catalog, "photo-original", "../outside.jpg")
        }
        assertThrows(IllegalArgumentException::class.java) {
            VaultCatalogMutations.renameFile(catalog, "photo-original", "OTHER.JPG")
        }
    }

    @Test
    fun recycleBinDeleteRetainsEncryptedObjectAndCloudCopyMetadata() {
        val file = sampleCatalog().files.single().copy(
            destinations = listOf(VaultDestinationCopy(
                accountId = "cloud-1",
                remoteObjectId = "remote-1",
                status = VaultRemoteCopyStatus.VERIFIED,
                actualRemoteSizeBytes = 100L,
                lastVerifiedAtEpochMillis = 20L
            ))
        )
        val deleted = VaultCatalogMutations.moveToRecycleBin(VaultCatalog(files = listOf(file)), file.fileId, 30L)
        assertTrue(deleted.files.isEmpty())
        assertEquals(file, deleted.recycleBin.single().file)
        assertEquals("shared-encrypted-object", deleted.recycleBin.single().file.localEncryptedObjectId)
        assertEquals("remote-1", deleted.recycleBin.single().file.destinations.single().remoteObjectId)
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
