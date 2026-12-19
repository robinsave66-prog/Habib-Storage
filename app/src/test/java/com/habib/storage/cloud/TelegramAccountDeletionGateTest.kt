package com.habib.storage.cloud

import androidx.test.core.app.ApplicationProvider
import android.content.Context
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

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
    fun deletingOneAccountDoesNotBlockAnotherAccount() {
        TelegramAccountDeletionGate.begin(context, "telegram-account-a")

        assertTrue(TelegramAccountDeletionGate.isDeleting(context, "telegram-account-a"))
        assertFalse(TelegramAccountDeletionGate.isDeleting(context, "telegram-account-b"))
    }
}
