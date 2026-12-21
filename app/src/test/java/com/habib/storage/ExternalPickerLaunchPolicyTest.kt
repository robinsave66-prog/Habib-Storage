package com.habib.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ExternalPickerLaunchPolicyTest {
    @Test
    fun launchFailureAlwaysRunsFinishAndClearsThePickerToken() {
        var began = 0
        var finished = 0
        val failure = launchExternalPickerWithCleanup(
            begin = { began++ },
            launch = { throw IllegalStateException("picker unavailable") },
            finish = { finished++ }
        )
        assertEquals(1, began)
        assertEquals(1, finished)
        assertEquals("picker unavailable", failure?.message)
    }

    @Test
    fun successfulLaunchDoesNotPrematurelyFinishThePicker() {
        var began = 0
        var finished = 0
        val failure = launchExternalPickerWithCleanup(
            begin = { began++ },
            launch = { },
            finish = { finished++ }
        )
        assertNull(failure)
        assertEquals(1, began)
        assertEquals(0, finished)
    }
    @Test
    fun pickerResultRequiresTheExactPersistedTokenAndPickerKind() {
        assertEquals(
            true,
            VaultSessionSecurityPolicy.matchesExternalPickerToken(
                storedToken = "token-current",
                expectedToken = "token-current",
                storedPickerKind = "vault-document",
                expectedPickerKind = "vault-document"
            )
        )
        assertEquals(
            false,
            VaultSessionSecurityPolicy.matchesExternalPickerToken(
                storedToken = "token-current",
                expectedToken = "token-old",
                storedPickerKind = "vault-document",
                expectedPickerKind = "vault-document"
            )
        )
        assertEquals(
            false,
            VaultSessionSecurityPolicy.matchesExternalPickerToken(
                storedToken = "token-current",
                expectedToken = null,
                storedPickerKind = "vault-document",
                expectedPickerKind = "vault-document"
            )
        )
        assertEquals(
            false,
            VaultSessionSecurityPolicy.matchesExternalPickerToken(
                storedToken = "token-current",
                expectedToken = "token-current",
                storedPickerKind = "vault-document",
                expectedPickerKind = "device-gallery"
            )
        )
    }

}
