package com.habib.storage.cloud

import com.habib.storage.vault.VaultCatalog
import com.habib.storage.vault.VaultCatalogFile
import com.habib.storage.vault.VaultDestinationCopy
import com.habib.storage.vault.VaultRecycleBinEntry
import com.habib.storage.vault.VaultRemoteCopyStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TelegramVaultManifestSnapshotTest {
    @Test
    fun snapshotContainsOnlyVerifiedCopiesForSelectedAccountAndNoLocalObjectIds() {
        val selected = VaultCatalogFile(
            fileId = "file-selected",
            encryptedName = "private-photo.jpg",
            encryptedFolder = "Pictures",
            createdAtEpochMillis = 10L,
            originalSizeBytes = 100L,
            encryptedObjectSizeBytes = 160L,
            destinations = listOf(
                verifiedCopy("telegram-A", "100:200", 160L),
                verifiedCopy("telegram-B", "300:400", 160L)
            ),
            localEncryptedObjectId = "local-stage-1"
        )
        val otherAccountOnly = VaultCatalogFile(
            fileId = "file-other",
            encryptedName = "private-video.mp4",
            createdAtEpochMillis = 11L,
            originalSizeBytes = 200L,
            encryptedObjectSizeBytes = 260L,
            destinations = listOf(verifiedCopy("telegram-B", "300:401", 260L)),
            localEncryptedObjectId = "local-stage-2"
        )
        val unverified = VaultCatalogFile(
            fileId = "file-pending",
            encryptedName = "pending.pdf",
            createdAtEpochMillis = 12L,
            originalSizeBytes = 300L,
            encryptedObjectSizeBytes = 360L,
            destinations = listOf(
                VaultDestinationCopy("telegram-A", null, VaultRemoteCopyStatus.UPLOADING)
            ),
            localEncryptedObjectId = "local-stage-3"
        )
        val deleted = VaultCatalogFile(
            fileId = "file-deleted",
            encryptedName = "deleted.png",
            createdAtEpochMillis = 13L,
            originalSizeBytes = 400L,
            encryptedObjectSizeBytes = 460L,
            destinations = listOf(verifiedCopy("telegram-A", "100:202", 460L)),
            localEncryptedObjectId = "local-stage-4"
        )
        val catalog = VaultCatalog(
            files = listOf(selected, otherAccountOnly, unverified),
            recycleBin = listOf(VaultRecycleBinEntry(deleted, "Pictures", 20L))
        )

        val snapshot = TelegramVaultManifestSnapshot.forAccount(catalog, "telegram-A")

        assertEquals(listOf("file-selected"), snapshot.files.map { it.fileId })
        assertEquals(listOf("telegram-A"), snapshot.files.single().destinations.map { it.accountId })
        assertEquals("100:200", snapshot.files.single().destinations.single().remoteObjectId)
        assertNull(snapshot.files.single().localEncryptedObjectId)
        assertEquals(listOf("file-deleted"), snapshot.recycleBin.map { it.file.fileId })
        assertNull(snapshot.recycleBin.single().file.localEncryptedObjectId)
        assertEquals("Pictures", snapshot.recycleBin.single().originalFolder)
        assertEquals(20L, snapshot.recycleBin.single().deletedAtEpochMillis)
        assertEquals(catalog.folders, snapshot.folders)
        assertTrue(snapshot.uploadsAllowed)
    }

    @Test
    fun remoteManifestMergeRestoresOtherDevicesFilesAndKeepsVerifiedReplica() {
        val localOnly = VaultCatalogFile(
            fileId = "phone-a-file",
            encryptedName = "from-phone-a.jpg",
            createdAtEpochMillis = 10L,
            originalSizeBytes = 100L,
            encryptedObjectSizeBytes = 160L,
            destinations = listOf(verifiedCopy("telegram-A", "100:200", 160L))
        )
        val sharedLocal = VaultCatalogFile(
            fileId = "shared-file",
            encryptedName = "shared.jpg",
            createdAtEpochMillis = 11L,
            originalSizeBytes = 110L,
            encryptedObjectSizeBytes = 170L,
            destinations = listOf(
                VaultDestinationCopy("telegram-A", null, VaultRemoteCopyStatus.FAILED)
            )
        )
        val remoteOnly = VaultCatalogFile(
            fileId = "phone-b-file",
            encryptedName = "from-phone-b.jpg",
            createdAtEpochMillis = 12L,
            originalSizeBytes = 120L,
            encryptedObjectSizeBytes = 180L,
            destinations = listOf(verifiedCopy("telegram-A", "100:202", 180L))
        )
        val sharedRemote = sharedLocal.copy(
            destinations = listOf(verifiedCopy("telegram-A", "100:201", 170L))
        )
        val localCatalog = VaultCatalog(files = listOf(localOnly, sharedLocal))
        val remoteCatalog = VaultCatalog(
            files = listOf(remoteOnly, sharedRemote),
            folders = VaultCatalog.DEFAULT_FOLDERS + "Trips"
        )

        val merged = mergeTelegramVaultCatalogs(localCatalog, remoteCatalog)
        val snapshot = TelegramVaultManifestSnapshot.forAccount(merged, "telegram-A")

        assertEquals(
            setOf("phone-a-file", "phone-b-file", "shared-file"),
            snapshot.files.map { it.fileId }.toSet()
        )
        assertEquals(
            "100:201",
            snapshot.files.single { it.fileId == "shared-file" }.destinations.single().remoteObjectId
        )
        assertTrue("Trips" in merged.folders)
    }

    private fun verifiedCopy(accountId: String, remoteId: String, size: Long) =
        VaultDestinationCopy(
            accountId = accountId,
            remoteObjectId = remoteId,
            status = VaultRemoteCopyStatus.VERIFIED,
            uploadedBytes = size,
            actualRemoteSizeBytes = size,
            lastVerifiedAtEpochMillis = 30L
        )
}
