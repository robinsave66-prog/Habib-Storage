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
        val accountId = UUID.randomUUID().toString()
        TelegramAccountDeletionGate.begin(context, accountId)

        assertThrows(IllegalStateException::class.java) {
            TelegramTdLibSessionRegistry.getOrCreate(context, accountId)
        }

        // The deletion flow calls complete only after its account record and local
        // identity data have been removed successfully.
        TelegramAccountDeletionGate.complete(context, accountId)

        assertFalse(TelegramAccountDeletionGate.isDeleting(context, accountId))
        assertNotNull(TelegramTdLibSessionRegistry.getOrCreate(context, accountId))
        TelegramTdLibSessionRegistry.closeAccount(accountId)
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
