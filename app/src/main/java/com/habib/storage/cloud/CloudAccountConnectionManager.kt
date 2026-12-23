package com.habib.storage.cloud

/**
 * Small boundary around the encrypted credential store so connection lifecycle
 * behavior can be tested without depending on Android Keystore.
 */
interface CloudCredentialVault {
    fun save(accountId: String, credential: ByteArray)
    fun get(accountId: String): ByteArray?
    fun remove(accountId: String): Boolean
}

class EncryptedCloudCredentialVault(
    private val store: CloudCredentialStore
) : CloudCredentialVault {
    override fun save(accountId: String, credential: ByteArray) =
        store.save(accountId, credential)

    override fun get(accountId: String): ByteArray? = store.get(accountId)

    override fun remove(accountId: String): Boolean = store.remove(accountId)
}

/**
 * Coordinates account metadata with encrypted provider credentials.
 *
 * Provider-specific OAuth/login code should obtain the credential first, then
 * call markConnected. This class never initiates sign-in and never fabricates
 * a successful connection.
 */
class CloudAccountConnectionManager(
    private val accounts: CloudAccountRepository,
    private val credentials: CloudCredentialVault,
    private val clock: () -> Long = System::currentTimeMillis
) {
    @Synchronized
    fun markConnected(
        accountId: String,
        credential: ByteArray,
        accountHint: String? = null,
        providerAccountId: String? = null
    ) {
        require(credential.isNotEmpty()) { "Provider credential must not be empty." }
        val account = findAccount(accountId)

        credentials.save(accountId, credential)
        try {
            accounts.saveAccount(
                account.copy(
                    connectionState = CloudConnectionState.CONNECTED,
                    accountHint = accountHint?.trim()?.takeIf { it.isNotEmpty() },
                    providerAccountId = providerAccountId?.trim()?.takeIf { it.isNotEmpty() }
                        ?: account.providerAccountId,
                    connectedAtEpochMillis = clock()
                )
            )
        } catch (error: Exception) {
            runCatching { credentials.remove(accountId) }
            throw error
        }
    }

    @Synchronized
    fun markNeedsReauthentication(accountId: String) {
        val account = findAccount(accountId)
        accounts.saveAccount(account.copy(connectionState = CloudConnectionState.NEEDS_REAUTHENTICATION))
    }

    @Synchronized
    fun markError(accountId: String) {
        val account = findAccount(accountId)
        accounts.saveAccount(account.copy(connectionState = CloudConnectionState.ERROR))
    }

    @Synchronized
    fun disconnect(accountId: String) {
        TelegramCloudGallerySessionHolder.clear()
        val account = findAccount(accountId)
        accounts.saveAccount(
            account.copy(
                connectionState = CloudConnectionState.DISCONNECTED,
                accountHint = null,
                connectedAtEpochMillis = null
            )
        )
        check(credentials.remove(accountId)) { "Could not remove the saved provider credential." }
    }

    private fun findAccount(accountId: String): CloudAccount {
        require(accountId.isNotBlank()) { "Account id must not be blank." }
        return accounts.getAccounts().firstOrNull { it.id == accountId }
            ?: throw IllegalArgumentException("Cloud account was not found: $accountId")
    }
}
