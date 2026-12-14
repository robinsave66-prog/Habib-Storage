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

            assertNull(storage.readCommitted(1024))
            assertFalse(file.exists())
            assertTrue(directory.listFiles().orEmpty().isEmpty())
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun writesAndReadsCiphertextAndReplacesOnlyAfterTemporaryWriteCompletes() {
        val directory = Files.createTempDirectory("habib-catalog-storage-roundtrip").toFile()
        try {
            val file = File(directory, "catalog.enc")
            val storage = FileEncryptedVaultCatalogStorage(file)
            val first = byteArrayOf(1, 2, 3, 4, 5)
            val second = byteArrayOf(9, 8, 7, 6)

            storage.writeAtomically(first)
            assertArrayEquals(first, storage.readCommitted(64))

            storage.writeAtomically(second)
            assertArrayEquals(second, storage.readCommitted(64))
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

            assertThrows(IOException::class.java) { storage.readCommitted(16) }
            assertThrows(IllegalArgumentException::class.java) { storage.readCommitted(0) }
            assertThrows(IllegalArgumentException::class.java) { storage.readCommitted(-1) }
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun failedWriteToInvalidParentDoesNotReplaceExistingCatalogue() {
        val directory = Files.createTempDirectory("habib-catalog-storage-failure").toFile()
        try {
            val blockingParent = File(directory, "not-a-directory")
            blockingParent.writeText("existing")
            val storage = FileEncryptedVaultCatalogStorage(File(blockingParent, "catalog.enc"))

            assertThrows(IOException::class.java) {
                storage.writeAtomically(byteArrayOf(4, 5, 6))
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

            assertThrows(IllegalArgumentException::class.java) {
                storage.writeAtomically(byteArrayOf())
            }
            assertFalse(file.exists())
        } finally {
            directory.deleteRecursively()
        }
    }
}
