package com.habib.storage.cloud

import androidx.test.core.app.ApplicationProvider
import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SharedPreferencesCloudAccountRepositoryTest {

    private val context: Context
        get() = ApplicationProvider.getApplicationContext()

    @Test
    fun persistsMultipleAccountsFromSameProviderIndependently() {
        val repository = SharedPreferencesCloudAccountRepository(context)
        val first = CloudAccount.new(CloudProvider.TELEGRAM, "Telegram Account 01")
        val second = CloudAccount.new(CloudProvider.TELEGRAM, "Telegram Account 02")

        repository.saveAccount(first)
        repository.saveAccount(second)
        repository.setEnabled(first.id, false)

        val reloaded = SharedPreferencesCloudAccountRepository(context).getAccounts()
        assertEquals(2, reloaded.size)
        assertFalse(reloaded.single { it.id == first.id }.enabled)
        assertTrue(reloaded.single { it.id == second.id }.enabled)
    }

    @Test
    fun updatingAccountDoesNotCreateDuplicate() {
        val repository = SharedPreferencesCloudAccountRepository(context)
        val account = CloudAccount.new(CloudProvider.GOOGLE_DRIVE, "Google Drive")
        repository.saveAccount(account)
        repository.saveAccount(account.copy(
            displayName = "Personal Google Drive",
            connectionState = CloudConnectionState.CONNECTED,
            accountHint = "user@example.com",
            connectedAtEpochMillis = 123456L
        ))

        val saved = repository.getAccounts()
        assertEquals(1, saved.size)
        assertEquals("Personal Google Drive", saved.single().displayName)
        assertEquals(CloudConnectionState.CONNECTED, saved.single().connectionState)
        assertEquals("user@example.com", saved.single().accountHint)
        assertEquals(123456L, saved.single().connectedAtEpochMillis)
    }

    @Test
    fun removingAccountLeavesOtherProvidersUntouched() {
        val repository = SharedPreferencesCloudAccountRepository(context)
        val telegram = CloudAccount.new(CloudProvider.TELEGRAM, "Telegram Account 01")
        val dropbox = CloudAccount.new(CloudProvider.DROPBOX, "Dropbox")
        repository.saveAccount(telegram)
        repository.saveAccount(dropbox)

        assertTrue(repository.removeAccount(telegram.id))
        assertFalse(repository.removeAccount(telegram.id))
        assertEquals(listOf(dropbox), repository.getAccounts())
    }

    @Test
    fun rejectsEnablingUnknownAccount() {
        val repository = SharedPreferencesCloudAccountRepository(context)
        var rejected = false
        try {
            repository.setEnabled("missing-account", true)
        } catch (_: IllegalArgumentException) {
            rejected = true
        }
        assertTrue(rejected)
    }
    @Test
    fun persistsVaultBackupGenerationAcrossAccountReload() {
        val repository = SharedPreferencesCloudAccountRepository(context)
        val account = CloudAccount.new(CloudProvider.TELEGRAM, "Telegram Account 01")
            .copy(vaultBackupGeneration = 3L)
        repository.saveAccount(account)

        val restored = SharedPreferencesCloudAccountRepository(context).getAccounts().single()

        assertEquals(3L, restored.vaultBackupGeneration)
    }

}
