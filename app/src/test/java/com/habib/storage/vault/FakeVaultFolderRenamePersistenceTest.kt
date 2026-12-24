package com.habib.storage.vault

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FakeVaultFolderRenamePersistenceTest {
    @Test
    fun customFolderRenameIsPreservedAfterFakeCatalogueSaveAndReload() {
        val directory = Files.createTempDirectory("fake-vault-folder-rename").toFile()
        try {
            val originalPassword = "original vault test password".toCharArray()
            val fakePassword = "fake vault test password".toCharArray()
            val originalStore = EncryptedVaultCatalogStore(File(directory, "catalog.enc"))
            val fakeStore = EncryptedVaultCatalogStore(File(directory, "decoy_catalog.enc"))

            val originalCatalog = VaultCatalog(uploadsAllowed = true)
            val fakeCatalog = VaultCatalog(uploadsAllowed = false)
            val withCustomFolder = VaultCatalogMutations.createFolder(
                fakeCatalog,
                parentPath = null,
                name = "New custom folder"
            )
            val renamed = VaultCatalogMutations.renameFolder(
                withCustomFolder,
                path = "New custom folder",
                newName = "Renamed custom folder"
            )

            originalStore.save(originalCatalog, originalPassword.copyOf())
            fakeStore.save(renamed, fakePassword.copyOf())

            val restoredFake = fakeStore.load(fakePassword.copyOf())
            val restoredOriginal = originalStore.load(originalPassword.copyOf())

            assertTrue("Renamed folder must survive encrypted Fake Vault persistence.",
                "Renamed custom folder" in restoredFake.folders)
            assertFalse("Old folder name must not remain after rename.",
                "New custom folder" in restoredFake.folders)
            assertFalse("Fake Vault must remain upload-disabled.", restoredFake.uploadsAllowed)
            assertEquals("Original Vault catalogue must remain unchanged.",
                originalCatalog, restoredOriginal)
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun fakeVaultRenamePreservesUnicodeAndDollarCharacters() {
        val directory = Files.createTempDirectory("fake-vault-folder-special-name").toFile()
        try {
            val password = "fake vault special-name password".toCharArray()
            val store = EncryptedVaultCatalogStore(File(directory, "decoy_catalog.enc"))
            val initial = VaultCatalog(uploadsAllowed = false)
            val created = VaultCatalogMutations.createFolder(initial, null, "English Folder")
            val renamed = VaultCatalogMutations.renameFolder(created, "English Folder", "Family $1 স্মৃতি")
            store.save(renamed, password.copyOf())

            val restored = store.load(password.copyOf())
            assertTrue("Family $1 স্মৃতি" in restored.folders)
            assertFalse("English Folder" in restored.folders)
        } finally {
            directory.deleteRecursively()
        }
    }
}
