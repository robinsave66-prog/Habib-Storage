package com.habib.storage.cloud

import android.content.Context
import java.nio.CharBuffer
import java.nio.charset.StandardCharsets

/**
 * Opt-in background credential for the Original Vault cloud backup worker.
 *
 * The password is stored only through CloudCredentialStore, which encrypts it
 * with an Android Keystore AES-GCM key in no-backup app-private storage.
 * Fake Vault credentials are never accepted by this API.
 */
class VaultCloudBackupCredentialStore(context: Context) {
    private val store = CloudCredentialStore(context.applicationContext)

    @Synchronized
    fun saveOriginalVaultPassword(passphrase: CharArray) {
        require(passphrase.size in 6..128) { "Original Vault password is invalid." }
        val encoded = StandardCharsets.UTF_8.encode(CharBuffer.wrap(passphrase))
        val bytes = ByteArray(encoded.remaining()).also { encoded.get(it) }
        try {
            store.save(CREDENTIAL_ID, bytes)
        } finally {
            bytes.fill(0)
            if (encoded.hasArray()) encoded.array().fill(0)
            passphrase.fill('\u0000')
        }
    }

    @Synchronized
    fun loadOriginalVaultPassword(): CharArray? {
        val bytes = store.get(CREDENTIAL_ID) ?: return null
        var decoded: CharArray? = null
        try {
            val buffer = StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes))
            decoded = CharArray(buffer.remaining()).also(buffer::get)
            if (buffer.hasArray()) buffer.array().fill('\u0000')
            val result = requireNotNull(decoded)
            require(result.size in 6..128) { "Saved Original Vault password is invalid." }
            decoded = null
            return result
        } finally {
            bytes.fill(0)
            decoded?.fill('\u0000')
        }
    }

    @Synchronized
    fun hasCredential(): Boolean = runCatching {
        store.get(CREDENTIAL_ID)?.let { bytes ->
            bytes.fill(0)
            true
        } ?: false
    }.getOrDefault(false)

    @Synchronized
    fun clear() {
        check(store.remove(CREDENTIAL_ID)) { "Could not remove the saved Vault backup credential." }
    }

    private companion object {
        const val CREDENTIAL_ID = "habib-storage-original-vault-auto-backup-password-v1"
    }
}
