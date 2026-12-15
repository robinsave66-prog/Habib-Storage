package com.habib.storage.vault

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files

class VaultEncryptedStagedFileStoreTest {
    @Test
    fun storesEncryptedBytesWithOpaqueNameAndRoundTripsPlaintext() {
        val directory = Files.createTempDirectory("habib-staged-vault").toFile()
        try {
            val store = VaultEncryptedStagedFileStore(directory)
            val original = "private photo bytes".toByteArray()
            val password = "staged file vault password".toCharArray()
            val stored = store.store(ByteArrayInputStream(original), password)

            assertEquals(original.size.toLong(), stored.originalSizeBytes)
            assertTrue(stored.encryptedSizeBytes > stored.originalSizeBytes)
            assertTrue(password.all { it == '\u0000' })
            val files = directory.listFiles()!!.toList()
            assertEquals(1, files.size)
            assertTrue(files.single().name.endsWith(".vault"))
            assertFalse(files.single().name.contains("private"))
            assertFalse(files.single().readBytes().contentEquals(original))

            val restored = ByteArrayOutputStream()
            VaultFileCrypto().decrypt(
                store.openEncrypted(stored.objectId),
                restored,
                "staged file vault password".toCharArray()
            )
            assertArrayEquals(original, restored.toByteArray())
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun importsRemoteEncryptedObjectByteForByteAfterPasswordAuthentication() {
        val directory = Files.createTempDirectory("habib-staged-remote-import").toFile()
        try {
            val plaintext = "encrypted Telegram backup bytes".toByteArray()
            val encrypted = ByteArrayOutputStream()
            VaultFileCrypto().encrypt(
                ByteArrayInputStream(plaintext),
                encrypted,
                "remote import vault password".toCharArray()
            )
            val encryptedBytes = encrypted.toByteArray()
            val password = "remote import vault password".toCharArray()
            val stored = VaultEncryptedStagedFileStore(directory).importEncrypted(
                ByteArrayInputStream(encryptedBytes),
                encryptedBytes.size.toLong(),
                password
            )

            assertEquals(plaintext.size.toLong(), stored.originalSizeBytes)
            assertEquals(encryptedBytes.size.toLong(), stored.encryptedSizeBytes)
            assertTrue(password.all { it == '\\u0000' })
            assertArrayEquals(encryptedBytes, File(directory, "${stored.objectId}.vault").readBytes())

            val restored = ByteArrayOutputStream()
            VaultFileCrypto().decrypt(
                VaultEncryptedStagedFileStore(directory).openEncrypted(stored.objectId),
                restored,
                "remote import vault password".toCharArray()
            )
            assertArrayEquals(plaintext, restored.toByteArray())
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun rejectsWrongPasswordOrRemoteSizeWithoutPublishingEncryptedObject() {
        val directory = Files.createTempDirectory("habib-staged-remote-reject").toFile()
        try {
            val encrypted = ByteArrayOutputStream()
            VaultFileCrypto().encrypt(
                ByteArrayInputStream(byteArrayOf(4, 5, 6)),
                encrypted,
                "remote import vault password".toCharArray()
            )
            val bytes = encrypted.toByteArray()
            val store = VaultEncryptedStagedFileStore(directory)

            val wrongPassword = "incorrect remote import password".toCharArray()
            assertThrows(SecurityException::class.java) {
                store.importEncrypted(ByteArrayInputStream(bytes), bytes.size.toLong(), wrongPassword)
            }
            assertTrue(wrongPassword.all { it == '\\u0000' })
            assertEquals(0, directory.listFiles()!!.size)

            assertThrows(IllegalArgumentException::class.java) {
                store.importEncrypted(
                    ByteArrayInputStream(bytes),
                    bytes.size.toLong() + 1L,
                    "remote import vault password".toCharArray()
                )
            }
            assertEquals(0, directory.listFiles()!!.size)
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun failedEncryptionDoesNotPublishPartialObjectAndClearsPassword() {
        val directory = Files.createTempDirectory("habib-staged-failure").toFile()
        try {
            val password = "short".toCharArray()
            assertThrows(IllegalArgumentException::class.java) {
                VaultEncryptedStagedFileStore(directory).store(ByteArrayInputStream(byteArrayOf(1, 2)), password)
            }
            assertTrue(password.all { it == '\u0000' })
            assertEquals(0, directory.listFiles()!!.size)
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun localObjectIsRetainedUntilEverySelectedDestinationIsVerified() {
        val directory = Files.createTempDirectory("habib-staged-release").toFile()
        try {
            val store = VaultEncryptedStagedFileStore(directory)
            val stored = store.store(
                ByteArrayInputStream(byteArrayOf(1, 2, 3)),
                "release test vault password".toCharArray()
            )
            val verified = VaultDestinationCopy(
                accountId = "telegram-1",
                remoteObjectId = "remote-1",
                status = VaultRemoteCopyStatus.VERIFIED,
                uploadedBytes = 100,
                actualRemoteSizeBytes = 100,
                lastVerifiedAtEpochMillis = 10
            )
            assertThrows(IllegalArgumentException::class.java) {
                store.releaseAfterVerifiedCopies(stored.objectId, setOf("telegram-1", "drive-1"), listOf(verified))
            }
            assertTrue(File(directory, "${stored.objectId}.vault").exists())

            val failed = VaultDestinationCopy(
                accountId = "drive-1",
                remoteObjectId = null,
                status = VaultRemoteCopyStatus.FAILED
            )
            assertThrows(IllegalArgumentException::class.java) {
                store.releaseAfterVerifiedCopies(stored.objectId, setOf("telegram-1", "drive-1"), listOf(verified, failed))
            }
            assertTrue(File(directory, "${stored.objectId}.vault").exists())

            val verifiedDrive = verified.copy(
                accountId = "drive-1",
                remoteObjectId = "remote-drive",
                actualRemoteSizeBytes = 100,
                lastVerifiedAtEpochMillis = 11
            )
            assertEquals(
                VaultEncryptedStagedFileStore.ReleaseResult.DELETED,
                store.releaseAfterVerifiedCopies(stored.objectId, setOf("telegram-1", "drive-1"), listOf(verified, verifiedDrive))
            )
            assertFalse(File(directory, "${stored.objectId}.vault").exists())
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun rejectsTraversalAndInvalidObjectIds() {
        val directory = Files.createTempDirectory("habib-staged-path").toFile()
        try {
            val store = VaultEncryptedStagedFileStore(directory)
            assertThrows(IllegalArgumentException::class.java) { store.openEncrypted("../outside") }
            assertThrows(IllegalArgumentException::class.java) {
                store.releaseAfterVerifiedCopies("../outside", setOf("drive"), emptyList())
            }
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun refusesToReleaseWhenNoDestinationWasSelected() {
        val directory = Files.createTempDirectory("habib-staged-empty-selection").toFile()
        try {
            val store = VaultEncryptedStagedFileStore(directory)
            val stored = store.store(
                ByteArrayInputStream(byteArrayOf(9)),
                "empty selection vault password".toCharArray()
            )
            assertThrows(IllegalArgumentException::class.java) {
                store.releaseAfterVerifiedCopies(stored.objectId, emptySet(), emptyList())
            }
            assertTrue(File(directory, "${stored.objectId}.vault").exists())
        } finally {
            directory.deleteRecursively()
        }
    }
}
