package com.habib.storage.cloud

import android.content.Context

/** Persistent, Vault-specific throttling for password guesses across Original and Fake Vault. */
internal class VaultUnlockLockout(
    context: Context,
    private val currentTimeMillis: () -> Long = System::currentTimeMillis
) {
    private val preferences = context.applicationContext
        .getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)

    @Synchronized
    fun requireUnlocked() {
        val remaining = remainingLockoutMillis()
        if (remaining > 0L) {
            val seconds = ((remaining + 999L) / 1000L).coerceAtLeast(1L)
            throw VaultTemporarilyLockedException(
                "Vault is temporarily locked after repeated incorrect passwords. Try again in $seconds seconds."
            )
        }
    }

    @Synchronized
    fun recordFailure() {
        val failures = preferences.getInt(KEY_FAILED_ATTEMPTS, 0) + 1
        if (failures < MAX_FAILED_ATTEMPTS) {
            check(preferences.edit().putInt(KEY_FAILED_ATTEMPTS, failures).commit()) {
                "Could not securely save Vault sign-in protection."
            }
            return
        }
        val level = (preferences.getInt(KEY_LOCKOUT_COUNT, 0) + 1).coerceAtMost(MAX_LOCKOUT_LEVEL)
        val duration = (BASE_LOCKOUT_MILLIS * (1L shl (level - 1))).coerceAtMost(MAX_LOCKOUT_MILLIS)
        check(preferences.edit()
            .putInt(KEY_FAILED_ATTEMPTS, 0)
            .putInt(KEY_LOCKOUT_COUNT, level)
            .putLong(KEY_LOCKOUT_UNTIL, currentTimeMillis() + duration)
            .commit()) { "Could not securely save Vault sign-in protection." }
    }

    @Synchronized
    fun recordSuccess() {
        check(preferences.edit()
            .remove(KEY_FAILED_ATTEMPTS)
            .remove(KEY_LOCKOUT_COUNT)
            .remove(KEY_LOCKOUT_UNTIL)
            .commit()) { "Could not reset Vault sign-in protection." }
    }

    @Synchronized
    fun remainingLockoutMillis(): Long =
        (preferences.getLong(KEY_LOCKOUT_UNTIL, 0L) - currentTimeMillis()).coerceAtLeast(0L)

    companion object {
        private const val PREFERENCES = "habib_storage_vault_unlock"
        private const val KEY_FAILED_ATTEMPTS = "failed_attempts_v1"
        private const val KEY_LOCKOUT_COUNT = "lockout_count_v1"
        private const val KEY_LOCKOUT_UNTIL = "lockout_until_v1"
        private const val MAX_FAILED_ATTEMPTS = 5
        private const val BASE_LOCKOUT_MILLIS = 30_000L
        private const val MAX_LOCKOUT_MILLIS = 15 * 60_000L
        private const val MAX_LOCKOUT_LEVEL = 6
    }
}

internal class VaultTemporarilyLockedException(message: String) : IllegalStateException(message)

internal class VaultRestoreRequiredException(message: String) : IllegalStateException(message)
