package com.habib.storage.cloud

import com.habib.storage.vault.VaultCatalog
import com.habib.storage.vault.VaultCatalogFile
import com.habib.storage.vault.VaultDestinationCopy
import com.habib.storage.vault.VaultRemoteCopyStatus
import org.junit.Assert.assertEquals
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
            value = value.copy(
                files = value.files.filterNot { it.fileId == file.fileId } + file
            )
        }
    }

    private class FakeStagedFiles : VaultUploadStagedFiles {
        val bytes = mutableMapOf("local-object" to byteArrayOf(1, 2, 3, 4, 5))

        override fun openEncrypted(objectId: String): InputStream =
            ByteArrayInputStream(bytes[objectId] ?: error("Missing local object"))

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
    fun keepsOriginalLocalObjectAfterEverySelectedDestinationIsVerified() {
        val catalog = FakeCatalog(initialCatalog())
        val staged = FakeStagedFiles()

        val result = coordinator(catalog, staged).execute(
            fileId = "file-1",
            mode = VaultUploadOperationMode.MANUAL,
            manualDestinationIds = setOf("telegram-1", "telegram-2"),
            vaultPassphrase = charArrayOf('v', 'a', 'u', 'l', 't')
        )

        assertEquals(setOf("telegram-1", "telegram-2"), result.verifiedDestinationIds)
        assertTrue(staged.bytes.containsKey("local-object"))
        assertEquals("local-object", catalog.value.files.single().localEncryptedObjectId)
    }

    @Test
    fun reuploadsVerifiedCopyWhenItsRecordedSizeDoesNotMatchTheEncryptedObject() {
        val original = initialCatalog().files.single().copy(
            destinations = listOf(
                VaultDestinationCopy(
                    accountId = "telegram-1",
                    remoteObjectId = "remote-old",
                    status = VaultRemoteCopyStatus.VERIFIED,
                    uploadedBytes = 4,
                    actualRemoteSizeBytes = 4,
                    lastVerifiedAtEpochMillis = 50
                )
            )
        )
        val catalog = FakeCatalog(VaultCatalog(files = listOf(original)))
        val staged = FakeStagedFiles()

        val result = coordinator(catalog, staged).execute(
            fileId = "file-1",
            mode = VaultUploadOperationMode.MANUAL,
            manualDestinationIds = setOf("telegram-1", "telegram-2"),
            vaultPassphrase = charArrayOf('v', 'a', 'u', 'l', 't')
        )

        assertEquals(setOf("telegram-1", "telegram-2"), result.verifiedDestinationIds)
        assertTrue(staged.bytes.containsKey("local-object"))
        assertEquals("local-object", catalog.value.files.single().localEncryptedObjectId)
        assertEquals(
            "remote-telegram-1",
            catalog.value.files.single().destinations.first { it.accountId == "telegram-1" }.remoteObjectId
        )
    }

    @Test
    fun keepsSharedLocalObjectWhenAnotherVaultEntryStillReferencesIt() {
        val original = initialCatalog().files.single()
        val catalog = FakeCatalog(
            initialCatalog().copy(
                files = listOf(original, original.copy(fileId = "file-2", encryptedName = "second.jpg"))
            )
        )
        val staged = FakeStagedFiles()
        val upload = coordinator(catalog, staged)

        upload.execute(
            fileId = "file-1",
            mode = VaultUploadOperationMode.MANUAL,
            manualDestinationIds = setOf("telegram-1", "telegram-2"),
            vaultPassphrase = charArrayOf('v', 'a', 'u', 'l', 't')
        )

        assertTrue(staged.bytes.containsKey("local-object"))
        assertEquals("local-object", catalog.value.files.first { it.fileId == "file-1" }.localEncryptedObjectId)
        assertEquals("local-object", catalog.value.files.first { it.fileId == "file-2" }.localEncryptedObjectId)

        val secondResult = upload.execute(
            fileId = "file-2",
            mode = VaultUploadOperationMode.MANUAL,
            manualDestinationIds = setOf("telegram-1", "telegram-2"),
            vaultPassphrase = charArrayOf('v', 'a', 'u', 'l', 't')
        )

        assertTrue(secondResult.failedDestinationIds.isEmpty())
        assertTrue(staged.bytes.containsKey("local-object"))
        assertEquals("local-object", catalog.value.files.first { it.fileId == "file-2" }.localEncryptedObjectId)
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
        assertTrue(staged.bytes.containsKey("local-object"))
        assertEquals("local-object", catalog.value.files.single().localEncryptedObjectId)
        assertEquals(VaultRemoteCopyStatus.VERIFIED,
            catalog.value.files.single().destinations.single { it.accountId == "telegram-1" }.status)
        assertEquals(VaultRemoteCopyStatus.FAILED,
            catalog.value.files.single().destinations.single { it.accountId == "telegram-2" }.status)
    }

    @Test
    fun retriesDestinationLeftUploadingByAnInterruptedProcess() {
        val interruptedFile = initialCatalog().files.single().copy(
            destinations = listOf(
                VaultDestinationCopy(
                    accountId = "telegram-1",
                    remoteObjectId = null,
                    status = VaultRemoteCopyStatus.UPLOADING,
                    uploadedBytes = 2
                )
            )
        )
        val catalog = FakeCatalog(VaultCatalog(files = listOf(interruptedFile)))
        val staged = FakeStagedFiles()

        val result = coordinator(catalog, staged).execute(
            fileId = "file-1",
            mode = VaultUploadOperationMode.MANUAL,
            manualDestinationIds = setOf("telegram-1"),
            vaultPassphrase = charArrayOf('v', 'a', 'u', 'l', 't')
        )

        assertEquals(setOf("telegram-1"), result.verifiedDestinationIds)
        assertTrue(result.failedDestinationIds.isEmpty())
        assertEquals(
            VaultRemoteCopyStatus.VERIFIED,
            catalog.value.files.single().destinations.single().status
        )
        assertEquals(
            "remote-telegram-1",
            catalog.value.files.single().destinations.single().remoteObjectId
        )
    }
    @Test
    fun telegramVaultRetryUsesTheSameOpaqueRemoteObjectName() {
        val firstAttempt = telegramVaultOpaqueFileName("account-1", 4L, "vault-file-123")
        val retryAttempt = telegramVaultOpaqueFileName("account-1", 4L, "vault-file-123")
        val otherAccount = telegramVaultOpaqueFileName("account-2", 4L, "vault-file-123")
        val newGeneration = telegramVaultOpaqueFileName("account-1", 5L, "vault-file-123")

        assertEquals(firstAttempt, retryAttempt)
        assertTrue(firstAttempt != otherAccount)
        assertTrue(firstAttempt != newGeneration)
        assertTrue(firstAttempt.endsWith(".hsv"))
    }

    @Test
    fun keepsPreviousRemoteReferenceWhenRetryFails() {
        val original = initialCatalog().files.single().copy(
            destinations = listOf(
                VaultDestinationCopy(
                    accountId = "telegram-1",
                    remoteObjectId = "123456:789",
                    status = VaultRemoteCopyStatus.FAILED,
                    lastErrorCode = "INTERRUPTED",
                    accountGeneration = 0L
                )
            )
        )
        val catalog = FakeCatalog(VaultCatalog(files = listOf(original)))
        val result = coordinator(catalog, FakeStagedFiles(), failAccount = "telegram-1").execute(
            fileId = "file-1",
            mode = VaultUploadOperationMode.MANUAL,
            manualDestinationIds = setOf("telegram-1"),
            vaultPassphrase = charArrayOf('v', 'a', 'u', 'l', 't')
        )

        assertEquals(setOf("telegram-1"), result.failedDestinationIds)
        val retained = catalog.value.files.single().destinations.single()
        assertEquals("123456:789", retained.remoteObjectId)
        assertEquals(VaultRemoteCopyStatus.FAILED, retained.status)
    }


}
