package com.habib.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File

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
        // Every kind production code launches must be registered; a missing
        // entry used to make beginExternalPicker throw and crash the caller.
        val productionKinds = setOf(
            "device-folder-browser",
            "device-gallery-permission",
            "device-gallery-trash",
            "device-gallery-rename",
            "device-gallery-vault-move",
            "device-gallery-folder",
            "download-location-folder",
            "installed-app-export",
            "private-vault-files",
            "private-vault-phone-folder",
            "private-vault-recovery-backup",
            "private-vault-recovery-restore",
            "private-vault-local-recovery-folder",
            "private-vault-copy-permission",
            "private-vault-move-permission",
            "private-vault-source-delete",
            "telegram-notification-permission",
            "telegram-upload-files",
            "telegram-recovery-export",
            "telegram-recovery-import"
        )
        assertEquals(productionKinds, VaultSessionSecurityPolicy.externalPickerKinds)
        val launcherIds = productionKinds.map {
            VaultSessionSecurityPolicy.externalPickerLauncherId(it)
        }
        assertEquals(productionKinds.size, launcherIds.filterNotNull().size)
        assertEquals(launcherIds.size, launcherIds.toSet().size)
        assertNull(VaultSessionSecurityPolicy.externalPickerLauncherId("unknown-picker"))
    }

    @Test
    fun galleryConsentOperationsHaveSeparateLauncherIdentities() {
        val ids = listOf(
            "device-gallery-permission",
            "device-gallery-trash",
            "device-gallery-rename",
            "device-gallery-vault-move"
        ).map { VaultSessionSecurityPolicy.externalPickerLauncherId(it) }
        assertEquals(4, ids.filterNotNull().size)
        assertEquals(ids.size, ids.toSet().size)
    }

    @Test
    fun outstandingPickerKeepsSlotUntilItsOwnCallbackArrives() {
        assertEquals(true, VaultSessionSecurityPolicy.shouldRejectNewExternalPicker(true, false))
        // Even an expired session is not reclaimed in the same process: its
        // late callback must not be able to consume a replacement token.
        assertEquals(true, VaultSessionSecurityPolicy.shouldRejectNewExternalPicker(true, true))
        // Only an expired session restored after process death may be reclaimed.
        assertEquals(
            false,
            VaultSessionSecurityPolicy.shouldRejectNewExternalPicker(
                hasOutstandingPicker = true,
                previousSessionExpired = true,
                previousSessionRestoredAfterProcessDeath = true
            )
        )
        assertEquals(
            true,
            VaultSessionSecurityPolicy.shouldRejectNewExternalPicker(
                hasOutstandingPicker = true,
                previousSessionExpired = false,
                previousSessionRestoredAfterProcessDeath = true
            )
        )
        assertEquals(false, VaultSessionSecurityPolicy.shouldRejectNewExternalPicker(false, false))
    }

    @Test
    fun everyPickerKindLiteralInProductionSourceIsRegistered() {
        // Scan the production sources so a newly added picker kind that was
        // forgotten in the registry fails here instead of crashing at runtime.
        val sourceRoot = generateSequence(File(System.getProperty("user.dir"))) { it.parentFile }
            .map { File(it, "app/src/main/java/com/habib/storage") }
            .firstOrNull { it.isDirectory }
            ?: File("src/main/java/com/habib/storage")
        assertEquals(true, sourceRoot.isDirectory)
        val kindLiteral = Regex(
            "\"((?:device|private|telegram|download|installed)-[a-z-]+)\""
        )
        val usedKinds = sourceRoot.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .flatMap { file -> kindLiteral.findAll(file.readText()).map { it.groupValues[1] } }
            .toSet() - setOf(
                "telegram-key-material", "device-gallery-consent",
                // PendingExpiredNoticeStore screen keys, not picker kinds:
                // they must never be added to the picker registry.
                "device-folder", "download-location", "installed-export",
                "private-vault", "telegram-upload"
            )
        assertEquals(VaultSessionSecurityPolicy.externalPickerKinds, usedKinds)
    }
}
