package com.habib.storage.telegram

import com.habib.storage.cloud.CloudAccount
import com.habib.storage.cloud.CloudConnectionState
import com.habib.storage.cloud.CloudProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Test

class TelegramAccountIdentityTest {
    private fun telegramAccount(id: String, userId: String?) = CloudAccount(
        id = id,
        provider = CloudProvider.TELEGRAM,
        displayName = id,
        connectionState = if (userId == null) CloudConnectionState.DISCONNECTED else CloudConnectionState.CONNECTED,
        providerAccountId = userId
    )

    @Test
    fun aNewSlotWithoutPreviousIdentityDoesNotClearItsInitialSettings() {
        assertEquals(false, shouldClearTelegramAccountData(null, "telegram-user-123"))
        assertEquals(false, shouldClearTelegramAccountData("", "telegram-user-123"))
        assertEquals(false, shouldClearTelegramAccountData("telegram-user-123", "telegram-user-123"))
    }

    @Test
    fun differentAuthenticatedPersonRequiresOldIdentityCleanup() {
        assertEquals(true, shouldClearTelegramAccountData("telegram-user-old", "telegram-user-new"))
    }

    @Test
    fun duplicateAuthenticatedTelegramIdentityIsFoundInAnotherSlot() {
        val existing = telegramAccount("account-1", "telegram-user-123")

        val duplicate = findDuplicateTelegramAccount(
            accounts = listOf(existing, telegramAccount("account-2", null)),
            currentAccountId = "account-2",
            authenticatedTelegramUserId = "telegram-user-123"
        )

        assertEquals("account-1", duplicate?.id)
    }

    @Test
    fun sameAccountSlotIsNotReportedAsDuplicate() {
        val existing = telegramAccount("account-1", "telegram-user-123")

        val duplicate = findDuplicateTelegramAccount(
            accounts = listOf(existing),
            currentAccountId = "account-1",
            authenticatedTelegramUserId = "telegram-user-123"
        )

        assertNull(duplicate)
    }

    @Test
    fun backReturnsToPhoneEntryOnlyFromQrEmailAndTwoStepVerification() {
        assertTrue(shouldReturnToPhoneNumberEntry(TelegramAuthorizationState.WaitingForQrCode("tg://login")))
        assertTrue(shouldReturnToPhoneNumberEntry(TelegramAuthorizationState.WaitingForEmailAddress(false, false)))
        assertTrue(shouldReturnToPhoneNumberEntry(TelegramAuthorizationState.WaitingForEmailCode("a***@mail.com", 6)))
        assertTrue(shouldReturnToPhoneNumberEntry(TelegramAuthorizationState.WaitingForPassword))
        assertFalse(shouldReturnToPhoneNumberEntry(TelegramAuthorizationState.WaitingForPhoneNumber))
        assertFalse(shouldReturnToPhoneNumberEntry(TelegramAuthorizationState.WaitingForCode))
        assertFalse(shouldReturnToPhoneNumberEntry(TelegramAuthorizationState.Ready))
    }

    @Test
    fun distinctTelegramIdentitiesCanUseSeparateSlots() {
        val duplicate = findDuplicateTelegramAccount(
            accounts = listOf(telegramAccount("account-1", "telegram-user-123")),
            currentAccountId = "account-2",
            authenticatedTelegramUserId = "telegram-user-456"
        )

        assertNull(duplicate)
    }
}
