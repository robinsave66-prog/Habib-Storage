package com.habib.storage.vault

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.UUID

class VaultEncryptedStagedFileBackendTest {

    @Test
    fun createsListsOpensAndDeletesOpaqueEncryptedObjects() {
        val directory = Files.createTempDirectory("habib-object-backend").toFile()
        try {
            val backend = VaultEncryptedStagedFileBackend(directory)
            val id = UUID.randomUUID().toString()
            val ciphertext = byteArrayOf(9, 8, 7, 6, 5)

            val info = backend.createEncryptedObject(id) { it.write(ciphertext) }
            assertEquals(id, info.objectId)
            assertEquals(ciphertext.size.toLong(), info.encryptedSizeBytes)
            assertEquals(listOf(info), backend.listEncryptedObjects())

            val restored = ByteArrayOutputStream()
            backend.openEncryptedObject(id).use { it.copyTo(restored) }
            assertArrayEquals(ciphertext, restored.toByteArray())

            assertTrue(backend.deleteEncryptedObject(id))
            assertFalse(backend.deleteEncryptedObject(id))
            assertTrue(backend.listEncryptedObjects().isEmpty())
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun failedWriteRemovesTemporaryObjectAndDoesNotPublishPartialBytes() {
        val directory = Files.createTempDirectory("habib-object-backend-failure").toFile()
        try {
            val backend = VaultEncryptedStagedFileBackend(directory)
            val id = UUID.randomUUID().toString()
            assertThrows(IOException::class.java) {
                backend.createEncryptedObject(id) { output ->
                    output.write(byteArrayOf(1, 2, 3))
                    throw IOException("simulated provider failure")
                }
            }
            assertTrue(directory.listFiles().orEmpty().isEmpty())
            assertTrue(backend.listEncryptedObjects().isEmpty())
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun rejectsEmptyObjectsInvalidIdsAndExistingIdsWithoutOverwriting() {
        val directory = Files.createTempDirectory("habib-object-backend-validation").toFile()
        try {
            val backend = VaultEncryptedStagedFileBackend(directory)
            assertThrows(IllegalArgumentException::class.java) {
                backend.createEncryptedObject("../escape") { it.write(1) }
            }
            val id = UUID.randomUUID().toString()
            assertThrows(IllegalArgumentException::class.java) {
                backend.createEncryptedObject(id) { }
            }
            assertTrue(directory.listFiles().orEmpty().isEmpty())

            val original = byteArrayOf(4, 5, 6)
            backend.createEncryptedObject(id) { it.write(original) }
            assertThrows(IOException::class.java) {
                backend.createEncryptedObject(id) { it.write(byteArrayOf(0, 0, 0)) }
            }
            val actual = backend.openEncryptedObject(id).use { it.readBytes() }
            assertArrayEquals(original, actual)
            assertEquals(1, directory.listFiles().orEmpty().size)
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun rejectsUnsafeSymlinkedStorageDirectory() {
        val parent = Files.createTempDirectory("habib-object-backend-symlink").toFile()
        val target = File(parent, "target").apply { mkdirs() }
        val link = File(parent, "link")
        try {
            Files.createSymbolicLink(link.toPath(), target.toPath())
            val backend = VaultEncryptedStagedFileBackend(link)
            assertThrows(IOException::class.java) {
                backend.createEncryptedObject(UUID.randomUUID().toString()) { it.write(1) }
            }
        } finally {
            parent.deleteRecursively()
        }
    }
}
