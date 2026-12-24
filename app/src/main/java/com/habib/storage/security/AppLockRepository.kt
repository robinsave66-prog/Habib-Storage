package com.habib.storage.security

import android.content.Context
import android.util.Base64
import com.habib.storage.vault.security.VaultKeyDerivation
import com.habib.storage.vault.security.VaultKdfHeader
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Local app-entry lock. This credential is separate from both real and decoy
 * Private Vault passwords. Only salted Argon2id-derived verifiers are persisted.
 *
 * The one-time recovery code resets App Lock only. It never derives, resets,
 * or decrypts either Private Vault.
 */
class AppLockRepository(
    context: Context,
    private val currentTimeMillis: () -> Long = System::currentTimeMillis
) {
    private val preferences = context.applicationContext
        .getSharedPreferences("habib_storage_app_lock", Context.MODE_PRIVATE)
    private val kdf = VaultKeyDerivation()
    private val random = SecureRandom()

    fun isConfigured(): Boolean =
        preferences.contains(KEY_SALT) && preferences.contains(KEY_VERIFIER)

    fun isDisabledByUser(): Boolean = preferences.getBoolean(KEY_DISABLED_BY_USER, false)

    /**
     * Creates App Lock and returns a high-entropy recovery code.
     * The caller must show this code once and ask the user to save it securely.
     */
    fun setup(password: CharArray, confirmation: CharArray): String {
        require(password.contentEquals(confirmation)) { "Passwords do not match." }
        require(password.size >= MIN_PASSWORD_LENGTH) {
            "App password must contain at least $MIN_PASSWORD_LENGTH characters."
        }
        val recoveryCode = generateRecoveryCode()
        try {
            persistCredentials(password, recoveryCode)
            return recoveryCode
        } finally {
            password.fill('\u0000')
            confirmation.fill('\u0000')
        }
    }

    fun verify(password: CharArray): Boolean {
        return try {
            if (remainingLockoutMillis() > 0L) return false
            val valid = verifySecret(password, KEY_SALT, KEY_VERIFIER, APP_LOCK_CONTEXT)
            if (valid) clearFailedAttempts() else recordFailedAttempt()
            valid
        } finally {
            password.fill('\u0000')
        }
    }

    fun remainingLockoutMillis(): Long =
        (preferences.getLong(KEY_LOCKOUT_UNTIL, 0L) - currentTimeMillis()).coerceAtLeast(0L)

    fun isTemporarilyLockedOut(): Boolean = remainingLockoutMillis() > 0L

    private fun recordFailedAttempt() {
        val failures = preferences.getInt(KEY_FAILED_ATTEMPTS, 0) + 1
        if (failures < MAX_FAILED_ATTEMPTS) {
            preferences.edit().putInt(KEY_FAILED_ATTEMPTS, failures).commit()
            return
        }
        val level = (preferences.getInt(KEY_LOCKOUT_COUNT, 0) + 1).coerceAtMost(MAX_LOCKOUT_LEVEL)
        val duration = (BASE_LOCKOUT_MILLIS * (1L shl (level - 1))).coerceAtMost(MAX_LOCKOUT_MILLIS)
        preferences.edit().putInt(KEY_FAILED_ATTEMPTS, 0).putInt(KEY_LOCKOUT_COUNT, level)
            .putLong(KEY_LOCKOUT_UNTIL, currentTimeMillis() + duration).commit()
    }

    private fun clearFailedAttempts() {
        preferences.edit().remove(KEY_FAILED_ATTEMPTS).remove(KEY_LOCKOUT_COUNT).remove(KEY_LOCKOUT_UNTIL).commit()
    }

    /** Change App Lock only after authenticating the current App Lock password. */
    fun changePassword(current: CharArray, next: CharArray, confirmation: CharArray) {
        try {
            require(next.contentEquals(confirmation)) { "Passwords do not match." }
            require(next.size >= MIN_PASSWORD_LENGTH) {
                "App password must contain at least $MIN_PASSWORD_LENGTH characters."
            }
            if (!verifySecret(current, KEY_SALT, KEY_VERIFIER, APP_LOCK_CONTEXT)) {
                throw SecurityException("Current App Lock password is incorrect.")
            }
            persistPasswordVerifier(next)
        } finally {
            current.fill('\u0000')
            next.fill('\u0000')
            confirmation.fill('\u0000')
        }
    }

    /** Disables App Lock only after verifying its current password. */
    fun disable(password: CharArray) {
        try {
            if (!verifySecret(password, KEY_SALT, KEY_VERIFIER, APP_LOCK_CONTEXT)) {
                throw SecurityException("Current App Lock password is incorrect.")
            }
            val saved = preferences.edit()
                .remove(KEY_SALT)
                .remove(KEY_VERIFIER)
                .remove(KEY_RECOVERY_SALT)
                .remove(KEY_RECOVERY_VERIFIER)
                .putBoolean(KEY_BIOMETRIC_ENABLED, false)
                .putBoolean(KEY_DISABLED_BY_USER, true)
                .commit()
            check(saved) { "Unable to disable App Lock securely." }
        } finally {
            password.fill('\u0000')
        }
    }

    fun isBiometricEnabled(): Boolean =
        isConfigured() && preferences.getBoolean(KEY_BIOMETRIC_ENABLED, false)

    fun setBiometricEnabled(enabled: Boolean) {
        check(isConfigured()) { "Set an App Lock password before enabling fingerprint unlock." }
        val saved = preferences.edit().putBoolean(KEY_BIOMETRIC_ENABLED, enabled).commit()
        check(saved) { "Unable to save biometric setting." }
    }

    /**
     * Replaces only the App Lock password after validating the one-time recovery
     * code. A fresh recovery code is returned; the previous code is invalidated.
     */
    fun recover(
        recoveryCode: CharArray,
        newPassword: CharArray,
        confirmation: CharArray
    ): String {
        try {
            require(newPassword.contentEquals(confirmation)) { "Passwords do not match." }
            require(newPassword.size >= MIN_PASSWORD_LENGTH) {
                "App password must contain at least $MIN_PASSWORD_LENGTH characters."
            }
            if (!verifySecret(
                    recoveryCode,
                    KEY_RECOVERY_SALT,
                    KEY_RECOVERY_VERIFIER,
                    RECOVERY_CONTEXT
                )
            ) {
                throw SecurityException("Invalid recovery code.")
            }
            val nextRecoveryCode = generateRecoveryCode()
            persistCredentials(newPassword, nextRecoveryCode)
            return nextRecoveryCode
        } finally {
            recoveryCode.fill('\u0000')
            newPassword.fill('\u0000')
            confirmation.fill('\u0000')
        }
    }

    private fun persistPasswordVerifier(password: CharArray) {
        val salt = randomSalt()
        val verifier = deriveVerifier(password, salt, APP_LOCK_CONTEXT)
        try {
            val saved = preferences.edit()
                .putString(KEY_SALT, encode(salt))
                .putString(KEY_VERIFIER, encode(verifier))
                .putBoolean(KEY_DISABLED_BY_USER, false)
                .commit()
            check(saved) { "Unable to securely save the new App Lock password." }
            clearFailedAttempts()
        } finally {
            salt.fill(0)
            verifier.fill(0)
        }
    }

    private fun persistCredentials(password: CharArray, recoveryCode: String) {
        val passwordSalt = randomSalt()
        val recoverySalt = randomSalt()
        val passwordVerifier = deriveVerifier(password, passwordSalt, APP_LOCK_CONTEXT)
        val recoveryChars = recoveryCode.toCharArray()
        val recoveryVerifier = try {
            deriveVerifier(recoveryChars, recoverySalt, RECOVERY_CONTEXT)
        } finally {
            recoveryChars.fill('\u0000')
        }

        try {
            val saved = preferences.edit()
                .putString(KEY_SALT, encode(passwordSalt))
                .putString(KEY_VERIFIER, encode(passwordVerifier))
                .putString(KEY_RECOVERY_SALT, encode(recoverySalt))
                .putString(KEY_RECOVERY_VERIFIER, encode(recoveryVerifier))
                .putBoolean(KEY_DISABLED_BY_USER, false)
                .commit()
            check(saved) { "Unable to securely save App Lock credentials." }
            clearFailedAttempts()
        } finally {
            passwordVerifier.fill(0)
            recoveryVerifier.fill(0)
            passwordSalt.fill(0)
            recoverySalt.fill(0)
        }
    }

    private fun verifySecret(
        secret: CharArray,
        saltKey: String,
        verifierKey: String,
        context: String
    ): Boolean {
        val saltText = preferences.getString(saltKey, null) ?: return false
        val verifierText = preferences.getString(verifierKey, null) ?: return false
        return try {
            val salt = Base64.decode(saltText, Base64.NO_WRAP)
            val expected = Base64.decode(verifierText, Base64.NO_WRAP)
            if (salt.size != VaultKdfHeader.SALT_LENGTH_BYTES || expected.size != 32) {
                return false
            }
            val actual = deriveVerifier(secret, salt, context)
            try {
                MessageDigest.isEqual(expected, actual)
            } finally {
                actual.fill(0)
                expected.fill(0)
                salt.fill(0)
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun deriveVerifier(secret: CharArray, salt: ByteArray, context: String): ByteArray {
        val key = kdf.deriveKey(
            secret,
            VaultKdfHeader(VaultKdfHeader.CURRENT_FORMAT_VERSION, salt)
        )
        return try {
            MessageDigest.getInstance("SHA-256").digest(
                context.toByteArray(Charsets.UTF_8) + key
            )
        } finally {
            key.fill(0)
        }
    }

    private fun randomSalt(): ByteArray =
        ByteArray(VaultKdfHeader.SALT_LENGTH_BYTES).also(random::nextBytes)

    private fun generateRecoveryCode(): String {
        val bytes = ByteArray(RECOVERY_CODE_BYTES).also(random::nextBytes)
        return try {
            bytes.joinToString("") { "%02X".format(it.toInt() and 0xff) }
        } finally {
            bytes.fill(0)
        }
    }

    private fun encode(bytes: ByteArray): String =
        Base64.encodeToString(bytes, Base64.NO_WRAP)

    companion object {
        const val MIN_PASSWORD_LENGTH = 6
        private const val RECOVERY_CODE_BYTES = 32
        private const val KEY_SALT = "salt_v1"
        private const val KEY_VERIFIER = "verifier_v1"
        private const val KEY_RECOVERY_SALT = "recovery_salt_v1"
        private const val KEY_RECOVERY_VERIFIER = "recovery_verifier_v1"
        private const val KEY_BIOMETRIC_ENABLED = "biometric_enabled_v1"
        private const val KEY_DISABLED_BY_USER = "disabled_by_user_v1"
        private const val KEY_FAILED_ATTEMPTS = "failed_attempts_v1"
        private const val KEY_LOCKOUT_COUNT = "lockout_count_v1"
        private const val KEY_LOCKOUT_UNTIL = "lockout_until_v1"
        private const val MAX_FAILED_ATTEMPTS = 5
        private const val BASE_LOCKOUT_MILLIS = 30_000L
        private const val MAX_LOCKOUT_MILLIS = 15 * 60_000L
        private const val MAX_LOCKOUT_LEVEL = 6
        private const val APP_LOCK_CONTEXT = "HabibStorage/AppEntryLock/v1"
        private const val RECOVERY_CONTEXT = "HabibStorage/AppEntryLockRecovery/v1"
    }
}
