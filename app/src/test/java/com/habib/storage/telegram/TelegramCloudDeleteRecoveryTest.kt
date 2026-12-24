package com.habib.storage.telegram

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TelegramCloudDeleteRecoveryTest {
    @Test
    fun treatsAlreadyMissingTelegramMessageAsSuccessfulDeleteCondition() {
        assertTrue(isTelegramMessageAlreadyMissing("Telegram request failed (404): Message not found"))
        assertTrue(isTelegramMessageAlreadyMissing("The selected Telegram Cloud file message was not found."))
    }

    @Test
    fun doesNotTreatUnrelatedTelegramErrorsAsSuccessfulDelete() {
        assertFalse(isTelegramMessageAlreadyMissing("Telegram request failed (500): Internal server error"))
        assertFalse(isTelegramMessageAlreadyMissing("Telegram request failed (403): Not enough rights"))
    }
}
