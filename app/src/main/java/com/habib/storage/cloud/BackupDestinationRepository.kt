package com.habib.storage.cloud

import android.content.Context

/**
 * Persists the destination account IDs selected for automatic backup.
 * Account credentials are never stored here.
 */
class BackupDestinationRepository(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences(
        PREFERENCES_NAME,
        Context.MODE_PRIVATE
    )

    @Synchronized
    fun getSelectedAccountIds(): Set<String> =
        preferences.getStringSet(KEY_SELECTED_IDS, emptySet())?.toSet() ?: emptySet()

    @Synchronized
    fun saveSelectedAccountIds(accountIds: Set<String>) {
        check(
            preferences.edit()
                .putStringSet(KEY_SELECTED_IDS, accountIds.toSet())
                .commit()
        ) { "Could not persist automatic-backup destinations." }
    }

    @Synchronized
    fun removeAccountId(accountId: String) {
        saveSelectedAccountIds(getSelectedAccountIds() - accountId)
    }

    companion object {
        private const val PREFERENCES_NAME = "backup_destination_settings"
        private const val KEY_SELECTED_IDS = "automatic_backup_account_ids_v1"
    }
}


/** Only Telegram destinations are currently supported by automatic Vault backup. */
internal fun supportedAutomaticBackupAccounts(accounts: List<CloudAccount>): List<CloudAccount> =
    accounts.filter { it.provider == CloudProvider.TELEGRAM }
