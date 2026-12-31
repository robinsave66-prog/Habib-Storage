package com.habib.storage.cloud

import com.habib.storage.vault.EncryptedVaultCatalogStore
import com.habib.storage.vault.VaultCatalog
import com.habib.storage.vault.VaultCatalogFile
import com.habib.storage.vault.VaultDestinationCopy
import com.habib.storage.vault.VaultRecycleBinEntry
import com.habib.storage.vault.VaultRemoteCopyStatus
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

class OriginalVaultPasswordManagerTest {
    @Test
    fun passwordRotationReencryptsCatalogAndEveryReferencedLocalObject() {
        val root = Files.createTempDirectory("original-vault-password-rotation").toFile()
        val oldPassword = "old original password".toCharArray()
        val newPassword = "new original password".toCharArray()
        val content = ByteArray(48_321) { (it % 251).toByte() }
        try {
            val staged = VaultEncryptedStagedFileStore(File(root, "staged"))
            val stored = staged.store(ByteArrayInputStream(content), oldPassword.copyOf())
            val catalogStore = EncryptedVaultCatalogStore(File(root, "catalog.enc"))
            catalogStore.save(
                VaultCatalog(
                    files = listOf(
                        VaultCatalogFile(
                            encryptedName = "rotation-check.bin",
                            encryptedFolder = "Files",
                            encryptedMimeType = "application/octet-stream",
                            createdAtEpochMillis = 123L,
                            originalSizeBytes = stored.originalSizeBytes,
                            encryptedObjectSizeBytes = stored.encryptedSizeBytes,
                            localEncryptedObjectId = stored.objectId
                        )
                    )
                ),
                oldPassword.copyOf()
            )
            val beforeObject = File(root, "staged/${stored.objectId}.vault").readBytes()

            OriginalVaultPasswordManager(root).change(oldPassword.copyOf(), newPassword.copyOf())

            assertThrows(Exception::class.java) { catalogStore.load(oldPassword.copyOf()) }
            val changedCatalog = catalogStore.load(newPassword.copyOf())
            assertEquals("rotation-check.bin", changedCatalog.files.single().encryptedName)
            val afterObject = File(root, "staged/${stored.objectId}.vault").readBytes()
            assertTrue(!beforeObject.contentEquals(afterObject))
            val output = ByteArrayOutputStream()
            staged.openEncrypted(stored.objectId).use { encrypted ->
                VaultFileCrypto().decrypt(encrypted, output, newPassword.copyOf())
            }
            assertArrayEquals(content, output.toByteArray())
            beforeObject.fill(0)
            afterObject.fill(0)
        } finally {
            oldPassword.fill('\u0000')
            newPassword.fill('\u0000')
            root.deleteRecursively()
        }
    }
    @Test
    fun passwordRotationIsBlockedWhenRecycleBinContainsRemoteBackupsOrPendingUploads() {
        val root = Files.createTempDirectory("original-vault-recycle-bin-password-rotation").toFile()
        val oldPassword = "old original password".toCharArray()
        val newPassword = "new original password".toCharArray()
        try {
            val catalogStore = EncryptedVaultCatalogStore(File(root, "catalog.enc"))
            catalogStore.save(
                VaultCatalog(
                    recycleBin = listOf(
                        VaultRecycleBinEntry(
                            file = VaultCatalogFile(
                                encryptedName = "deleted-verified.bin",
                                createdAtEpochMillis = 10L,
                                originalSizeBytes = 100L,
                                encryptedObjectSizeBytes = 116L,
                                destinations = listOf(
                                    VaultDestinationCopy(
                                        accountId = "telegram-account",
                                        remoteObjectId = "remote-copy-1",
                                        status = VaultRemoteCopyStatus.VERIFIED,
                                        actualRemoteSizeBytes = 116L,
                                        lastVerifiedAtEpochMillis = 20L
                                    )
                                )
                            ),
                            originalFolder = "Files",
                            deletedAtEpochMillis = 30L
                        ),
                        VaultRecycleBinEntry(
                            file = VaultCatalogFile(
                                encryptedName = "deleted-pending.bin",
                                createdAtEpochMillis = 11L,
                                originalSizeBytes = 200L,
                                encryptedObjectSizeBytes = 216L,
                                destinations = listOf(
                                    VaultDestinationCopy(
                                        accountId = "drive-account",
                                        remoteObjectId = null,
                                        status = VaultRemoteCopyStatus.QUEUED
                                    )
                                )
                            ),
                            originalFolder = "Files",
                            deletedAtEpochMillis = 31L
                        )
                    )
                ),
                oldPassword.copyOf()
            )

            val failure = assertThrows(IllegalStateException::class.java) {
                OriginalVaultPasswordManager(root).change(oldPassword.copyOf(), newPassword.copyOf())
            }

            assertTrue(failure.message.orEmpty().contains("Recycle Bin"))
            assertEquals(2, catalogStore.load(oldPassword.copyOf()).recycleBin.size)
            assertThrows(Exception::class.java) { catalogStore.load(newPassword.copyOf()) }
        } finally {
            oldPassword.fill('\u0000')
            newPassword.fill('\u0000')
            root.deleteRecursively()
        }
    }

    @Test
    fun originalPasswordRotationRejectsFakeVaultCredentialAndPreservesBothVaults() {
        val root = Files.createTempDirectory("original-vault-fake-password-collision").toFile()
        val original = "original vault credential".toCharArray()
        val fake = "separate fake vault password".toCharArray()
        try {
            EncryptedVaultCatalogStore(File(root, "catalog.enc")).save(VaultCatalog(), original.copyOf())
            EncryptedVaultCatalogStore(File(root, "decoy_catalog.enc"), uploadsAllowedIfNew = false)
                .save(VaultCatalog(uploadsAllowed = false), fake.copyOf())

            val failure = assertThrows(IllegalArgumentException::class.java) {
                OriginalVaultPasswordManager(root).change(original.copyOf(), fake.copyOf())
            }

            assertTrue(failure.message.orEmpty().contains("This password cannot be used for Private Vault."))
            assertTrue(EncryptedVaultCatalogStore(File(root, "catalog.enc")).load(original.copyOf()).uploadsAllowed)
            assertFalse(EncryptedVaultCatalogStore(File(root, "decoy_catalog.enc"), uploadsAllowedIfNew = false)
                .load(fake.copyOf()).uploadsAllowed)
        } finally {
            original.fill('\u0000')
            fake.fill('\u0000')
            root.deleteRecursively()
        }
    }

}
