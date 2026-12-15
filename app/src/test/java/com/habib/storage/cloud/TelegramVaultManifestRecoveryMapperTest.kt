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

class TelegramVaultManifestRecoveryMapperTest {
    @Test
    fun recoveryRebindsOnlyVerifiedObjectsFromSelectedChannelAndClearsLocalIds() {
        val valid = file("valid", listOf(copy("old-account", "100:501", 160L)), "old-local")
        val wrongChannel = file("wrong-channel", listOf(copy("old-account", "200:502", 160L)))
        val wrongSize = file("wrong-size", listOf(copy("old-account", "100:503", 159L)))
        val pending = file(
            "pending",
            listOf(VaultDestinationCopy("old-account", "100:504", VaultRemoteCopyStatus.UPLOADING))
        )
        val deleted = file("deleted", listOf(copy("old-account", "100:505", 160L)), "deleted-local")
        val source = VaultCatalog(
            files = listOf(valid, wrongChannel, wrongSize, pending),
            recycleBin = listOf(VaultRecycleBinEntry(deleted, "Pictures", 900L))
        )

        val restored = TelegramVaultManifestRecoveryMapper.forAccount(source, "new-account", 100L)

        assertEquals(listOf("valid"), restored.files.map { it.fileId })
        assertEquals("new-account", restored.files.single().destinations.single().accountId)
        assertEquals("100:501", restored.files.single().destinations.single().remoteObjectId)
        assertNull(restored.files.single().localEncryptedObjectId)
        assertEquals(listOf("deleted"), restored.recycleBin.map { it.file.fileId })
        assertEquals("new-account", restored.recycleBin.single().file.destinations.single().accountId)
        assertNull(restored.recycleBin.single().file.localEncryptedObjectId)
        assertEquals("Pictures", restored.recycleBin.single().originalFolder)
        assertEquals(900L, restored.recycleBin.single().deletedAtEpochMillis)
        assertEquals(source.folders, restored.folders)
        assertTrue(restored.uploadsAllowed)
    }

    private fun file(
        id: String,
        destinations: List<VaultDestinationCopy>,
        localId: String? = null
    ) = VaultCatalogFile(
        fileId = id,
        encryptedName = "$id.hsv",
        createdAtEpochMillis = 10L,
        originalSizeBytes = 100L,
        encryptedObjectSizeBytes = 160L,
        destinations = destinations,
        localEncryptedObjectId = localId
    )

    private fun copy(accountId: String, remoteId: String, actualSize: Long) =
        VaultDestinationCopy(
            accountId = accountId,
            remoteObjectId = remoteId,
            status = VaultRemoteCopyStatus.VERIFIED,
            uploadedBytes = 160L,
            actualRemoteSizeBytes = actualSize,
            lastVerifiedAtEpochMillis = 20L
        )
}
