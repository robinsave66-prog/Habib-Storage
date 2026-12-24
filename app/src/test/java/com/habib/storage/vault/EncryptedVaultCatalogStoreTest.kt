package com.habib.storage.vault

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files

class EncryptedVaultCatalogStoreTest {
    @Test
    fun persistsEncryptedCatalogueAndRestoresIndependentDestinationCopies() {
        val directory = Files.createTempDirectory("habib-vault-catalog").toFile()
        val file = File(directory, "real.catalog")
        val store = EncryptedVaultCatalogStore(file)
        val secretName = "private-family-video-name.mp4"
        val catalog = VaultCatalog(
            listOf(
                VaultCatalogFile(
                    fileId = "opaque-file-1",
                    encryptedName = "enc-name-blob",
                    encryptedFolder = "enc-folder-blob",
                    encryptedMimeType = "enc-mime-blob",
                    createdAtEpochMillis = 1_800_000_000_000,
                    originalSizeBytes = 12_345,
                    encryptedObjectSizeBytes = 12_500,
                    contentFingerprintHmac = ByteArray(32) { it.toByte() },
                    destinations = listOf(
                        VaultDestinationCopy(
                            accountId = "telegram-account-1",
                            remoteObjectId = "opaque-remote-1",
                            status = VaultRemoteCopyStatus.VERIFIED,
                            uploadedBytes = 12_500,
                            actualRemoteSizeBytes = 12_500,
                            lastVerifiedAtEpochMillis = 1_800_000_000_100,
                            accountGeneration = 3L
                        ),
                        VaultDestinationCopy(
                            accountId = "drive-account-1",
                            remoteObjectId = null,
                            status = VaultRemoteCopyStatus.FAILED,
                            uploadedBytes = 3_000,
                            lastErrorCode = "NETWORK"
                        )
                    )
                )
            )
        )

        store.save(catalog, "a long enough vault passphrase".toCharArray())
        val raw = file.readBytes()
        assertFalse(String(raw, Charsets.ISO_8859_1).contains(secretName))
        assertFalse(String(raw, Charsets.ISO_8859_1).contains("telegram-account-1"))
        assertFalse(String(raw, Charsets.ISO_8859_1).contains("opaque-file-1"))

        val restored = store.load("a long enough vault passphrase".toCharArray())
        assertEquals(catalog.files.single().fileId, restored.files.single().fileId)
        assertEquals(catalog.files.single().destinations, restored.files.single().destinations)
        assertEquals(3L, restored.files.single().destinations.first().accountGeneration)
        assertTrue(catalog.files.single().contentFingerprintHmac!!.contentEquals(
            restored.files.single().contentFingerprintHmac!!
        ))
        assertEquals(
            listOf(VaultDestinationUsage("telegram-account-1", 1, 12_500)),
            VaultCatalogUsage.byDestination(restored)
        )
        assertTrue(VaultCatalogUsage.byDestination(restored).none { it.accountId == "drive-account-1" })

        assertThrows(Exception::class.java) {
            store.load("a different long vault passphrase".toCharArray())
        }
        raw.fill(0)
        directory.deleteRecursively()
    }

    @Test
    fun passphraseIsClearedWhenLoadOrSaveFailsBeforeCryptoRuns() {
        val directory = Files.createTempDirectory("habib-vault-catalog-cleanup").toFile()
        val blockingParent = File(directory, "not-a-directory")
        blockingParent.writeText("block")
        val savePassphrase = "long enough test passphrase".toCharArray()
        assertThrows(Exception::class.java) {
            EncryptedVaultCatalogStore(File(blockingParent, "catalog.bin"))
                .save(VaultCatalog(), savePassphrase)
        }
        assertTrue(savePassphrase.all { it == 0.toChar() })

        val loadPassphrase = "another long enough passphrase".toCharArray()
        val missingParentPassphrase = "missing parent passphrase".toCharArray()
        assertThrows(Exception::class.java) {
            EncryptedVaultCatalogStore(File(File(directory, "missing"), "catalog.bin"))
                .load(missingParentPassphrase)
        }
        assertTrue(missingParentPassphrase.all { it == 0.toChar() })

        val corruptFile = File(directory, "corrupt.catalog")
        corruptFile.writeBytes(byteArrayOf(1, 2, 3, 4))
        assertThrows(Exception::class.java) {
            EncryptedVaultCatalogStore(corruptFile).load(loadPassphrase)
        }
        assertTrue(loadPassphrase.all { it == 0.toChar() })
        directory.deleteRecursively()
    }

