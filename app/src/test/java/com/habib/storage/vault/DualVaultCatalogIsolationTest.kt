package com.habib.storage.vault

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class DualVaultCatalogIsolationTest {
    @Test
    fun originalAndFakeCataloguesAreIndependentAndRequireTheirOwnPasswords() {
        val directory = Files.createTempDirectory("dual-vault-isolation").toFile()
        try {
            val originalPassword = "original vault password".toCharArray()
            val fakePassword = "different fake password".toCharArray()
            val originalStore = EncryptedVaultCatalogStore(File(directory, "catalog.enc"))
            val fakeStore = EncryptedVaultCatalogStore(File(directory, "decoy_catalog.enc"))

            val originalEntry = VaultCatalogFile(
                fileId = "original-entry",
                encryptedName = "original-secret.jpg",
                createdAtEpochMillis = 10L,
                originalSizeBytes = 100L,
                encryptedObjectSizeBytes = 140L
            )
            val fakeEntry = VaultCatalogFile(
                fileId = "fake-entry",
                encryptedName = "decoy-photo.jpg",
                createdAtEpochMillis = 20L,
                originalSizeBytes = 200L,
                encryptedObjectSizeBytes = 240L
            )

            originalStore.save(VaultCatalog(files = listOf(originalEntry)), originalPassword.copyOf())
            fakeStore.save(VaultCatalog(files = listOf(fakeEntry)), fakePassword.copyOf())

            assertEquals("original-entry", originalStore.load(originalPassword.copyOf()).files.single().fileId)
            assertEquals("fake-entry", fakeStore.load(fakePassword.copyOf()).files.single().fileId)
            assertThrows(Exception::class.java) { originalStore.load(fakePassword.copyOf()) }
            assertThrows(Exception::class.java) { fakeStore.load(originalPassword.copyOf()) }
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun fakeCatalogueStartsWithItsOwnEmptyRequiredFolders() {
        val directory = Files.createTempDirectory("dual-vault-empty").toFile()
        try {
            val fakeStore = EncryptedVaultCatalogStore(File(directory, "decoy_catalog.enc"))
            fakeStore.save(VaultCatalog(), "fake-only password".toCharArray())

            val fake = fakeStore.load("fake-only password".toCharArray())
            assertEquals(emptyList<VaultCatalogFile>(), fake.files)
            assertEquals(VaultCatalog.DEFAULT_FOLDERS.toSet(), fake.folders.toSet())
        } finally {
            directory.deleteRecursively()
        }
    }
}
