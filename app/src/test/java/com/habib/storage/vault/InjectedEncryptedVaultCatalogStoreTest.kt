package com.habib.storage.vault

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files

class InjectedEncryptedVaultCatalogStoreTest {
    @Test
    fun saveAndLoadUseInjectedEncryptedStorageWithoutPublishingToFileAdapter() {
        val directory = Files.createTempDirectory("habib-injected-catalog-store").toFile()
        try {
            val backing = InMemoryEncryptedCatalogStorage()
            val store = EncryptedVaultCatalogStore(
                File(directory, "catalog.enc"),
                VaultFileCrypto(),
                true,
                backing
            )
            val expected = VaultCatalog(
                files = listOf(
                    VaultCatalogFile(
                        fileId = "injected-file",
                        encryptedName = "encrypted-name",
                        createdAtEpochMillis = 42L,
                        originalSizeBytes = 123L,
                        encryptedObjectSizeBytes = 160L
                    )
                )
            )

            store.save(expected, "injected storage test password".toCharArray())

            assertNotNull(backing.committed)
            assertEquals(1, backing.writeCount)
            assertEquals(expected, store.load("injected storage test password".toCharArray()))
            assertEquals(1, backing.openCount)
            assertEquals("catalog.enc.lock", directory.listFiles().orEmpty().single().name)
            assertNull(File(directory, "catalog.enc").takeIf { it.exists() })
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun putFileReadsAndRewritesInjectedStorageWithoutDroppingExistingEntries() {
        val directory = Files.createTempDirectory("habib-injected-catalog-put").toFile()
        try {
            val backing = InMemoryEncryptedCatalogStorage()
            val store = EncryptedVaultCatalogStore(
                File(directory, "catalog.enc"),
                VaultFileCrypto(),
                true,
                backing
            )
            val password = "injected put-file test password"
            val existing = VaultCatalogFile(
                fileId = "existing-file",
                encryptedName = "existing-name",
                createdAtEpochMillis = 10L,
                originalSizeBytes = 20L,
                encryptedObjectSizeBytes = 40L
            )
            val added = VaultCatalogFile(
                fileId = "added-file",
                encryptedName = "added-name",
                createdAtEpochMillis = 30L,
                originalSizeBytes = 50L,
                encryptedObjectSizeBytes = 70L
            )
            store.save(VaultCatalog(files = listOf(existing)), password.toCharArray())

            store.putFile(added, password.toCharArray())

            val loaded = store.load(password.toCharArray())
            assertEquals(listOf(existing, added), loaded.files)
            assertEquals(2, backing.writeCount)
            assertEquals(2, backing.openCount)
            assertNull(File(directory, "catalog.enc").takeIf { it.exists() })
        } finally {
            directory.deleteRecursively()
        }
    }

    private class InMemoryEncryptedCatalogStorage : EncryptedVaultCatalogStorage {
        var committed: ByteArray? = null
            private set
        var openCount = 0
            private set
        var writeCount = 0
            private set

        override fun openCommitted(maxBytes: Int): InputStream? {
            openCount++
            val bytes = committed ?: return null
            require(bytes.size <= maxBytes)
            return ByteArrayInputStream(bytes)
        }

        override fun writeAtomically(writeEncrypted: (OutputStream) -> Unit) {
            val output = ByteArrayOutputStream()
            writeEncrypted(output)
            val next = output.toByteArray()
            check(next.isNotEmpty())
            committed?.fill(0)
            committed = next
            writeCount++
        }
    }
}
