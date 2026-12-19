package com.habib.storage.cloud

import com.habib.storage.vault.VaultCatalog
import com.habib.storage.vault.VaultRecycleBinEntry
import com.habib.storage.vault.VaultCatalogFile
import com.habib.storage.vault.VaultDestinationCopy
import com.habib.storage.vault.VaultRemoteCopyStatus
import org.junit.Assert.assertEquals
import org.junit.Test

class VaultDestinationProjectionTest {
    private fun account(
        id: String,
        provider: CloudProvider = CloudProvider.TELEGRAM,
        enabled: Boolean = true,
        state: CloudConnectionState = CloudConnectionState.CONNECTED,
        generation: Long = 0L
    ) = CloudAccount(
        id = id,
        provider = provider,
        displayName = id,
        enabled = enabled,
        connectionState = state,
        vaultBackupGeneration = generation
    )

    private fun file(id: String, vararg copies: VaultDestinationCopy) = VaultCatalogFile(
        fileId = id,
        encryptedName = "$id.jpg",
        createdAtEpochMillis = 1L,
        originalSizeBytes = 100L,
        encryptedObjectSizeBytes = 110L,
        destinations = copies.toList()
    )

    private fun verified(accountId: String, size: Long, generation: Long = 0L) = VaultDestinationCopy(
        accountId = accountId,
        remoteObjectId = "opaque-$accountId",
        status = VaultRemoteCopyStatus.VERIFIED,
        uploadedBytes = size,
        actualRemoteSizeBytes = size,
        lastVerifiedAtEpochMillis = 10L,
        accountGeneration = generation
    )

    @Test
    fun eachAccountShowsOnlyItsOwnVerifiedCopies() {
        val sections = buildVaultDestinationSections(
            accounts = listOf(account("tg-1"), account("drive-1", CloudProvider.GOOGLE_DRIVE)),
            files = listOf(
                file("shared", verified("tg-1", 120L), verified("drive-1", 130L)),
                file("telegram-only", verified("tg-1", 50L))
            )
        )

        val telegram = sections.single { it.account.id == "tg-1" }
        val drive = sections.single { it.account.id == "drive-1" }
        assertEquals(listOf("shared", "telegram-only"), telegram.files.map { it.fileId })
        assertEquals(170L, telegram.storedBytes)
        assertEquals(listOf("shared"), drive.files.map { it.fileId })
        assertEquals(130L, drive.storedBytes)
    }

    @Test
    fun pendingFailedAndUnverifiedCopiesAreNotCountedAsStored() {
        val sections = buildVaultDestinationSections(
            accounts = listOf(account("tg-1")),
            files = listOf(
                file("queued", VaultDestinationCopy("tg-1", null, VaultRemoteCopyStatus.QUEUED)),
                file("failed", VaultDestinationCopy("tg-1", null, VaultRemoteCopyStatus.FAILED)),
                file("not-verified", VaultDestinationCopy(
                    "tg-1", "remote", VaultRemoteCopyStatus.UPLOADING,
                    uploadedBytes = 40L
                ))
            )
        )

        assertEquals(0, sections.single().verifiedFileCount)
        assertEquals(0L, sections.single().storedBytes)
    }

    @Test
    fun verifiedRemoteCopiesInRecycleBinRemainIncludedInDestinationUsage() {
        val recycled = file("recycled", verified("tg-1", 240L))
        val catalog = VaultCatalog(
            files = emptyList(),
            recycleBin = listOf(VaultRecycleBinEntry(recycled, "Pictures", 50L))
        )

        val sections = buildVaultDestinationSections(listOf(account("tg-1")), catalog)

        assertEquals(1, sections.single().verifiedFileCount)
        assertEquals(240L, sections.single().storedBytes)
        assertEquals("recycled", sections.single().files.single().fileId)
    }

    @Test
    fun disabledAndDisconnectedAccountsAreHidden() {
        val sections = buildVaultDestinationSections(
            accounts = listOf(
                account("enabled"),
                account("disabled", enabled = false),
                account("offline", state = CloudConnectionState.DISCONNECTED)
            ),
            files = emptyList()
        )

        assertEquals(listOf("enabled"), sections.map { it.account.id })
    }

    @Test
    fun connectedAccountWithoutCopiesStillHasAnEmptySection() {
        val sections = buildVaultDestinationSections(
            accounts = listOf(account("empty-drive", CloudProvider.GOOGLE_DRIVE)),
            files = emptyList()
        )

        assertEquals(1, sections.size)
        assertEquals(0, sections.single().verifiedFileCount)
        assertEquals(0L, sections.single().storedBytes)
    }
    @Test
    fun previousIdentityGenerationIsNotCountedAfterTelegramAccountChanges() {
        val sections = buildVaultDestinationSections(
            accounts = listOf(account("tg-1", generation = 1L)),
            files = listOf(
                file("old-backup", verified("tg-1", 100L, generation = 0L)),
                file("new-backup", verified("tg-1", 200L, generation = 1L))
            )
        )

        assertEquals(listOf("new-backup"), sections.single().files.map { it.fileId })
        assertEquals(200L, sections.single().storedBytes)
    }

}
