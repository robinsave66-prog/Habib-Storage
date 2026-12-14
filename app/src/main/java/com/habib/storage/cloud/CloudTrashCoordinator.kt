package com.habib.storage.cloud

/**
 * A provider-side item that has already been confirmed as trashed by its provider.
 * IDs are scoped to one connected account; display names are presentation data only.
 */
data class CloudTrashItem(
    val accountId: String,
    val provider: CloudProvider,
    val trashItemId: String,
    val originalRemoteObjectId: String,
    val displayName: String,
    val mimeType: String? = null,
    val sizeBytes: Long? = null,
    val deletedAtEpochMillis: Long? = null,
    val originalParentId: String? = null
) {
    init {
        require(accountId.isNotBlank())
        require(trashItemId.isNotBlank())
        require(originalRemoteObjectId.isNotBlank())
        require(displayName.isNotBlank())
        require(sizeBytes == null || sizeBytes >= 0L)
        require(deletedAtEpochMillis == null || deletedAtEpochMillis >= 0L)
    }
}

/** Provider operations are exposed individually so unsupported actions stay hidden. */
data class CloudTrashCapabilities(
    val canList: Boolean = false,
    val canMoveToTrash: Boolean = false,
    val canRestore: Boolean = false,
    val canPermanentlyDelete: Boolean = false
) {
    val isAvailable: Boolean
        get() = canList || canMoveToTrash || canRestore || canPermanentlyDelete
}

/**
 * Implementations must call the real provider API and return only provider-confirmed results.
 * No local deletion or Vault catalogue mutation is performed by this interface.
 */
interface CloudTrashProviderAdapter {
    val provider: CloudProvider

    fun capabilities(account: CloudAccount): CloudTrashCapabilities

    fun listTrashed(account: CloudAccount): List<CloudTrashItem> =
        throw UnsupportedOperationException("Listing provider trash is not supported.")

    fun moveToTrash(account: CloudAccount, remoteObjectId: String): CloudTrashItem =
        throw UnsupportedOperationException("Moving items to provider trash is not supported.")

    fun restore(account: CloudAccount, trashItemId: String): CloudTrashItem =
        throw UnsupportedOperationException("Restoring provider trash is not supported.")

    fun permanentlyDelete(account: CloudAccount, trashItemId: String) {
        throw UnsupportedOperationException("Permanent deletion is not supported.")
    }
}

class CloudTrashOperationException(message: String) : IllegalStateException(message)

/**
 * Account-scoped gateway for provider trash. It fails closed when an account is
 * missing/disconnected, an adapter is absent, or a provider has not advertised
 * the exact requested capability. It never falls back to local file deletion.
 */
class CloudTrashCoordinator(
    private val accounts: CloudAccountRepository,
    adapters: Collection<CloudTrashProviderAdapter>
) {
    private val adaptersByProvider: Map<CloudProvider, CloudTrashProviderAdapter> =
        adapters.associateBy { it.provider }.also {
            require(it.size == adapters.size) { "Only one cloud trash adapter may be registered per provider." }
        }

    fun capabilities(accountId: String): CloudTrashCapabilities {
        val (account, adapter) = resolve(accountId)
        return adapter.capabilities(account).takeIf { it.isAvailable } ?: CloudTrashCapabilities()
    }

    fun listTrashed(accountId: String): List<CloudTrashItem> {
        val (account, adapter) = requireCapability(accountId, CloudTrashCapabilities::canList, "list provider trash")
        return adapter.listTrashed(account).also { items ->
            require(items.map { it.trashItemId }.distinct().size == items.size) {
                "Provider returned duplicate trash item IDs."
            }
            items.forEach { validateItem(it, account) }
        }
    }

    fun moveToTrash(accountId: String, remoteObjectId: String): CloudTrashItem {
        require(remoteObjectId.isNotBlank()) { "Remote object ID must not be blank." }
        val (account, adapter) = requireCapability(
            accountId, CloudTrashCapabilities::canMoveToTrash, "move item to provider trash"
        )
        return adapter.moveToTrash(account, remoteObjectId).also { validateItem(it, account) }
    }

    fun restore(accountId: String, trashItemId: String): CloudTrashItem {
        require(trashItemId.isNotBlank()) { "Trash item ID must not be blank." }
        val (account, adapter) = requireCapability(
            accountId, CloudTrashCapabilities::canRestore, "restore provider trash"
        )
        return adapter.restore(account, trashItemId).also { validateItem(it, account) }
    }

    fun permanentlyDelete(accountId: String, trashItemId: String) {
        require(trashItemId.isNotBlank()) { "Trash item ID must not be blank." }
        val (account, adapter) = requireCapability(
            accountId, CloudTrashCapabilities::canPermanentlyDelete, "permanently delete provider trash"
        )
        adapter.permanentlyDelete(account, trashItemId)
    }

    private fun requireCapability(
        accountId: String,
        supported: (CloudTrashCapabilities) -> Boolean,
        operation: String
    ): Pair<CloudAccount, CloudTrashProviderAdapter> {
        val (account, adapter) = resolve(accountId)
        val capabilities = adapter.capabilities(account)
        if (!supported(capabilities)) {
            throw CloudTrashOperationException(
                "This connected provider account does not support: $operation."
            )
        }
        return account to adapter
    }

    private fun resolve(accountId: String): Pair<CloudAccount, CloudTrashProviderAdapter> {
        require(accountId.isNotBlank()) { "Cloud account ID must not be blank." }
        val account = accounts.getAccounts().firstOrNull { it.id == accountId }
            ?: throw CloudTrashOperationException("Cloud account was not found.")
        if (account.connectionState != CloudConnectionState.CONNECTED) {
            throw CloudTrashOperationException("Reconnect this cloud account before using its recycle bin.")
        }
        val adapter = adaptersByProvider[account.provider]
            ?: throw CloudTrashOperationException(
                "Provider recycle-bin integration is not available for this account yet."
            )
        return account to adapter
    }

    private fun validateItem(item: CloudTrashItem, account: CloudAccount) {
        if (item.accountId != account.id || item.provider != account.provider) {
            throw CloudTrashOperationException(
                "Provider returned an item belonging to a different account or provider."
            )
        }
    }
}
