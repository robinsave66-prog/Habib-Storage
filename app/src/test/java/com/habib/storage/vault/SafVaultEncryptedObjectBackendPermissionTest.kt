package com.habib.storage.vault

import android.net.Uri
import android.provider.DocumentsContract
import androidx.test.core.app.ApplicationProvider
import com.habib.storage.vault.SafVaultEncryptedObjectBackend
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SafVaultEncryptedObjectBackendPermissionTest {

    private val context
        get() = ApplicationProvider.getApplicationContext<android.content.Context>()

    @Test
    fun rejectsNonTreeUriBeforeAccessingProvider() {
        val uri = Uri.parse("content://com.example.documents/document/root")

        assertThrows(IllegalArgumentException::class.java) {
            SafVaultEncryptedObjectBackend(context, uri, "OriginalVault")
        }
    }

    @Test
    fun rejectsUnknownVaultNamespace() {
        val treeUri = Uri.parse(
            "content://com.android.externalstorage.documents/tree/primary%3ADocuments"
        )

        assertThrows(IllegalArgumentException::class.java) {
            SafVaultEncryptedObjectBackend(context, treeUri, "SharedVault")
        }
    }

    @Test
    fun rejectsTreeWithoutPersistedReadAndWriteGrant() {
        val treeUri = Uri.parse(
            "content://com.android.externalstorage.documents/tree/primary%3ADocuments"
        )

        assertThrows(IllegalStateException::class.java) {
            SafVaultEncryptedObjectBackend(context, treeUri, "OriginalVault")
        }
    }
}
