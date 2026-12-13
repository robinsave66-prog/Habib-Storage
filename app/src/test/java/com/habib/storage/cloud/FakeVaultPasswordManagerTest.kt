package com.habib.storage.cloud

import com.habib.storage.vault.EncryptedVaultCatalogStore
import com.habib.storage.vault.VaultCatalog
import com.habib.storage.vault.VaultCatalogFile
import com.habib.storage.vault.VaultEncryptedStagedFileStore
import com.habib.storage.vault.VaultFileCrypto
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class FakeVaultPasswordManagerTest {
    @Test
    fun emptyFakeVaultCanChangeAndRecoverItsPassword() {
        val root = Files.createTempDirectory("fake-vault-empty-password").toFile()
        val original = "original vault credential".toCharArray()
        val first = "first fake password".toCharArray()
        val second = "second fake password".toCharArray()
        val third = "third fake password".toCharArray()
        try {
            EncryptedVaultCatalogStore(File(root, "catalog.enc")).save(VaultCatalog(), original.copyOf())
            val manager = FakeVaultPasswordManager(root)
            manager.create(original.copyOf(), first.copyOf())
            manager.change(original.copyOf(), first.copyOf(), second.copyOf())
            manager.recover(original.copyOf(), third.copyOf())
            val fake = EncryptedVaultCatalogStore(File(root, "decoy_catalog.enc"), uploadsAllowedIfNew = false)
                .load(third.copyOf())
            assertTrue(fake.files.isEmpty())
            assertFalse(fake.uploadsAllowed)
            assertThrows(Exception::class.java) {
                EncryptedVaultCatalogStore(File(root, "decoy_catalog.enc"), uploadsAllowedIfNew = false)
                    .load(second.copyOf())
            }
        } finally {
            original.fill('\\u0000')
            first.fill('\\u0000')
            second.fill('\\u0000')
            third.fill('\\u0000')
            root.deleteRecursively()
        }
    }

    @Test
    fun changeAndOriginalPasswordRecoveryReencryptCatalogAndEveryLocalObject() {
        val root = Files.createTempDirectory("fake-vault-password-manager").toFile()
        val original = "original credential 2026".toCharArray()
        val fake = "fake credential before".toCharArray()
        val changed = "fake credential changed".toCharArray()
        val recovered = "fake credential recovered".toCharArray()
        val content = ByteArray(96_321) { (it % 239).toByte() }
        try {
            EncryptedVaultCatalogStore(File(root, "catalog.enc")).save(
                VaultCatalog(uploadsAllowed = true), original.copyOf()
            )
            val manager = FakeVaultPasswordManager(root)
            manager.create(original.copyOf(), fake.copyOf())

            val staged = VaultEncryptedStagedFileStore(File(root, "decoy_staged"))
            val stored = staged.store(ByteArrayInputStream(content), fake.copyOf())
            val fakeStore = EncryptedVaultCatalogStore(File(root, "decoy_catalog.enc"), uploadsAllowedIfNew = false)
            val empty = fakeStore.load(fake.copyOf())
            fakeStore.save(
                empty.copy(files = listOf(
                    VaultCatalogFile(
                        encryptedName = "private-note.bin",
                        encryptedFolder = "Files",
                        encryptedMimeType = "application/octet-stream",
                        createdAtEpochMillis = 100L,
                        originalSizeBytes = stored.originalSizeBytes,
                        encryptedObjectSizeBytes = stored.encryptedSizeBytes,
                        localEncryptedObjectId = stored.objectId
                    )
                )),
                fake.copyOf()
            )

            manager.change(original.copyOf(), fake.copyOf(), changed.copyOf())
            assertThrows(Exception::class.java) { fakeStore.load(fake.copyOf()) }
            val afterChange = fakeStore.load(changed.copyOf())
            assertEquals(1, afterChange.files.size)
            assertFalse(afterChange.uploadsAllowed)

            manager.recover(original.copyOf(), recovered.copyOf())
            assertThrows(Exception::class.java) { fakeStore.load(changed.copyOf()) }
            val afterRecovery = fakeStore.load(recovered.copyOf())
            assertEquals("private-note.bin", afterRecovery.files.single().encryptedName)
            val output = ByteArrayOutputStream()
            staged.openEncrypted(stored.objectId).use { encrypted ->
                VaultFileCrypto().decrypt(encrypted, output, recovered.copyOf())
            }
            assertArrayEquals(content, output.toByteArray())
        } finally {
            original.fill('\u0000')
            fake.fill('\u0000')
            changed.fill('\u0000')
            recovered.fill('\u0000')
            root.deleteRecursively()
        }
    }

    @Test
    fun wrongOriginalPasswordCannotRecoverOrChangeFakeVault() {
        val root = Files.createTempDirectory("fake-vault-wrong-recovery").toFile()
        val original = "original credential".toCharArray()
        val fake = "fake credential".toCharArray()
        try {
            EncryptedVaultCatalogStore(File(root, "catalog.enc")).save(
                VaultCatalog(), original.copyOf()
            )
            val manager = FakeVaultPasswordManager(root)
            manager.create(original.copyOf(), fake.copyOf())

            assertThrows(Exception::class.java) {
                manager.recover("incorrect original".toCharArray(), "replacement fake".toCharArray())
            }
            val catalog = EncryptedVaultCatalogStore(File(root, "decoy_catalog.enc"), uploadsAllowedIfNew = false)
                .load(fake.copyOf())
            assertTrue(catalog.files.isEmpty())
            assertFalse(catalog.uploadsAllowed)
        } finally {
            original.fill('\u0000')
            fake.fill('\u0000')
            root.deleteRecursively()
        }
    }

}
