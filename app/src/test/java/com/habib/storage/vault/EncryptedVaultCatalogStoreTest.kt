package com.habib.storage.vault

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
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
                            lastVerifiedAtEpochMillis = 1_800_000_000_100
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
}
