package com.habib.storage.telegram

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class TelegramSessionFoundationTest {
    @Test
    fun tdlibParametersGateAllowsOnlyOneInFlightSubmission() {
        val gate = TdlibParametersSubmissionGate()
        org.junit.Assert.assertTrue(gate.begin())
        org.junit.Assert.assertFalse(gate.begin())
        gate.complete()
        org.junit.Assert.assertFalse(gate.begin())
    }

    @Test
    fun tdlibParametersGateAllowsRetryAfterFailedSubmission() {
        val gate = TdlibParametersSubmissionGate()
        org.junit.Assert.assertTrue(gate.begin())
        gate.fail()
        org.junit.Assert.assertTrue(gate.begin())
        gate.complete()
        org.junit.Assert.assertFalse(gate.begin())
    }

    @Test
    fun tdlibParametersGateResetsForANewSession() {
        val gate = TdlibParametersSubmissionGate()
        org.junit.Assert.assertTrue(gate.begin())
        gate.complete()
        gate.reset()
        org.junit.Assert.assertTrue(gate.begin())
    }

    @Test
    fun acceptsValidTelegramApiCredentials() {
        val credentials = TelegramApiCredentials(123456, "0123456789abcdef0123456789abcdef")
        assertEquals(123456, credentials.apiId)
    }

    @Test
    fun rejectsInvalidTelegramApiId() {
        assertThrows(IllegalArgumentException::class.java) {
            TelegramApiCredentials(0, "0123456789abcdef0123456789abcdef")
        }
    }

    @Test
    fun rejectsMalformedTelegramApiHash() {
        assertThrows(IllegalArgumentException::class.java) {
            TelegramApiCredentials(123456, "not-a-valid-hash")
        }
    }

    @Test
    fun createsIsolatedDirectoriesForEachAccount() {
        val first = TelegramSessionLocation.forAccount("11111111-1111-4111-8111-111111111111")
        val second = TelegramSessionLocation.forAccount("22222222-2222-4222-8222-222222222222")

        assertEquals("telegram/11111111-1111-4111-8111-111111111111/database", first.databaseDirectoryName)
        assertEquals("telegram/22222222-2222-4222-8222-222222222222/database", second.databaseDirectoryName)
    }

    @Test
    fun rejectsPathTraversalAccountIds() {
        assertThrows(IllegalArgumentException::class.java) {
            TelegramSessionLocation.forAccount("../../other-account")
        }
    }
}
