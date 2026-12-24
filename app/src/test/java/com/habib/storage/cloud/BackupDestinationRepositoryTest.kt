package com.habib.storage.cloud

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class BackupDestinationRepositoryTest {
    private val context: Context
        get() = ApplicationProvider.getApplicationContext()

    @Test
    fun persistsSelectedDestinationIdsIndependently() {
        val repository = BackupDestinationRepository(context)
        repository.saveSelectedAccountIds(setOf("telegram-1", "drive-1"))

        val reloaded = BackupDestinationRepository(context)
        assertEquals(setOf("telegram-1", "drive-1"), reloaded.getSelectedAccountIds())
    }

    @Test
    fun returnedSelectionCannotMutateStoredSet() {
        val repository = BackupDestinationRepository(context)
        repository.saveSelectedAccountIds(setOf("telegram-1"))

        val returned = repository.getSelectedAccountIds().toMutableSet()
        returned.add("dropbox-1")

        assertEquals(setOf("telegram-1"), repository.getSelectedAccountIds())
    }
    @Test
    fun onlyTelegramAccountsAreShownAsAutomaticBackupDestinations() {
        val accounts = listOf(
            CloudAccount.new(CloudProvider.TELEGRAM, "Telegram Account 01"),
            CloudAccount.new(CloudProvider.GOOGLE_DRIVE, "Old Drive"),
            CloudAccount.new(CloudProvider.DROPBOX, "Old Dropbox"),
            CloudAccount.new(CloudProvider.ONE_DRIVE, "Old OneDrive")
        )

        assertEquals(
            listOf("Telegram Account 01"),
            supportedAutomaticBackupAccounts(accounts).map { it.displayName }
        )
    }

}
