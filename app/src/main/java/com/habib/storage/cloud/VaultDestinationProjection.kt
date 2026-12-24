package com.habib.storage.cloud

import com.habib.storage.vault.VaultCatalog
import com.habib.storage.vault.VaultCatalogFile
import com.habib.storage.vault.VaultRemoteCopyStatus

/**
 * A read-only view of one connected destination's confirmed Vault replicas.
 * Pending, failed, missing, and deleted copies are deliberately excluded.
 */
data class VaultDestinationSection(
    val account: CloudAccount,
    val files: List<VaultCatalogFile>,
    val verifiedFileCount: Int,
    val storedBytes: Long
)

fun buildVaultDestinationSections(
    accounts: List<CloudAccount>,
    catalog: VaultCatalog
): List<VaultDestinationSection> =
    buildVaultDestinationSections(
        accounts,
        catalog.files + catalog.recycleBin.map { it.file }
    )

fun buildVaultDestinationSections(
    accounts: List<CloudAccount>,
    files: List<VaultCatalogFile>
): List<VaultDestinationSection> {
    val eligibleAccounts = accounts
        .filter { it.enabled && it.connectionState == CloudConnectionState.CONNECTED }
        .distinctBy { it.id }
        .sortedWith(compareBy<CloudAccount>({ it.provider.name }, { it.displayName.lowercase() }, { it.id }))

    return eligibleAccounts.map { account ->
        val verifiedFiles = files.filter { file ->
            file.destinations.any { copy ->
                copy.accountId == account.id &&
                    copy.accountGeneration == account.vaultBackupGeneration &&
                    copy.status == VaultRemoteCopyStatus.VERIFIED &&
                    copy.remoteObjectId != null &&
                    copy.actualRemoteSizeBytes != null &&
                    copy.lastVerifiedAtEpochMillis != null
            }
        }
        val storedBytes = verifiedFiles.sumOf { file ->
            file.destinations.first { copy ->
                copy.accountId == account.id && copy.accountGeneration == account.vaultBackupGeneration && copy.status == VaultRemoteCopyStatus.VERIFIED
            }.actualRemoteSizeBytes ?: 0L
        }
        VaultDestinationSection(
            account = account,
            files = verifiedFiles,
            verifiedFileCount = verifiedFiles.size,
            storedBytes = storedBytes
        )
    }
}
