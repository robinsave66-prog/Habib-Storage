package com.habib.storage.vault

import org.junit.Assert.assertEquals
import org.junit.Test

class PendingVaultImportBatchPolicyTest {
    @Test
    fun failedQueueItemDoesNotBlockFollowingImports() {
        val attempted = mutableListOf<String>()

        PendingVaultImportBatchPolicy.forEachContinuing(listOf("corrupt", "first", "second")) { item ->
            attempted += item
            if (item == "corrupt") error("simulated damaged encrypted queue item")
        }

        assertEquals(listOf("corrupt", "first", "second"), attempted)
    }

    @Test
    fun galleryOriginalRemovalIsBlockedUntilVaultCopyIsVerified() {
        assertEquals(false, VaultGalleryHidePolicy.canRequestOriginalRemoval(isVaultCopyVerified = false))
        assertEquals(true, VaultGalleryHidePolicy.canRequestOriginalRemoval(isVaultCopyVerified = true))
    }
}
