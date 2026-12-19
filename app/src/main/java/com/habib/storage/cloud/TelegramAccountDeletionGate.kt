package com.habib.storage.cloud

import android.content.Context

/**
 * Durable account-scoped barrier used during Telegram account deletion, logout,
 * and identity replacement. A failed transition intentionally leaves the barrier
 * in place so background work cannot recreate stale account data.
 */
internal object TelegramAccountDeletionGate {
    private const val PREFERENCES = "telegram_account_deletion_gate_v1"
    private const val KEY_DELETING = "deleting_account_ids"

    @Synchronized
    fun begin(context: Context, accountId: String) {
        require(accountId.isNotBlank())
        val preferences = context.applicationContext.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
        val deleting = preferences.getStringSet(KEY_DELETING, emptySet()).orEmpty().toMutableSet()
        deleting += accountId
        check(preferences.edit().putStringSet(KEY_DELETING, deleting).commit()) {
            "Could not safely pause background work for this Telegram account."
        }
    }

    fun isDeleting(context: Context, accountId: String): Boolean {
        if (accountId.isBlank()) return false
        return context.applicationContext.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
            .getStringSet(KEY_DELETING, emptySet()).orEmpty().contains(accountId)
    }

    @Synchronized
    fun complete(context: Context, accountId: String) {
        val preferences = context.applicationContext.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
        val deleting = preferences.getStringSet(KEY_DELETING, emptySet()).orEmpty().toMutableSet()
        if (deleting.remove(accountId)) {
            check(preferences.edit().putStringSet(KEY_DELETING, deleting).commit()) {
                "Account was removed, but its background-work safety marker could not be cleared."
            }
        }
    }
}
