package com.habib.storage.vault

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files

class LocalVaultRecoveryArchiveTest {
    @Test
    fun roundTripRestoresEncryptedCatalogAndEveryReferencedObject() {
        val root = Files.createTempDirectory("vault-recovery-test").toFile()
        val sourceRoot = File(root, "source")
        val targetRoot = File(root, "target")
        val password = "correct horse".toCharArray()
        val content = "private local document".toByteArray()
        val stored = VaultEncryptedStagedFileStore(File(sourceRoot, "staged"))
            .store(ByteArrayInputStream(content), password.copyOf())
        val catalog = VaultCatalog(
            files = listOf(
                VaultCatalogFile(
                    encryptedName = "notes.txt",
                    encryptedFolder = "Files",
                    encryptedMimeType = "text/plain",
                    createdAtEpochMillis = 10L,
                    originalSizeBytes = content.size.toLong(),
                    encryptedObjectSizeBytes = stored.encryptedSizeBytes,
                    localEncryptedObjectId = stored.objectId
                )
            )
        )
        EncryptedVaultCatalogStore(File(sourceRoot, "catalog.enc")).save(catalog, password.copyOf())

        val archive = ByteArrayOutputStream()
        val exported = LocalVaultRecoveryArchive(sourceRoot, VaultKind.ORIGINAL)
            .export(archive, password.copyOf())
        assertEquals(4, exported.fileCount)

        val restored = LocalVaultRecoveryArchive(targetRoot, VaultKind.ORIGINAL)
            .restore(ByteArrayInputStream(archive.toByteArray()), password.copyOf())
        assertEquals(4, restored.fileCount)

        assertFalse(restored.usedRecoveryCode)
        val recoveredCatalog = EncryptedVaultCatalogStore(File(targetRoot, "catalog.enc"))
            .load(restored.vaultPassphrase.copyOf())
        assertEquals(1, recoveredCatalog.files.size)
        val objectId = recoveredCatalog.files.single().localEncryptedObjectId!!
        val plaintext = ByteArrayOutputStream()
        VaultEncryptedStagedFileStore(File(targetRoot, "staged"))
            .openEncrypted(objectId).use { encrypted ->
                VaultFileCrypto().decrypt(encrypted, plaintext, restored.vaultPassphrase.copyOf())
            }
        assertArrayEquals(content, plaintext.toByteArray())
        restored.vaultPassphrase.fill('\u0000')
        assertTrue(File(targetRoot, "catalog.enc").isFile)
        root.deleteRecursively()
    }

    @Test
    fun recoveryCodeRestoresVaultAndRecoversTheOriginalPassword() {
        val root = Files.createTempDirectory("vault-recovery-code-test").toFile()
        val source = File(root, "source")
        val target = File(root, "target")
        val password = "original-vault-password".toCharArray()
        val content = "recover me".toByteArray()
        val stored = VaultEncryptedStagedFileStore(File(source, "staged"))
            .store(ByteArrayInputStream(content), password.copyOf())
        val catalog = VaultCatalog(
            files = listOf(
                VaultCatalogFile(
                    encryptedName = "recovery.txt",
                    encryptedFolder = "Files",
                    encryptedMimeType = "text/plain",
                    createdAtEpochMillis = 20L,
                    originalSizeBytes = content.size.toLong(),
                    encryptedObjectSizeBytes = stored.encryptedSizeBytes,
                    localEncryptedObjectId = stored.objectId
                )
            )
        )
        EncryptedVaultCatalogStore(File(source, "catalog.enc")).save(catalog, password.copyOf())
        val archive = ByteArrayOutputStream()
        val exported = LocalVaultRecoveryArchive(source, VaultKind.ORIGINAL)
            .export(archive, password.copyOf())

        val restored = LocalVaultRecoveryArchive(target, VaultKind.ORIGINAL)
            .restore(ByteArrayInputStream(archive.toByteArray()), exported.recoveryCode.toCharArray())
        assertTrue(restored.usedRecoveryCode)
        assertArrayEquals(password, restored.vaultPassphrase)
        val reopened = EncryptedVaultCatalogStore(File(target, "catalog.enc"))
            .load(restored.vaultPassphrase.copyOf())
        assertEquals(1, reopened.files.size)
        val recoveredContent = ByteArrayOutputStream()
        VaultEncryptedStagedFileStore(File(target, "staged"))
            .openEncrypted(reopened.files.single().localEncryptedObjectId!!).use { encrypted ->
                VaultFileCrypto().decrypt(encrypted, recoveredContent, restored.vaultPassphrase.copyOf())
            }
        assertArrayEquals(content, recoveredContent.toByteArray())
        restored.vaultPassphrase.fill('\u0000')
        root.deleteRecursively()
    }

    @Test
    fun wrongPasswordDoesNotPublishAnyRecoveredVaultFiles() {
        val root = Files.createTempDirectory("vault-recovery-password-test").toFile()
        val source = File(root, "source")
        val target = File(root, "target")
        val password = "right-password".toCharArray()
        EncryptedVaultCatalogStore(File(source, "catalog.enc")).save(VaultCatalog(), password.copyOf())
        val archive = ByteArrayOutputStream()
        LocalVaultRecoveryArchive(source, VaultKind.ORIGINAL).export(archive, password.copyOf())

        var failed = false
        try {
            LocalVaultRecoveryArchive(target, VaultKind.ORIGINAL)
                .restore(ByteArrayInputStream(archive.toByteArray()), "wrong-password".toCharArray())
        } catch (_: Exception) {
            failed = true
        }
        assertTrue(failed)
        assertFalse(File(target, "catalog.enc").exists())
        assertFalse(File(target, "staged").exists())
        root.deleteRecursively()
    }

    @Test
    fun refusesToOverwriteAnExistingVault() {
        val root = Files.createTempDirectory("vault-recovery-existing-test").toFile()
        val password = "right-password".toCharArray()
        EncryptedVaultCatalogStore(File(root, "catalog.enc")).save(VaultCatalog(), password.copyOf())
        val archive = ByteArrayOutputStream()
        LocalVaultRecoveryArchive(root, VaultKind.ORIGINAL).export(archive, password.copyOf())

        var failed = false
        try {
            LocalVaultRecoveryArchive(root, VaultKind.ORIGINAL)
                .restore(ByteArrayInputStream(archive.toByteArray()), password.copyOf())
        } catch (_: Exception) {
            failed = true
        }
        assertTrue(failed)
        root.deleteRecursively()
    }
}
