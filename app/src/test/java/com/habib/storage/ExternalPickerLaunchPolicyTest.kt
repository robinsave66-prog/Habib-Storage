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
    fun pickerResultRequiresExactTokenPickerKindAndLauncherIdentity() {
        assertEquals(true, VaultSessionSecurityPolicy.matchesExternalPickerToken(
            "token-current", "token-current", "private-vault-files", "private-vault-files",
            "launcher:private-vault-documents", "launcher:private-vault-documents"
        ))
        assertEquals(false, VaultSessionSecurityPolicy.matchesExternalPickerToken(
            "token-current", "token-old", "private-vault-files", "private-vault-files",
            "launcher:private-vault-documents", "launcher:private-vault-documents"
        ))
        assertEquals(false, VaultSessionSecurityPolicy.matchesExternalPickerToken(
            "token-current", null, "private-vault-files", "private-vault-files",
            "launcher:private-vault-documents", "launcher:private-vault-documents"
        ))
        assertEquals(false, VaultSessionSecurityPolicy.matchesExternalPickerToken(
            "token-current", "token-current", "private-vault-files", "device-folder-browser",
            "launcher:private-vault-documents", "launcher:device-folder-browser"
        ))
        assertEquals(false, VaultSessionSecurityPolicy.matchesExternalPickerToken(
            "token-current", "token-current", "private-vault-files", "private-vault-files",
            "launcher:private-vault-phone-folder", "launcher:private-vault-documents"
        ))
    }

    @Test
    fun everyRegisteredPickerLauncherHasItsOwnStableIdentity() {
        val launcherIds = listOf(
            "device-folder-browser",
            "private-vault-files",
            "private-vault-phone-folder",
            "private-vault-recovery-backup",
            "private-vault-recovery-restore",
            "private-vault-local-recovery-folder"
        ).map { VaultSessionSecurityPolicy.externalPickerLauncherId(it) }

        assertEquals(6, launcherIds.filterNotNull().size)
        assertEquals(launcherIds.size, launcherIds.toSet().size)
        assertNull(VaultSessionSecurityPolicy.externalPickerLauncherId("unknown-picker"))
    }

    @Test
    fun concurrentPickerCannotReplaceAnUnexpiredOutstandingPicker() {
        assertEquals(true, VaultSessionSecurityPolicy.shouldRejectNewExternalPicker(true, false))
        assertEquals(false, VaultSessionSecurityPolicy.shouldRejectNewExternalPicker(true, true))
        assertEquals(false, VaultSessionSecurityPolicy.shouldRejectNewExternalPicker(false, false))
    }
}
