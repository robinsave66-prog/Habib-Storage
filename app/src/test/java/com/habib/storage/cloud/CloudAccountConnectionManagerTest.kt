package com.habib.storage.cloud

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CloudAccountConnectionManagerTest {

    private class FakeAccounts(initial: List<CloudAccount>) : CloudAccountRepository {
        val items = initial.toMutableList()
        var failNextSave = false

        override fun getAccounts(): List<CloudAccount> = items.toList()

        override fun saveAccount(account: CloudAccount) {
            if (failNextSave) {
                failNextSave = false
                error("metadata write failed")
            }
            val index = items.indexOfFirst { it.id == account.id }
            if (index >= 0) items[index] = account else items += account
        }

        override fun setEnabled(accountId: String, enabled: Boolean) {
            val index = items.indexOfFirst { it.id == accountId }
            require(index >= 0)
            items[index] = items[index].copy(enabled = enabled)
        }

        override fun removeAccount(accountId: String): Boolean = items.removeAll { it.id == accountId }
    }

    private class FakeVault : CloudCredentialVault {
        val values = mutableMapOf<String, ByteArray>()
        var failRemove = false

        override fun save(accountId: String, credential: ByteArray) {
            values[accountId] = credential.copyOf()
        }

        override fun get(accountId: String): ByteArray? = values[accountId]?.copyOf()

        override fun remove(accountId: String): Boolean {
            if (failRemove) return false
            values.remove(accountId)
            return true
        }
    }

    @Test
    fun connectStoresCredentialAndMarksOnlySelectedAccountConnected() {
        val first = CloudAccount.new(CloudProvider.TELEGRAM, "Telegram 01")
        val second = CloudAccount.new(CloudProvider.TELEGRAM, "Telegram 02")
        val accounts = FakeAccounts(listOf(first, second))
        val vault = FakeVault()
        val manager = CloudAccountConnectionManager(accounts, vault) { 1234L }
        val token = "secret-token".toByteArray()

        manager.markConnected(first.id, token, "first-account")

        assertArrayEquals(token, vault.get(first.id))
        assertEquals(CloudConnectionState.CONNECTED, accounts.getAccounts().single { it.id == first.id }.connectionState)
        assertEquals("first-account", accounts.getAccounts().single { it.id == first.id }.accountHint)
        assertEquals(1234L, accounts.getAccounts().single { it.id == first.id }.connectedAtEpochMillis)
        assertEquals(CloudConnectionState.DISCONNECTED, accounts.getAccounts().single { it.id == second.id }.connectionState)
    }

    @Test
    fun metadataFailureRollsBackNewCredential() {
        val account = CloudAccount.new(CloudProvider.GOOGLE_DRIVE, "Google Drive")
        val accounts = FakeAccounts(listOf(account)).apply { failNextSave = true }
        val vault = FakeVault()
        val manager = CloudAccountConnectionManager(accounts, vault)

        runCatching { manager.markConnected(account.id, "token".toByteArray()) }

        assertNull(vault.get(account.id))
        assertEquals(CloudConnectionState.DISCONNECTED, accounts.getAccounts().single().connectionState)
    }


    @Test
    fun markConnectedPersistsStableProviderAccountIdentity() {
        val account = CloudAccount.new(CloudProvider.TELEGRAM, "Telegram One")
        val accounts = FakeAccounts(listOf(account))
        val manager = CloudAccountConnectionManager(accounts, FakeVault())
        manager.markConnected(
            account.id,
            "token".toByteArray(),
            accountHint = "Telegram One",
            providerAccountId = "provider-stable-user-123"
        )
        assertEquals(
            "provider-stable-user-123",
            accounts.getAccounts().single().providerAccountId
        )
    }

    @Test
    fun disconnectClearsCredentialAndConnectionMetadata() {
        val account = CloudAccount.new(CloudProvider.DROPBOX, "Dropbox").copy(
            connectionState = CloudConnectionState.CONNECTED,
            accountHint = "user@example.com",
            connectedAtEpochMillis = 55L
        )
        val accounts = FakeAccounts(listOf(account))
        val vault = FakeVault().apply { save(account.id, "refresh-token".toByteArray()) }
        val manager = CloudAccountConnectionManager(accounts, vault)

        manager.disconnect(account.id)

        val updated = accounts.getAccounts().single()
        assertEquals(CloudConnectionState.DISCONNECTED, updated.connectionState)
        assertNull(updated.accountHint)
        assertNull(updated.connectedAtEpochMillis)
        assertNull(vault.get(account.id))
    }

    @Test
    fun reauthenticationAndErrorStatesDoNotDeleteRefreshCredential() {
        val account = CloudAccount.new(CloudProvider.ONE_DRIVE, "OneDrive").copy(
            connectionState = CloudConnectionState.CONNECTED
        )
        val accounts = FakeAccounts(listOf(account))
        val vault = FakeVault().apply { save(account.id, "refresh-token".toByteArray()) }
        val manager = CloudAccountConnectionManager(accounts, vault)

        manager.markNeedsReauthentication(account.id)
        assertEquals(CloudConnectionState.NEEDS_REAUTHENTICATION, accounts.getAccounts().single().connectionState)
        assertTrue(vault.get(account.id)!!.isNotEmpty())

        manager.markError(account.id)
        assertEquals(CloudConnectionState.ERROR, accounts.getAccounts().single().connectionState)
        assertTrue(vault.get(account.id)!!.isNotEmpty())
    }

    @Test
    fun rejectsUnknownAccountAndEmptyCredential() {
        val accounts = FakeAccounts(emptyList())
        val manager = CloudAccountConnectionManager(accounts, FakeVault())

        assertFalse(runCatching { manager.markConnected("missing", byteArrayOf(1)) }.isSuccess)
        val account = CloudAccount.new(CloudProvider.TELEGRAM, "Telegram")
        accounts.items += account
        assertFalse(runCatching { manager.markConnected(account.id, byteArrayOf()) }.isSuccess)
    }
}
