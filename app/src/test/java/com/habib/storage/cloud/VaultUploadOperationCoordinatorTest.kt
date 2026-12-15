package com.habib.storage.cloud

import com.habib.storage.vault.VaultCatalog
import com.habib.storage.vault.VaultCatalogFile
import com.habib.storage.vault.VaultDestinationCopy
import com.habib.storage.vault.VaultEncryptedStagedFileStore
import com.habib.storage.vault.VaultRemoteCopyStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.InputStream

class VaultUploadOperationCoordinatorTest {

    private class FakeCatalog(initial: VaultCatalog) : VaultUploadCatalogAccess {
        var value = initial
        override fun load(passphrase: CharArray): VaultCatalog {
            passphrase.fill('\u0000')
            return value
        }
        override fun putFile(file: VaultCatalogFile, passphrase: CharArray) {
            passphrase.fill('\u0000')
            value = VaultCatalog(
                value.files.filterNot { it.fileId == file.fileId } + file
            )
        }
    }

    private class FakeStagedFiles : VaultUploadStagedFiles {
        val bytes = mutableMapOf("local-object" to byteArrayOf(1, 2, 3, 4, 5))
        var releaseCalls = 0

        override fun openEncrypted(objectId: String): InputStream =
            ByteArrayInputStream(bytes[objectId] ?: error("Missing local object"))

        override fun releaseAfterVerifiedCopies(
            objectId: String,
            selectedDestinationIds: Set<String>,
            verifiedCopies: List<VaultDestinationCopy>
        ): VaultEncryptedStagedFileStore.ReleaseResult {
            releaseCalls++
            val valid = verifiedCopies.filter {
                it.status == VaultRemoteCopyStatus.VERIFIED &&
                    !it.remoteObjectId.isNullOrBlank() &&
                    it.actualRemoteSizeBytes == 5L &&
                    it.lastVerifiedAtEpochMillis != null
            }.map { it.accountId }.toSet()
            check(valid.containsAll(selectedDestinationIds))
            return if (bytes.remove(objectId) != null) {
                VaultEncryptedStagedFileStore.ReleaseResult.DELETED
            } else VaultEncryptedStagedFileStore.ReleaseResult.NOT_FOUND
        }
    }

    private class FakeAccounts(private val values: List<CloudAccount>) : CloudAccountRepository {
        override fun getAccounts() = values
        override fun saveAccount(account: CloudAccount) = Unit
        override fun setEnabled(accountId: String, enabled: Boolean) = Unit
        override fun removeAccount(accountId: String) = false
    }

    private fun account(id: String) = CloudAccount(
        id = id,
        provider = CloudProvider.TELEGRAM,
        displayName = id,
        enabled = true,
        connectionState = CloudConnectionState.CONNECTED
    )

    private fun initialCatalog() = VaultCatalog(
        listOf(
            VaultCatalogFile(
                fileId = "file-1",
                encryptedName = "cipher-name",
                createdAtEpochMillis = 10,
                originalSizeBytes = 3,
                encryptedObjectSizeBytes = 5,
                localEncryptedObjectId = "local-object",
                automaticEnrollmentGenerationAtAdd = null
            )
        )
    )

    private fun coordinator(
        catalog: FakeCatalog,
        staged: FakeStagedFiles,
        failAccount: String? = null
    ) = VaultUploadOperationCoordinator(
        catalog = catalog,
        stagedFiles = staged,
        accounts = FakeAccounts(listOf(account("telegram-1"), account("telegram-2"))),
        settingsProvider = { BackupSettings(mode = BackupSettings.MODE_MANUAL_ONLY) },
        automaticDestinationIdsProvider = { emptySet() },
        providers = VaultUploadProviderResolver {
            VaultUploadProvider { target, _, input ->
                input.use { stream ->
                    while (stream.read() != -1) Unit
                }
                if (target.id == failAccount) error("Provider transfer failed")
                VaultDestinationCopy(
                    accountId = target.id,
                    remoteObjectId = "remote-${target.id}",
                    status = VaultRemoteCopyStatus.VERIFIED,
                    uploadedBytes = 5,
                    actualRemoteSizeBytes = 5,
                    lastVerifiedAtEpochMillis = 100
                )
            }
        }
    )

    @Test
    fun retainsLocalEncryptedObjectAfterEverySelectedDestinationIsVerified() {
        val catalog = FakeCatalog(initialCatalog())
        val staged = FakeStagedFiles()

        val result = coordinator(catalog, staged).execute(
            fileId = "file-1",
            mode = VaultUploadOperationMode.MANUAL,
            manualDestinationIds = setOf("telegram-1", "telegram-2"),
            vaultPassphrase = charArrayOf('v', 'a', 'u', 'l', 't')
        )

        assertEquals(setOf("telegram-1", "telegram-2"), result.verifiedDestinationIds)
        assertFalse(result.localStorageReleased)
        assertEquals(0, staged.releaseCalls)
        assertTrue(staged.bytes.containsKey("local-object"))
        assertEquals("local-object", catalog.value.files.single().localEncryptedObjectId)
    }

    @Test
    fun failedDestinationKeepsLocalEncryptedObject() {
        val catalog = FakeCatalog(initialCatalog())
        val staged = FakeStagedFiles()

        val result = coordinator(catalog, staged, failAccount = "telegram-2").execute(
            fileId = "file-1",
            mode = VaultUploadOperationMode.MANUAL,
            manualDestinationIds = setOf("telegram-1", "telegram-2"),
            vaultPassphrase = charArrayOf('v', 'a', 'u', 'l', 't')
        )

        assertEquals(setOf("telegram-1"), result.verifiedDestinationIds)
        assertEquals(setOf("telegram-2"), result.failedDestinationIds)
        assertFalse(result.localStorageReleased)
        assertTrue(staged.bytes.containsKey("local-object"))
        assertEquals("local-object", catalog.value.files.single().localEncryptedObjectId)
        assertEquals(VaultRemoteCopyStatus.VERIFIED,
            catalog.value.files.single().destinations.single { it.accountId == "telegram-1" }.status)
        assertEquals(VaultRemoteCopyStatus.FAILED,
            catalog.value.files.single().destinations.single { it.accountId == "telegram-2" }.status)
    }
}
