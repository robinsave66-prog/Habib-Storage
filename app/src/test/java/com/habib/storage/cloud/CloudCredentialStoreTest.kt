package com.habib.storage.cloud

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CloudCredentialStoreTest {
    private val context: Context
        get() = ApplicationProvider.getApplicationContext()

    private lateinit var store: CloudCredentialStore

    @Before
    fun setUp() {
        File(context.noBackupFilesDir, "cloud_credentials_v1").deleteRecursively()
        store = CloudCredentialStore(context, TestKeyProvider())
    }

    @Test
    fun savesEncryptedCredentialAndReadsItBack() {
        val accountId = "telegram-account-1"
        val credential = "private-access-token-123".toByteArray()

        store.save(accountId, credential)

        val file = File(context.noBackupFilesDir, "cloud_credentials_v1")
            .listFiles()!!.single()
        assertFalse(String(file.readBytes()).contains(String(credential)))
        assertArrayEquals(credential, store.get(accountId))
    }

    @Test
    fun missingCredentialReturnsNullAndRemoveClearsSavedCredential() {
        assertNull(store.get("drive-account"))
        store.save("drive-account", byteArrayOf(1, 2, 3))

        assertTrue(store.remove("drive-account"))
        assertNull(store.get("drive-account"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsBlankAccountId() {
        store.get(" ")
    }

    private class TestKeyProvider : CloudCredentialKeyProvider {
        private val key: SecretKey = SecretKeySpec(ByteArray(32) { (it + 1).toByte() }, "AES")
        override fun getOrCreateKey(): SecretKey = key
    }
}
