package com.habib.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VaultBackNavigationPolicyTest {
    @Test
    fun interceptsBackWhileVaultIsUnlockedOrAnUnlockOperationIsBusy() {
        assertTrue(shouldInterceptVaultBack(isBusy = false, isUnlocked = true))
        assertTrue(shouldInterceptVaultBack(isBusy = true, isUnlocked = false))
        assertFalse(shouldInterceptVaultBack(isBusy = false, isUnlocked = false))
    }

    @Test
    fun busyOperationConsumesBackWithoutChangingAnyVaultDestination() {
        val states = listOf(
            Triple("Photos", true, false),
            Triple(null, true, false),
            Triple("Photos/2026", false, true),
            Triple(null, false, true)
        )
        states.forEach { (folder, cloudGalleryOpen, recycleBinOpen) ->
            assertEquals(
                VaultBackAction.NONE,
                resolveVaultBackAction(
                    isBusy = true,
                    isUnlocked = true,
                    currentFolder = folder,
                    cloudGalleryOpen = cloudGalleryOpen,
                    recycleBinOpen = recycleBinOpen
                )
            )
        }
    }

    @Test
    fun backClosesCloudGalleryBeforeOtherVaultDestinations() {
        assertEquals(
            VaultBackAction.CLOUD_GALLERY,
            resolveVaultBackAction(false, true, "Photos", true, true)
        )
    }

    @Test
    fun backReturnsFromRecycleBinBeforeParentFolder() {
        assertEquals(
            VaultBackAction.RECYCLE_BIN,
            resolveVaultBackAction(false, true, "Photos", false, true)
        )
    }

    @Test
    fun backMovesFromNestedFolderTowardVaultRoot() {
        assertEquals(
            VaultBackAction.PARENT_FOLDER,
            resolveVaultBackAction(false, true, "Photos/2026", false, false)
        )
    }

    @Test
    fun backAtVaultRootRequestsLockConfirmation() {
        assertEquals(
            VaultBackAction.LOCK_CONFIRMATION,
            resolveVaultBackAction(false, true, null, false, false)
        )
    }

    @Test
    fun lockedVaultDoesNotRequestAnotherBackAction() {
        assertEquals(
            VaultBackAction.NONE,
            resolveVaultBackAction(false, false, null, false, false)
        )
    }
}

class VaultSessionSecurityTest {
    @Test
    fun zeroesPassphraseBufferBeforeDroppingSessionReference() {
        val passphrase = "vault-secret".toCharArray()

        val cleared = clearVaultSessionPassphrase(passphrase)

        assertNull(cleared)
        assertEquals(CharArray(passphrase.size) { '\u0000' }.toList(), passphrase.toList())
    }

    @Test
    fun safelyHandlesMissingSessionPassphrase() {
        assertNull(clearVaultSessionPassphrase(null))
    }
}
