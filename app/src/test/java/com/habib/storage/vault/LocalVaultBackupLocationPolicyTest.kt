package com.habib.storage.vault

import android.net.Uri
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class LocalVaultBackupLocationPolicyTest {
    @Test
    fun acceptsPhoneInternalAndSdCardStorageTrees() {
        assertTrue(
            LocalVaultBackupLocationPolicy.isPhoneLocalTree(
                Uri.parse("content://com.android.externalstorage.documents/tree/primary%3A")
            )
        )
        assertTrue(
            LocalVaultBackupLocationPolicy.isPhoneLocalTree(
                Uri.parse("content://com.android.externalstorage.documents/tree/ABCD-1234%3A")
            )
        )
    }

    @Test
    fun rejectsCloudAndNonExternalStorageDocumentProviders() {
        assertFalse(
            LocalVaultBackupLocationPolicy.isPhoneLocalTree(
                Uri.parse("content://com.google.android.apps.docs.storage/tree/root")
            )
        )
        assertFalse(
            LocalVaultBackupLocationPolicy.isPhoneLocalTree(
                Uri.parse("content://com.dropbox.android.documents/tree/root")
            )
        )
        assertFalse(
            LocalVaultBackupLocationPolicy.isPhoneLocalTree(
                Uri.parse("content://com.android.providers.downloads.documents/tree/downloads")
            )
        )
        assertFalse(
            LocalVaultBackupLocationPolicy.isPhoneLocalTree(
                Uri.parse("file:///storage/emulated/0")
            )
        )
    }
}
