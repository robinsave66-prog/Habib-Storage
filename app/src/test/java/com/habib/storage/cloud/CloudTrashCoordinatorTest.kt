package com.habib.storage.cloud

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class CloudTrashCoordinatorTest {
    private class InMemoryAccounts(vararg initial: CloudAccount) : CloudAccountRepository {
        private val values = initial.associateBy { it.id }.toMutableMap()
        override fun getAccounts(): List<CloudAccount> = values.values.toList()
        override fun saveAccount(account: CloudAccount) { values[account.id] = account }
        override fun setEnabled(accountId: String, enabled: Boolean) {
            val account = values[accountId] ?: error("missing account")
            values[accountId] = account.copy(enabled = enabled)
        }
        override fun removeAccount(accountId: String): Boolean = values.remove(accountId) != null
    }

    private class FakeAdapter(
        override val provider: CloudProvider,
        var supported: CloudTrashCapabilities = CloudTrashCapabilities(
            canList = true,
            canMoveToTrash = true,
            canRestore = true,
            canPermanentlyDelete = true
        )
    ) : CloudTrashProviderAdapter {
        val listed = mutableListOf<CloudTrashItem>()
        var movedAccount: String? = null
        var movedObject: String? = null
        var restoredAccount: String? = null
        var restoredItem: String? = null
        var deletedAccount: String? = null
        var deletedItem: String? = null
        var returnedItem: CloudTrashItem? = null

        override fun capabilities(account: CloudAccount) = supported
        override fun listTrashed(account: CloudAccount) = listed.toList()
        override fun moveToTrash(account: CloudAccount, remoteObjectId: String): CloudTrashItem {
            movedAccount = account.id
            movedObject = remoteObjectId
            return returnedItem ?: item(account, "trash-$remoteObjectId", remoteObjectId)
        }
        override fun restore(account: CloudAccount, trashItemId: String): CloudTrashItem {
            restoredAccount = account.id
            restoredItem = trashItemId
            return returnedItem ?: item(account, trashItemId, "restored-$trashItemId")
        }
        override fun permanentlyDelete(account: CloudAccount, trashItemId: String) {
            deletedAccount = account.id
            deletedItem = trashItemId
        }
    }

    private fun account(
        id: String = "drive-account-1",
        provider: CloudProvider = CloudProvider.GOOGLE_DRIVE,
        state: CloudConnectionState = CloudConnectionState.CONNECTED
    ) = CloudAccount(
        id = id,
        provider = provider,
        displayName = "Test account",
        connectionState = state
    )

    private fun item(
        account: CloudAccount,
        trashId: String,
        originalId: String
    ) = CloudTrashItem(
        accountId = account.id,
        provider = account.provider,
        trashItemId = trashId,
        originalRemoteObjectId = originalId,
        displayName = "provider-confirmed item.jpg",
        sizeBytes = 1024L,
        deletedAtEpochMillis = 100L
    )

    @Test
    fun capabilitiesAreReportedPerConnectedAccountAndProvider() {
        val drive = account()
        val adapter = FakeAdapter(CloudProvider.GOOGLE_DRIVE)
        val coordinator = CloudTrashCoordinator(InMemoryAccounts(drive), listOf(adapter))

        assertTrue(coordinator.capabilities(drive.id).canList)
        assertTrue(coordinator.capabilities(drive.id).canRestore)
    }

    @Test
    fun missingProviderAdapterFailsClosedInsteadOfPretendingTrashExists() {
        val drive = account()
        val coordinator = CloudTrashCoordinator(InMemoryAccounts(drive), emptyList())

        assertThrows(CloudTrashOperationException::class.java) {
            coordinator.listTrashed(drive.id)
        }
    }

    @Test
    fun disconnectedAccountCannotReadOrMutateProviderTrash() {
        val disconnected = account(state = CloudConnectionState.DISCONNECTED)
        val adapter = FakeAdapter(CloudProvider.GOOGLE_DRIVE)
        val coordinator = CloudTrashCoordinator(InMemoryAccounts(disconnected), listOf(adapter))

        assertThrows(CloudTrashOperationException::class.java) {
            coordinator.moveToTrash(disconnected.id, "remote-1")
        }
        assertEquals(null, adapter.movedObject)
    }

    @Test
    fun eachOperationRequiresItsOwnAdvertisedCapability() {
        val drive = account()
        val adapter = FakeAdapter(
            CloudProvider.GOOGLE_DRIVE,
            CloudTrashCapabilities(canList = true)
        )
        val coordinator = CloudTrashCoordinator(InMemoryAccounts(drive), listOf(adapter))

        assertEquals(emptyList<CloudTrashItem>(), coordinator.listTrashed(drive.id))
        assertThrows(CloudTrashOperationException::class.java) {
            coordinator.moveToTrash(drive.id, "remote-1")
        }
        assertThrows(CloudTrashOperationException::class.java) {
            coordinator.restore(drive.id, "trash-1")
        }
        assertThrows(CloudTrashOperationException::class.java) {
            coordinator.permanentlyDelete(drive.id, "trash-1")
        }
    }

    @Test
    fun listRejectsItemsReturnedForAnotherAccountOrProvider() {
        val drive = account()
        val other = account(id = "another-account")
        val adapter = FakeAdapter(CloudProvider.GOOGLE_DRIVE)
        adapter.listed += item(other, "foreign-trash", "foreign-object")
        val coordinator = CloudTrashCoordinator(InMemoryAccounts(drive, other), listOf(adapter))

        assertThrows(CloudTrashOperationException::class.java) {
            coordinator.listTrashed(drive.id)
        }
    }

    @Test
    fun listRejectsDuplicateProviderTrashIds() {
        val drive = account()
        val adapter = FakeAdapter(CloudProvider.GOOGLE_DRIVE)
        adapter.listed += item(drive, "duplicate", "remote-1")
        adapter.listed += item(drive, "duplicate", "remote-2")
        val coordinator = CloudTrashCoordinator(InMemoryAccounts(drive), listOf(adapter))

        assertThrows(IllegalArgumentException::class.java) {
            coordinator.listTrashed(drive.id)
        }
    }

    @Test
    fun moveRestoreAndPermanentDeleteAreScopedToTheSelectedAccount() {
        val drive = account()
        val adapter = FakeAdapter(CloudProvider.GOOGLE_DRIVE)
        val coordinator = CloudTrashCoordinator(InMemoryAccounts(drive), listOf(adapter))

        val trashed = coordinator.moveToTrash(drive.id, "remote-object-7")
        assertEquals(drive.id, adapter.movedAccount)
        assertEquals("remote-object-7", adapter.movedObject)
        assertEquals(drive.id, trashed.accountId)

        val restored = coordinator.restore(drive.id, trashed.trashItemId)
        assertEquals(drive.id, adapter.restoredAccount)
        assertEquals(trashed.trashItemId, adapter.restoredItem)
        assertEquals(drive.id, restored.accountId)

        coordinator.permanentlyDelete(drive.id, trashed.trashItemId)
        assertEquals(drive.id, adapter.deletedAccount)
        assertEquals(trashed.trashItemId, adapter.deletedItem)
    }

    @Test
    fun moveAndRestoreRejectAdapterResultsFromDifferentAccounts() {
        val drive = account()
        val other = account(id = "other-drive")
        val adapter = FakeAdapter(CloudProvider.GOOGLE_DRIVE)
        val coordinator = CloudTrashCoordinator(InMemoryAccounts(drive, other), listOf(adapter))
        adapter.returnedItem = item(other, "foreign-trash", "foreign-object")

        assertThrows(CloudTrashOperationException::class.java) {
            coordinator.moveToTrash(drive.id, "remote-object")
        }
        assertThrows(CloudTrashOperationException::class.java) {
            coordinator.restore(drive.id, "foreign-trash")
        }
    }

    @Test
    fun rejectsBlankIdsAndDuplicateAdapters() {
        val drive = account()
        val adapter = FakeAdapter(CloudProvider.GOOGLE_DRIVE)
        val coordinator = CloudTrashCoordinator(InMemoryAccounts(drive), listOf(adapter))

        assertThrows(IllegalArgumentException::class.java) {
            coordinator.moveToTrash(drive.id, " ")
        }
        assertThrows(IllegalArgumentException::class.java) {
            coordinator.restore(drive.id, "")
        }
        assertThrows(IllegalArgumentException::class.java) {
            CloudTrashCoordinator(InMemoryAccounts(drive), listOf(adapter, adapter))
        }
    }
}
