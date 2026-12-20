package com.habib.storage.cloud

import androidx.test.core.app.ApplicationProvider
import android.content.Context
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import java.util.UUID
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import com.habib.storage.cloud.CloudAccount
import com.habib.storage.cloud.CloudProvider
import com.habib.storage.telegram.TelegramTdLibSessionRegistry

@RunWith(RobolectricTestRunner::class)
class TelegramAccountDeletionGateTest {
    private val context: Context
        get() = ApplicationProvider.getApplicationContext()

    @Test
    fun deletionBarrierPersistsUntilExplicitCompletion() {
        TelegramAccountDeletionGate.begin(context, "telegram-account-a")

        assertTrue(TelegramAccountDeletionGate.isDeleting(context, "telegram-account-a"))

        // Re-entering deletion after an interrupted attempt is safe and idempotent.
        TelegramAccountDeletionGate.begin(context, "telegram-account-a")
        assertTrue(TelegramAccountDeletionGate.isDeleting(context, "telegram-account-a"))

        TelegramAccountDeletionGate.complete(context, "telegram-account-a")
        assertFalse(TelegramAccountDeletionGate.isDeleting(context, "telegram-account-a"))
    }

    @Test
    fun deletedAccountCanBeAddedAgainOnlyAfterCleanupCompletes() {
        val repository = SharedPreferencesCloudAccountRepository(context)
        val original = CloudAccount.new(CloudProvider.TELEGRAM, "Telegram Account 01")
        repository.saveAccount(original)
        TelegramAccountDeletionGate.begin(context, original.id)

        assertThrows(IllegalStateException::class.java) {
            TelegramTdLibSessionRegistry.getOrCreate(context, original.id)
        }

        // Simulate the account-removal sequence: only after the local record is
        // removed successfully may a fresh Telegram account be created again.
        assertTrue(repository.removeAccount(original.id))
        TelegramAccountDeletionGate.complete(context, original.id)
        val replacement = CloudAccount.new(CloudProvider.TELEGRAM, "Telegram Account 01")
        repository.saveAccount(replacement)

        assertFalse(TelegramAccountDeletionGate.isDeleting(context, replacement.id))
        assertNotNull(TelegramTdLibSessionRegistry.getOrCreate(context, replacement.id))
        TelegramTdLibSessionRegistry.closeAccount(replacement.id)
    }

    @Test
    fun interruptedCleanupKeepsAccountRecoverableWithoutCreatingTdLibClient() {
        val repository = SharedPreferencesCloudAccountRepository(context)
        val account = CloudAccount.new(CloudProvider.TELEGRAM, "Telegram Account 01")
        repository.saveAccount(account)

        // Simulate cleanup failing after the durable safety gate was written.
        TelegramAccountDeletionGate.begin(context, account.id)

        assertTrue(TelegramAccountDeletionGate.isDeleting(context, account.id))
        assertThrows(IllegalStateException::class.java) {
            TelegramTdLibSessionRegistry.getOrCreate(context, account.id)
        }

        // A retry can safely re-enter the same cleanup barrier and clear it only
        // after the recovery operation has completed.
        TelegramAccountDeletionGate.begin(context, account.id)
        TelegramAccountDeletionGate.complete(context, account.id)
        assertFalse(TelegramAccountDeletionGate.isDeleting(context, account.id))
        assertTrue(repository.getAccounts().any { it.id == account.id })
    }

    @Test
    fun deletingOneAccountDoesNotBlockAnotherAccount() {
        TelegramAccountDeletionGate.begin(context, "telegram-account-a")

        assertTrue(TelegramAccountDeletionGate.isDeleting(context, "telegram-account-a"))
        assertFalse(TelegramAccountDeletionGate.isDeleting(context, "telegram-account-b"))
        assertThrows(IllegalStateException::class.java) {
            TelegramTdLibSessionRegistry.getOrCreate(context, "telegram-account-a")
        }
    }
}
