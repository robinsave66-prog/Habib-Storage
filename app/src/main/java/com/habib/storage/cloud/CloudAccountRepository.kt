package com.habib.storage.cloud

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * A cloud destination account. Authentication secrets are deliberately not part of
 * this model and must never be stored in this preferences file.
 */
data class CloudAccount(
    val id: String,
    val provider: CloudProvider,
    val displayName: String,
    val enabled: Boolean = true,
    val connectionState: CloudConnectionState = CloudConnectionState.DISCONNECTED,
    val accountHint: String? = null,
    /** Stable provider-issued account identity; never use displayName as identity. */
    val providerAccountId: String? = null,
    val connectedAtEpochMillis: Long? = null,
    /** Incremented whenever the Telegram identity in this account slot is invalidated. */
    val vaultBackupGeneration: Long = 0L
) {
    init {
        require(id.isNotBlank()) { "Account id must not be blank." }
        require(displayName.isNotBlank()) { "Account display name must not be blank." }
        require(vaultBackupGeneration >= 0L) { "Vault backup generation cannot be negative." }
    }

    companion object {
        fun new(
            provider: CloudProvider,
            displayName: String,
            enabled: Boolean = true
        ): CloudAccount = CloudAccount(
            id = UUID.randomUUID().toString(),
            provider = provider,
            displayName = displayName.trim(),
            enabled = enabled
        )
    }
}

enum class CloudProvider {
    TELEGRAM,
    GOOGLE_DRIVE,
    DROPBOX,
    ONE_DRIVE
}

enum class CloudConnectionState {
    DISCONNECTED,
    CONNECTED,
    NEEDS_REAUTHENTICATION,
    ERROR
}

/**
 * Persistence boundary for independently managed cloud destinations.
 *
 * Multiple accounts may use the same provider (including multiple Telegram
 * accounts). Enabling or disabling one account never changes another account.
 */
interface CloudAccountRepository {
    fun getAccounts(): List<CloudAccount>
    fun saveAccount(account: CloudAccount)
    fun setEnabled(accountId: String, enabled: Boolean)
    fun removeAccount(accountId: String): Boolean
}

/**
 * Stores account metadata only. OAuth tokens, Telegram credentials, passwords,
 * and other secrets must be stored separately using Android Keystore-backed
 * encryption; they are intentionally excluded from this class.
 */
class SharedPreferencesCloudAccountRepository(context: Context) : CloudAccountRepository {
    private val preferences: SharedPreferences = context.applicationContext
        .getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)

    @Synchronized
    override fun getAccounts(): List<CloudAccount> {
        val encoded = preferences.getString(KEY_ACCOUNTS, null) ?: return emptyList()
        return try {
            val array = JSONArray(encoded)
            buildList(array.length()) {
                for (index in 0 until array.length()) {
                    add(array.getJSONObject(index).toCloudAccount())
                }
            }
        } catch (error: Exception) {
            throw IllegalStateException("Saved cloud-account data is invalid; it was not overwritten.", error)
        }
    }

    @Synchronized
    override fun saveAccount(account: CloudAccount) {
        val accounts = getAccounts().toMutableList()
        val existingIndex = accounts.indexOfFirst { it.id == account.id }
        if (existingIndex >= 0) {
            accounts[existingIndex] = account
        } else {
            accounts += account
        }
        persist(accounts)
    }

    @Synchronized
    override fun setEnabled(accountId: String, enabled: Boolean) {
        val accounts = getAccounts().toMutableList()
        val index = accounts.indexOfFirst { it.id == accountId }
        require(index >= 0) { "Cloud account was not found: $accountId" }
        accounts[index] = accounts[index].copy(enabled = enabled)
        persist(accounts)
    }

    @Synchronized
    override fun removeAccount(accountId: String): Boolean {
        val accounts = getAccounts().toMutableList()
        val removed = accounts.removeAll { it.id == accountId }
        if (removed) persist(accounts)
        return removed
    }

    private fun persist(accounts: List<CloudAccount>) {
        val array = JSONArray()
        accounts.forEach { array.put(it.toJson()) }
        check(preferences.edit().putString(KEY_ACCOUNTS, array.toString()).commit()) {
            "Could not persist cloud-account metadata."
        }
    }

    private fun CloudAccount.toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("provider", provider.name)
        put("displayName", displayName)
        put("enabled", enabled)
        put("connectionState", connectionState.name)
        put("accountHint", accountHint ?: JSONObject.NULL)
        put("providerAccountId", providerAccountId ?: JSONObject.NULL)
        put("connectedAtEpochMillis", connectedAtEpochMillis ?: JSONObject.NULL)
        put("vaultBackupGeneration", vaultBackupGeneration)
    }

    private fun JSONObject.toCloudAccount(): CloudAccount = CloudAccount(
        id = getString("id"),
        provider = CloudProvider.valueOf(getString("provider")),
        displayName = getString("displayName"),
        enabled = getBoolean("enabled"),
        connectionState = CloudConnectionState.valueOf(getString("connectionState")),
        accountHint = if (isNull("accountHint")) null else getString("accountHint"),
        providerAccountId = if (!has("providerAccountId") || isNull("providerAccountId")) null else getString("providerAccountId"),
        connectedAtEpochMillis = if (isNull("connectedAtEpochMillis")) null
            else getLong("connectedAtEpochMillis"),
        vaultBackupGeneration = if (has("vaultBackupGeneration")) getLong("vaultBackupGeneration") else 0L
    )

    private companion object {
        const val PREFERENCES_NAME = "cloud_account_metadata"
        const val KEY_ACCOUNTS = "accounts_v1"
    }
}
