package com.habib.storage.cloud

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TelegramVaultChannelRepositoryTest {

    private val context: Context
        get() = ApplicationProvider.getApplicationContext()

    @Test
    fun recoveryAuthorizationIsAccountScopedAndConsumedOnlyOnce() {
        val repository = TelegramVaultChannelRepository(context)
        val accountId = "11111111-1111-4111-8111-111111111111"
        val otherAccountId = "22222222-2222-4222-8222-222222222222"
        repository.saveChannelId(accountId, 101L)
        repository.saveChannelId(otherAccountId, 202L)

        repository.authorizeChannelRecovery(accountId)

        assertTrue(repository.hasChannelRecoveryAuthorization(accountId))
        assertFalse(repository.hasChannelRecoveryAuthorization(otherAccountId))
        assertTrue(repository.consumeChannelRecoveryAuthorization(accountId))
        assertFalse(repository.consumeChannelRecoveryAuthorization(accountId))
    }

    @Test
    fun identityCleanupClearsOldChannelHistoryAndPendingRecoveryAuthorization() {
        val repository = TelegramVaultChannelRepository(context)
        val accountId = "33333333-3333-4333-8333-333333333333"
        repository.saveChannelId(accountId, 303L)
        repository.authorizeChannelRecovery(accountId)

        repository.clearChannelId(accountId)

        assertNull(repository.getChannelId(accountId))
        assertFalse(repository.hasEverSavedChannelReference(accountId))
        assertFalse(repository.hasChannelRecoveryAuthorization(accountId))
    }

    @Test
    fun savedChannelReferenceMarksAccountAsPreviouslyInitialized() {
        val repository = TelegramVaultChannelRepository(context)
        val accountId = "44444444-4444-4444-8444-444444444444"

        repository.saveChannelId(accountId, 404L)

        assertEquals(404L, repository.getChannelId(accountId))
        assertTrue(repository.hasEverSavedChannelReference(accountId))
    }
}
