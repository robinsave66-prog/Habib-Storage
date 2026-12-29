package com.habib.storage.vault

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class VaultFolderMutationSnapshotTest {
    private fun file(
        id: String,
        folder: String?,
        name: String = "$id.bin",
        objectId: String? = "object-$id"
    ) = VaultCatalogFile(
        fileId = id,
        encryptedName = name,
        encryptedFolder = folder,
        createdAtEpochMillis = 1L,
        originalSizeBytes = 10L,
        encryptedObjectSizeBytes = 20L,
        localEncryptedObjectId = objectId,
        destinations = listOf(
            VaultDestinationCopy(
                accountId = "cloud-account",
                remoteObjectId = "remote-$id",
                status = VaultRemoteCopyStatus.FAILED
            )
        )
    )

    private fun catalog(): VaultCatalog = VaultCatalog(
        files = listOf(file("active-file", "Work/Child")),
        folders = VaultCatalog.DEFAULT_FOLDERS + listOf(
            "Work", "Work/Child", "Work/Other", "Pictures/Album"
        ),
        recycleBin = listOf(
            VaultRecycleBinEntry(
                file = file("deleted-file", "Work/Child"),
                originalFolder = "Work/Child",
                deletedAtEpochMillis = 5L
            )
        )
    )

    @Test
    fun folderRenameSnapshotDoesNotReadLaterComposeDraftChanges() {
        val original = catalog()
        var composeDraft = "  Archive  "
        val request = VaultFolderRenameSnapshot("Work", composeDraft.trim())
        composeDraft = ""

        val updated = request.apply(original)

        assertTrue("Archive" in updated.folders)
        assertTrue("Archive/Child" in updated.folders)
        assertEquals("Work", original.folders.firstOrNull { it == "Work" })
        assertEquals("Archive", request.name)
    }

    @Test
    fun createAndFileRenameSnapshotsKeepCapturedParentNameAndFileId() {
        val original = catalog()
        var parentDraft: String? = "Work"
        var folderDraft = "New child"
        val create = VaultFolderCreateSnapshot(parentDraft, folderDraft.trim())
        parentDraft = null
        folderDraft = ""

        val created = create.apply(original)
        assertTrue("Work/New child" in created.folders)

        var fileIdDraft = "active-file"
        var fileNameDraft = "renamed.bin"
        val rename = VaultFileRenameSnapshot(fileIdDraft, fileNameDraft)
        fileIdDraft = "deleted-file"
        fileNameDraft = ""

        val renamed = rename.apply(original)
        assertEquals("renamed.bin", renamed.files.single().encryptedName)
        assertEquals("active-file", rename.fileId)
        assertEquals("renamed.bin", rename.name)
    }

    @Test
    fun rootAndNestedRenameUpdatesActiveRecycleBinAndOpenNavigationPaths() {
        val original = catalog()
        val rootRequest = VaultFolderRenameSnapshot("Work", "Archive")
        val rootRenamed = rootRequest.apply(original)

        assertEquals("Archive/Child", renamedVaultFolderNavigationPath("Work/Child", rootRequest))
        assertEquals("Archive/Child", rootRenamed.files.single().encryptedFolder)
        val recycled = rootRenamed.recycleBin.single()
        assertEquals("Archive/Child", recycled.originalFolder)
        assertEquals("Archive/Child", recycled.file.encryptedFolder)

        val nestedRequest = VaultFolderRenameSnapshot("Archive/Child", "বাংলা")
        val nestedRenamed = nestedRequest.apply(rootRenamed)
        assertEquals("Archive/বাংলা", nestedRenamed.files.single().encryptedFolder)
        assertEquals("Archive/বাংলা", nestedRenamed.recycleBin.single().originalFolder)
        assertEquals("Archive/বাংলা", nestedRenamed.recycleBin.single().file.encryptedFolder)
        assertEquals("Archive/বাংলা/Sub", renamedVaultFolderNavigationPath(
            "Archive/Child/Sub", nestedRequest
        ))
        assertEquals("Archive/Other", renamedVaultFolderNavigationPath(
            "Archive/Other", nestedRequest
        ))

        val active = nestedRenamed.files.single()
        assertEquals("active-file", active.fileId)
        assertEquals("object-active-file", active.localEncryptedObjectId)
        assertEquals("remote-active-file", active.destinations.single().remoteObjectId)
        assertEquals(original.files.single().destinations, active.destinations)
    }

    @Test
    fun customFolderInsideDefaultFolderCanBeRenamedButDefaultCannot() {
        val original = catalog()
        val updated = VaultCatalogMutations.renameFolder(
            original, "Pictures/Album", "বাংলা অ্যালবাম"
        )
        assertTrue("Pictures/বাংলা অ্যালবাম" in updated.folders)
        assertThrows(IllegalArgumentException::class.java) {
            VaultCatalogMutations.renameFolder(original, "Pictures", "Photos renamed")
        }
    }

    @Test
    fun rejectsEmptyDotSeparatorsNulAndNamesLongerThanEightyCharacters() {
        val original = catalog()
        val invalid = listOf(
            "", "   ", ".", "..", "a/b", "a\\\\b", "a\u0000b", "x".repeat(81)
        )
        invalid.forEach { name ->
            assertThrows("rename should reject <$name>", IllegalArgumentException::class.java) {
                VaultCatalogMutations.renameFolder(original, "Work", name)
            }
            assertThrows("create should reject <$name>", IllegalArgumentException::class.java) {
                VaultCatalogMutations.createFolder(original, null, name)
            }
        }
    }

    @Test
    fun rejectsCaseInsensitiveDuplicatesAndReservedRootDefaultNames() {
        val original = catalog()
        assertThrows(IllegalArgumentException::class.java) {
            VaultCatalogMutations.renameFolder(original, "Work", "pictures")
        }
        assertThrows(IllegalArgumentException::class.java) {
            VaultCatalogMutations.renameFolder(original, "Work/Child", "other")
        }
        assertThrows(IllegalArgumentException::class.java) {
            VaultCatalogMutations.createFolder(original, null, "wOrK")
        }
        assertThrows(IllegalArgumentException::class.java) {
            VaultCatalogMutations.createFolder(original, null, "VIDEOS")
        }
        assertThrows(IllegalArgumentException::class.java) {
            VaultCatalogMutations.createFolder(original, null, "Photos")
        }
        assertThrows(IllegalArgumentException::class.java) {
            VaultCatalogMutations.renameFolder(original, "Work", "Photos")
        }
        assertThrows(IllegalArgumentException::class.java) {
            VaultCatalogMutations.createFolder(original, "Work", "child")
        }
    }

    @Test
    fun acceptsTrimmedBanglaUnicodeNamesForCreateAndRename() {
        val original = catalog()
        val created = VaultCatalogMutations.createFolder(original, "Work", "  নতুন ফোল্ডার  ")
        assertTrue("Work/নতুন ফোল্ডার" in created.folders)
        val renamed = VaultCatalogMutations.renameFolder(original, "Work", "  নথি  ")
        assertTrue("নথি" in renamed.folders)
        val eighty = VaultCatalogMutations.createFolder(original, null, "x".repeat(80))
        assertTrue("x".repeat(80) in eighty.folders)
        assertTrue("নথি/Child" in renamed.folders)
    }

    @Test
    fun failedRenameLeavesOriginalCatalogueAndOpaqueObjectsUntouched() {
        val original = catalog()
        val originalFolders = original.folders.toList()
        val originalActiveFile = original.files.single()
        val originalRecycleEntry = original.recycleBin.single()
        assertThrows(IllegalArgumentException::class.java) {
            VaultCatalogMutations.renameFolder(original, "Work", "Pictures")
        }
        assertEquals(originalFolders, original.folders)
        assertEquals(originalActiveFile, original.files.single())
        assertEquals(originalRecycleEntry.originalFolder, original.recycleBin.single().originalFolder)
        assertEquals(originalRecycleEntry.file.fileId, original.recycleBin.single().file.fileId)
        assertEquals("Work/Child", original.files.single().encryptedFolder)
        assertEquals("object-active-file", original.files.single().localEncryptedObjectId)
        assertEquals("Work/Child", original.recycleBin.single().originalFolder)
    }

    @Test
    fun fakeAndOriginalCatalogueValuesRemainIsolatedDuringRename() {
        val originalVault = catalog()
        val fakeVault = catalog().copy(vaultId = "9a4b4ec4-87f2-4e5b-a1d5-44d96b19d99b")
        assertNotEquals(originalVault.vaultId, fakeVault.vaultId)

        val changedFake = VaultCatalogMutations.renameFolder(fakeVault, "Work", "FakeOnly")

        assertTrue("FakeOnly" in changedFake.folders)
        assertTrue("Work" in originalVault.folders)
        assertTrue("FakeOnly" !in originalVault.folders)
        assertEquals("Work/Child", originalVault.files.single().encryptedFolder)
    }
}