    @Test
    fun missingCatalogueBlocksMutationsInsteadOfCreatingAnEmptyCatalogue() {
        val directory = Files.createTempDirectory("habib-vault-catalog-missing-mutation").toFile()
        try {
            val catalogueFile = File(directory, "catalog.bin")
            val store = EncryptedVaultCatalogStore(catalogueFile)
            val password = "missing catalogue mutation password"

            assertThrows(IOException::class.java) {
                store.update(password.toCharArray()) { it.copy(files = emptyList()) }
            }
            assertFalse(catalogueFile.exists())

            val file = VaultCatalogFile(
                fileId = "must-not-be-written",
                encryptedName = "encrypted-name",
                createdAtEpochMillis = 1L,
                originalSizeBytes = 10L,
                encryptedObjectSizeBytes = 20L
            )
            assertThrows(IOException::class.java) {
                store.putFile(file, password.toCharArray())
            }
            assertFalse(catalogueFile.exists())
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun confirmedDeleteRemovesOnlyTheSelectedRemoteCopy() {
        val file = VaultCatalogFile(
            fileId = "local-original",
            encryptedName = "encrypted-name",
            createdAtEpochMillis = 10,
            originalSizeBytes = 100,
            encryptedObjectSizeBytes = 120,
            destinations = listOf(
                VaultDestinationCopy("telegram-1", "remote-1", VaultRemoteCopyStatus.VERIFIED,
                    120, 120, 20),
                VaultDestinationCopy("telegram-2", "remote-2", VaultRemoteCopyStatus.VERIFIED,
                    120, 120, 21)
            )
        )
        val original = VaultCatalog(listOf(file))
        val afterDelete = VaultCatalogMutations.removeConfirmedRemoteCopy(
            original, "local-original", "telegram-1"
        )
        assertEquals(2, original.files.single().destinations.size)
        assertEquals(listOf("telegram-2"), afterDelete.files.single().destinations.map { it.accountId })
        assertEquals(listOf(VaultDestinationUsage("telegram-2", 1, 120)),
            VaultCatalogUsage.byDestination(afterDelete))
        assertEquals(1, afterDelete.files.size) // the local encrypted original remains
    }

    @Test
    fun rejectsTamperedTruncatedAndTrailingCatalogueBytes() {
        val directory = Files.createTempDirectory("habib-vault-catalog-integrity").toFile()
        val file = File(directory, "integrity.catalog")
        val store = EncryptedVaultCatalogStore(file)
        val catalog = VaultCatalog(
            listOf(VaultCatalogFile(
                fileId = "integrity-file",
                encryptedName = "encrypted-name",
                createdAtEpochMillis = 1,
                originalSizeBytes = 32,
                encryptedObjectSizeBytes = 48
            ))
        )
        val password = "integrity test passphrase".toCharArray()
        store.save(catalog, password)
        val original = file.readBytes()

        val tampered = original.copyOf().also { it[it.lastIndex] = (it.last().toInt() xor 0x01).toByte() }
        file.writeBytes(tampered)
        assertThrows(Exception::class.java) {
            store.load("integrity test passphrase".toCharArray())
        }

        file.writeBytes(original.copyOf(original.size - 1))
        assertThrows(Exception::class.java) {
            store.load("integrity test passphrase".toCharArray())
        }

        file.writeBytes(original + byteArrayOf(0x55))
        assertThrows(Exception::class.java) {
            store.load("integrity test passphrase".toCharArray())
        }

        original.fill(0)
        tampered.fill(0)
        directory.deleteRecursively()
    }

    @Test
    fun realAndDecoyCataloguesRemainCryptographicallySeparate() {
        val directory = Files.createTempDirectory("habib-vault-catalog-separation").toFile()
        val realStore = EncryptedVaultCatalogStore(File(directory, "real.catalog"))
        val decoyStore = EncryptedVaultCatalogStore(File(directory, "decoy.catalog"))
        val real = VaultCatalog(listOf(VaultCatalogFile(
            fileId = "real-only-id",
            encryptedName = "real-encrypted-name",
            createdAtEpochMillis = 1,
            originalSizeBytes = 100,
            encryptedObjectSizeBytes = 120
        )))
        val decoy = VaultCatalog(listOf(VaultCatalogFile(
            fileId = "decoy-only-id",
            encryptedName = "decoy-encrypted-name",
            createdAtEpochMillis = 2,
            originalSizeBytes = 20,
            encryptedObjectSizeBytes = 40
        )))
        realStore.save(real, "real vault passphrase long".toCharArray())
        decoyStore.save(decoy, "decoy vault passphrase long".toCharArray())

        assertEquals("real-only-id", realStore.load("real vault passphrase long".toCharArray()).files.single().fileId)
        assertEquals("decoy-only-id", decoyStore.load("decoy vault passphrase long".toCharArray()).files.single().fileId)
        assertThrows(Exception::class.java) {
            realStore.load("decoy vault passphrase long".toCharArray())
        }
        assertThrows(Exception::class.java) {
            decoyStore.load("real vault passphrase long".toCharArray())
        }
        directory.deleteRecursively()
    }

    @Test
    fun concurrentStoreInstancesDoNotCorruptTheCatalogue() {
        val directory = Files.createTempDirectory("habib-vault-catalog-concurrent").toFile()
        val file = File(directory, "shared.catalog")
        val first = EncryptedVaultCatalogStore(file)
        val second = EncryptedVaultCatalogStore(file)
        val start = java.util.concurrent.CountDownLatch(1)
        val executor = java.util.concurrent.Executors.newFixedThreadPool(2)
        try {
            val tasks = listOf(first, second).mapIndexed { index, store ->
                executor.submit {
                    start.await()
                    repeat(3) { iteration ->
                        val entry = VaultCatalogFile(
                            fileId = "writer-$index-$iteration",
                            encryptedName = "encrypted-$index-$iteration",
                            createdAtEpochMillis = index.toLong() * 10 + iteration,
                            originalSizeBytes = 10,
                            encryptedObjectSizeBytes = 20
                        )
                        store.save(VaultCatalog(listOf(entry)), "shared catalogue password".toCharArray())
                    }
                }
            }
            start.countDown()
            tasks.forEach { it.get() }
            val restored = first.load("shared catalogue password".toCharArray())
            assertEquals(1, restored.files.size)
            assertTrue(restored.files.single().fileId.startsWith("writer-"))
        } finally {
            executor.shutdownNow()
            directory.deleteRecursively()
        }
    }

    @Test
    fun concurrentMetadataRenameAndBackupUpdatePreserveBothChanges() {
        val directory = Files.createTempDirectory("habib-vault-catalog-read-modify-write").toFile()
        val file = File(directory, "shared.catalog")
        val first = EncryptedVaultCatalogStore(file)
        val second = EncryptedVaultCatalogStore(file)
        val password = "atomic catalogue mutation password"
        val original = VaultCatalogFile(
            fileId = "shared-file",
            encryptedName = "before.pdf",
            createdAtEpochMillis = 1L,
            originalSizeBytes = 100L,
            encryptedObjectSizeBytes = 140L
        )
        first.save(VaultCatalog(files = listOf(original)), password.toCharArray())

        val mutationEntered = java.util.concurrent.CountDownLatch(1)
        val releaseRename = java.util.concurrent.CountDownLatch(1)
        val backupStarted = java.util.concurrent.CountDownLatch(1)
        val executor = java.util.concurrent.Executors.newFixedThreadPool(2)
        try {
            val rename = executor.submit {
                first.update(password.toCharArray()) { latest ->
                    mutationEntered.countDown()
                    releaseRename.await()
                    VaultCatalogMutations.renameFile(latest, "shared-file", "renamed.pdf")
                }
            }
            mutationEntered.await()
            val backup = executor.submit {
                backupStarted.countDown()
                second.update(password.toCharArray()) { latest ->
                    latest.copy(files = latest.files.map { entry ->
                        if (entry.fileId == "shared-file") entry.copy(
                            destinations = listOf(
                                VaultDestinationCopy(
                                    accountId = "telegram-account",
                                    remoteObjectId = "100:200",
                                    status = VaultRemoteCopyStatus.VERIFIED,
                                    uploadedBytes = 140L,
                                    actualRemoteSizeBytes = 140L,
                                    lastVerifiedAtEpochMillis = 2L
                                )
                            )
                        ) else entry
                    })
                }
            }
            backupStarted.await()
            releaseRename.countDown()
            rename.get()
            backup.get()

            val saved = first.load(password.toCharArray()).files.single()
            assertEquals("renamed.pdf", saved.encryptedName)
            assertEquals("telegram-account", saved.destinations.single().accountId)
            assertEquals(VaultRemoteCopyStatus.VERIFIED, saved.destinations.single().status)
        } finally {
            releaseRename.countDown()
            executor.shutdownNow()
            directory.deleteRecursively()
        }
    }

    @Test
    fun rejectsDuplicateFileAndDestinationIdentifiers() {
        val copy = VaultDestinationCopy("tg-1", null, VaultRemoteCopyStatus.QUEUED)
        assertThrows(IllegalArgumentException::class.java) {
            VaultCatalog(
                listOf(
                    VaultCatalogFile(fileId = "same", encryptedName = "a", createdAtEpochMillis = 0,
                        originalSizeBytes = 0, encryptedObjectSizeBytes = 0),
                    VaultCatalogFile(fileId = "same", encryptedName = "b", createdAtEpochMillis = 0,
                        originalSizeBytes = 0, encryptedObjectSizeBytes = 0)
                )
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            VaultCatalogFile(
                fileId = "one", encryptedName = "a", createdAtEpochMillis = 0,
                originalSizeBytes = 0, encryptedObjectSizeBytes = 0,
                destinations = listOf(copy, copy)
            )
        }
    }

    @Test
    fun persistsOpaqueLocalEncryptedObjectReferenceInEncryptedCatalogue() {
        val directory = Files.createTempDirectory("habib-vault-local-object").toFile()
        try {
            val store = EncryptedVaultCatalogStore(File(directory, "catalog.bin"))
            val entry = VaultCatalogFile(
                fileId = "vault-file-id",
                encryptedName = "encrypted-display-name",
                createdAtEpochMillis = 10L,
                originalSizeBytes = 100L,
                encryptedObjectSizeBytes = 140L,
                localEncryptedObjectId = "opaque-local-object-uuid"
            )
            store.save(VaultCatalog(listOf(entry)), "local object test passphrase".toCharArray())
            val restored = store.load("local object test passphrase".toCharArray())
            assertEquals("opaque-local-object-uuid", restored.files.single().localEncryptedObjectId)
        } finally {
            directory.deleteRecursively()
        }
    }
}
