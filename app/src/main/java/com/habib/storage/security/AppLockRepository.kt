package com.habib.storage.security

import android.content.Context
import android.util.Base64
import com.habib.storage.cloud.VaultKeyDerivation
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Local app-entry lock. This credential is separate from both real and decoy
 * Private Vault passwords. Only a salted Argon2id-derived verifier is persisted.
 */
class AppLockRepository(context: Context) {
    private val preferences = context.applicationContext
        .getSharedPreferences("habib_storage_app_lock", Context.MODE_PRIVATE)
    private val kdf = VaultKeyDerivation()

    fun isConfigured(): Boolean =
        preferences.contains(KEY_SALT) && preferences.contains(KEY_VERIFIER)

    fun setup(password: CharArray, confirmation: CharArray) {
        require(password.contentEquals(confirmation)) { "Passwords do not match." }
        require(password.size >= MIN_PASSWORD_LENGTH) {
            "App password must contain at least $MIN_PASSWORD_LENGTH characters."
        }
        val salt = ByteArray(VaultKeyDerivationSaltLength).also { SecureRandom().nextBytes(it) }
        val header = com.habib.storage.cloud.VaultKdfHeader(
            com.habib.storage.cloud.VaultKdfHeader.CURRENT_FORMAT_VERSION,
            salt
        )
        val key = kdf.deriveKey(password, header)
        try {
            val verifier = MessageDigest.getInstance("SHA-256").digest(
                APP_LOCK_CONTEXT.toByteArray(Charsets.UTF_8) + key
            )
            preferences.edit()
                .putString(KEY_SALT, Base64.encodeToString(salt, Base64.NO_WRAP))
                .putString(KEY_VERIFIER, Base64.encodeToString(verifier, Base64.NO_WRAP))
                .apply()
        } finally {
            key.fill(0)
            password.fill('\u0000')
            confirmation.fill('\u0000')
        }
    }

    fun verify(password: CharArray): Boolean {
        val saltText = preferences.getString(KEY_SALT, null) ?: return false
        val verifierText = preferences.getString(KEY_VERIFIER, null) ?: return false
        return try {
            val salt = Base64.decode(saltText, Base64.NO_WRAP)
            val expected = Base64.decode(verifierText, Base64.NO_WRAP)
            if (salt.size != VaultKdfDerivationSaltLength || expected.size != 32) return false
            val header = com.habib.storage.cloud.VaultKdfHeader(
                com.habib.storage.cloud.VaultKdfHeader.CURRENT_FORMAT_VERSION,
                salt
            )
            val key = kdf.deriveKey(password, header)
            try {
                val actual = MessageDigest.getInstance("SHA-256").digest(
                    APP_LOCK_CONTEXT.toByteArray(Charsets.UTF_8) + key
                )
                MessageDigest.isEqual(expected, actual)
            } finally {
                key.fill(0)
            }
        } catch (_: Exception) {
            false
        } finally {
            password.fill('\u0000')
        }
    }

    companion object {
        const val MIN_PASSWORD_LENGTH = 12
        private const val VaultKeyDerivationSaltLength = 16
        private const val KEY_SALT = "salt_v1"
        private const val KEY_VERIFIER = "verifier_v1"
        private const val APP_LOCK_CONTEXT = "HabibStorage/AppEntryLock/v1"
    }
}
