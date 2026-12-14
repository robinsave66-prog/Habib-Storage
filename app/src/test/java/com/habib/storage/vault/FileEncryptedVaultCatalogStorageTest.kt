package com.habib.storage.vault

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files

class FileEncryptedVaultCatalogStorageTest {
    @Test
    fun absentCatalogueReturnsNullWithoutCreatingFiles() {
        val directory = Files.createTempDirectory("habib-catalog-storage-absent").toFile()
        try {
            val file = File(directory, "catalog.enc")
            val storage = FileEncryptedVaultCatalogStorage(file)

            assertNull(storage.openCommitted(1024))
            assertFalse(file.exists())
            assertTrue(directory.listFiles().orEmpty().isEmpty())
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun streamsCiphertextAndAtomicallyReplacesPreviousGeneration() {
        val directory = Files.createTempDirectory("habib-catalog-storage-roundtrip").toFile()
        try {
            val file = File(directory, "catalog.enc")
            val storage = FileEncryptedVaultCatalogStorage(file)
            val first = byteArrayOf(1, 2, 3, 4, 5)
            val second = byteArrayOf(9, 8, 7, 6)

            storage.writeAtomically { it.write(first) }
            storage.openCommitted(64)!!.use { assertArrayEquals(first, it.readBytes()) }

            storage.writeAtomically { it.write(second) }
            storage.openCommitted(64)!!.use { assertArrayEquals(second, it.readBytes()) }
            assertFalse(File(directory, "catalog.enc.tmp").exists())
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun rejectsOversizedReadAndInvalidBounds() {
        val directory = Files.createTempDirectory("habib-catalog-storage-bounds").toFile()
        try {
            val file = File(directory, "catalog.enc")
            file.writeBytes(ByteArray(17) { it.toByte() })
            val storage = FileEncryptedVaultCatalogStorage(file)

            assertThrows(IOException::class.java) {
                storage.openCommitted(16)!!.use { it.readBytes() }
            }
            assertThrows(IllegalArgumentException::class.java) { storage.openCommitted(0) }
            assertThrows(IllegalArgumentException::class.java) { storage.openCommitted(-1) }
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun failedWriteToInvalidParentDoesNotPublishCatalogue() {
        val directory = Files.createTempDirectory("habib-catalog-storage-failure").toFile()
        try {
            val blockingParent = File(directory, "not-a-directory")
            blockingParent.writeText("existing")
            val storage = FileEncryptedVaultCatalogStorage(File(blockingParent, "catalog.enc"))

            assertThrows(IOException::class.java) {
                storage.writeAtomically { it.write(byteArrayOf(4, 5, 6)) }
            }
            assertTrue(blockingParent.isFile)
            assertFalse(File(directory, "catalog.enc").exists())
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun rejectsEmptyCiphertextInsteadOfPublishingAnEmptyCatalogue() {
        val directory = Files.createTempDirectory("habib-catalog-storage-empty").toFile()
        try {
            val file = File(directory, "catalog.enc")
            val storage = FileEncryptedVaultCatalogStorage(file)

            assertThrows(IOException::class.java) {
                storage.writeAtomically { /* no ciphertext written */ }
            }
            assertFalse(file.exists())
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun interruptedWriteKeepsPreviouslyCommittedCatalogueAndCleansTemporaryFile() {
        val directory = Files.createTempDirectory("habib-catalog-storage-interrupt").toFile()
        try {
            val file = File(directory, "catalog.enc")
            val storage = FileEncryptedVaultCatalogStorage(file)
            val committed = byteArrayOf(11, 12, 13)

            storage.writeAtomically { it.write(committed) }
            assertThrows(IllegalStateException::class.java) {
                storage.writeAtomically {
                    it.write(byteArrayOf(90, 91))
                    throw IllegalStateException("simulated interrupted writer")
                }
            }

            storage.openCommitted(64)!!.use { assertArrayEquals(committed, it.readBytes()) }
            assertFalse(File(directory, "catalog.enc.tmp").exists())
        } finally {
            directory.deleteRecursively()
        }
    }
}
