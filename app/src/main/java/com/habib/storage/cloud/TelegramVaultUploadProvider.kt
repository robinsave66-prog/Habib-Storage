package com.habib.storage.cloud

import com.habib.storage.TelegramFileLimitPolicy

import android.content.Context
import com.habib.storage.telegram.TdLibTelegramPersonalAccountClient
import com.habib.storage.telegram.TelegramTdLibSessionRegistry
import com.habib.storage.telegram.TelegramApiCredentials
import com.habib.storage.telegram.TelegramSessionLocation
import com.habib.storage.telegram.TelegramRemoteDocument
import com.habib.storage.telegram.TelegramVaultManifestLocator
import com.habib.storage.vault.VaultCatalogFile
import com.habib.storage.vault.VaultCatalog
import com.habib.storage.vault.VaultCatalogCodec
import com.habib.storage.vault.VaultFileCrypto
import com.habib.storage.vault.VaultDestinationCopy
import com.habib.storage.vault.VaultRemoteCopyStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.UUID

/**
 * Stores only the private channel ID for each connected Telegram account.
 * The ID is metadata, not a credential; TDLib authentication remains in its
 * separately encrypted session database.
 */
class TelegramVaultChannelRepository(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences(
        "telegram_vault_channels_v1",
        Context.MODE_PRIVATE
    )

    @Synchronized
    fun getChannelId(accountId: String): Long? {
        require(accountId.isNotBlank())
        val raw = preferences.getString(key(accountId), null) ?: return null
        return raw.toLongOrNull()?.takeIf { it != 0L }
    }

    @Synchronized
    fun saveChannelId(accountId: String, channelId: Long) {
        require(accountId.isNotBlank())
        require(channelId != 0L)
        check(preferences.edit()
            .putString(key(accountId), channelId.toString())
            .putBoolean(everKey(accountId), true)
            .commit()) {
            "Could not save the Telegram Vault channel reference."
        }
    }

    @Synchronized
    fun clearChannelId(accountId: String) {
        require(accountId.isNotBlank())
        // Identity cleanup calls this when an account slot is deleted or signed into
        // a different Telegram identity. Remove its history and any pending recovery
        // permission too, so the next identity can initialize as a first-time account.
        check(preferences.edit()
            .remove(key(accountId))
            .remove(everKey(accountId))
            .remove(recoveryAuthorizationKey(accountId))
            .commit()) {
            "Could not clear the Telegram Vault channel reference."
        }
    }

    /** True when this account has ever had a saved Vault destination reference. */
    @Synchronized
    fun hasEverSavedChannelReference(accountId: String): Boolean {
        require(accountId.isNotBlank())
        return preferences.getBoolean(everKey(accountId), false) ||
            preferences.contains(key(accountId))
    }

    /** Explicitly authorizes one account-scoped attempt to replace a permanently lost channel. */
    @Synchronized
    fun authorizeChannelRecovery(accountId: String) {
        require(accountId.isNotBlank())
        check(hasEverSavedChannelReference(accountId)) {
            "A Telegram Vault channel must have existed before recovery can be authorized."
        }
        check(preferences.edit().putBoolean(recoveryAuthorizationKey(accountId), true).commit()) {
            "Could not save the one-time Telegram Vault recovery authorization."
        }
    }

    @Synchronized
    fun hasChannelRecoveryAuthorization(accountId: String): Boolean {
        require(accountId.isNotBlank())
        return preferences.getBoolean(recoveryAuthorizationKey(accountId), false)
    }

    /** Consumes authorization only after a complete discovery produces a safe resolution. */
    @Synchronized
    fun consumeChannelRecoveryAuthorization(accountId: String): Boolean {
        require(accountId.isNotBlank())
        if (!preferences.getBoolean(recoveryAuthorizationKey(accountId), false)) return false
        check(preferences.edit().remove(recoveryAuthorizationKey(accountId)).commit()) {
            "Could not consume the one-time Telegram Vault recovery authorization."
        }
        return true
    }

    @Synchronized
    fun clearChannelRecoveryAuthorization(accountId: String) {
        require(accountId.isNotBlank())
        check(preferences.edit().remove(recoveryAuthorizationKey(accountId)).commit()) {
            "Could not clear the Telegram Vault recovery authorization."
        }
    }

    private fun recoveryAuthorizationKey(accountId: String) = "recovery_authorized_" + UUID.nameUUIDFromBytes(
        accountId.toByteArray(Charsets.UTF_8)
    ).toString()

    private fun everKey(accountId: String) = "ever_channel_" + UUID.nameUUIDFromBytes(
        accountId.toByteArray(Charsets.UTF_8)
    ).toString()

    private fun key(accountId: String) = "channel_" + UUID.nameUUIDFromBytes(
        accountId.toByteArray(Charsets.UTF_8)
    ).toString()
}

/** Resolves the already-authenticated TDLib client owned by a Telegram account session. */
fun interface TelegramTdLibClientResolver {
    fun resolve(accountId: String): TdLibTelegramPersonalAccountClient?
}

/** Resolves the process-wide TDLib session kept alive across screen navigation. */
class RegisteredTelegramTdLibClientResolver(
    private val context: Context
) : TelegramTdLibClientResolver {
    override fun resolve(accountId: String): TdLibTelegramPersonalAccountClient {
        val client = TelegramTdLibSessionRegistry.getOrCreate(context.applicationContext, accountId)
        runBlocking(Dispatchers.IO) {
            client.start(
                TelegramApiCredentials.fromBuildConfig(),
                TelegramSessionLocation.forAccount(accountId)
            )
        }
        return client
    }
}

/**
 * Concrete Telegram adapter for the existing Vault upload coordinator.
 *
 * It accepts only the already-encrypted staged object, writes it to a short-lived
 * private cache file, sends it as an opaque generic document, and returns VERIFIED
 * only after TDLib reports the remote upload complete and the byte size matches.
 */
class TelegramVaultUploadProvider(
    private val clients: TelegramTdLibClientResolver,
    private val channels: TelegramVaultChannelRepository,
    private val cacheDirectory: File,
    private val vaultPassphraseProvider: (() -> CharArray)? = null,
    private val isPremiumAccount: (String) -> Boolean = { false }
) : VaultUploadProvider {

    override fun uploadAndVerify(
        account: CloudAccount,
        file: VaultCatalogFile,
        encryptedBytes: InputStream
    ): VaultDestinationCopy = uploadAndVerify(account, file, encryptedBytes, null)

    @Synchronized
    override fun uploadAndVerify(
        account: CloudAccount,
        file: VaultCatalogFile,
        encryptedBytes: InputStream,
        previousRemoteObjectId: String?
    ): VaultDestinationCopy {
        require(account.provider == CloudProvider.TELEGRAM) {
            "Telegram upload provider received a non-Telegram account."
        }
        require(account.enabled && account.connectionState == CloudConnectionState.CONNECTED) {
            "Telegram account is not connected."
        }
        require(file.fileId.isNotBlank() && file.encryptedObjectSizeBytes > 0L)
        val fileLimitError = TelegramFileLimitPolicy.validate(
            file.encryptedObjectSizeBytes,
            isPremiumAccount(account.id)
        )
        require(fileLimitError == null) {
            fileLimitError ?: "Encrypted Vault file exceeds the Telegram per-file limit."
        }
        check(cacheDirectory.isDirectory || cacheDirectory.mkdirs()) {
            "Could not prepare temporary encrypted upload storage."
        }
        val client = clients.resolve(account.id)
            ?: error("Telegram session is not active. Reopen the Telegram account and retry.")

        val channelId = resolveOrCreateTelegramVaultChannel(
            client = client,
            accountId = account.id,
            channels = channels,
            cacheDirectory = cacheDirectory,
            passphraseProvider = vaultPassphraseProvider
        )

        // Stable per file/account generation: a retry finds and resumes the same Telegram
        // message instead of creating a second opaque document.
        var opaqueName = telegramVaultOpaqueFileName(
            account.id, account.vaultBackupGeneration, file.fileId
        )
        var existingMessageId: Long? = null
        previousRemoteObjectId?.split(':')?.let { parts ->
            val previousChatId = parts.getOrNull(0)?.toLongOrNull()
            val previousMessageId = parts.getOrNull(1)?.toLongOrNull()
            if (previousChatId == channelId && previousMessageId != null && previousMessageId > 0L) {
                runBlocking(Dispatchers.IO) {
                    client.findEncryptedDocumentFileName(channelId, previousMessageId, file.encryptedObjectSizeBytes)
                }?.let { previousName ->
                    opaqueName = previousName
                    existingMessageId = previousMessageId
                }
            }
        }
        val (stagingDirectory, temporary) =
            createTelegramUploadStagingFile(cacheDirectory, opaqueName)
        try {
            FileOutputStream(temporary).use { output ->
                encryptedBytes.copyTo(output, DEFAULT_BUFFER_SIZE)
                output.fd.sync()
            }
            check(temporary.length() == file.encryptedObjectSizeBytes) {
                "Encrypted staged object size does not match the Vault catalogue."
            }

            val uploaded = runBlocking(Dispatchers.IO) {
                client.awaitReady()
                client.uploadEncryptedDocument(
                    channelId,
                    temporary,
                    opaqueName,
                    existingMessageId = existingMessageId
                )
            }
            check(uploaded.chatId == channelId)
            check(uploaded.sizeBytes == file.encryptedObjectSizeBytes)
            check(uploaded.remoteFileId.isNotBlank())

            return VaultDestinationCopy(
                accountId = account.id,
                remoteObjectId = "${uploaded.chatId}:${uploaded.messageId}",
                status = VaultRemoteCopyStatus.VERIFIED,
                uploadedBytes = uploaded.sizeBytes,
                actualRemoteSizeBytes = uploaded.sizeBytes,
                lastVerifiedAtEpochMillis = System.currentTimeMillis()
            )
        } finally {
            temporary.delete()
            stagingDirectory.delete()
        }
    }

    companion object {
        private const val DEFAULT_BUFFER_SIZE = 128 * 1024
    }
}


internal enum class CachedTelegramVaultChannelDecision { USE_SAVED, RETAIN_REFERENCE_AND_FAIL }

internal fun cachedTelegramVaultChannelDecision(isAvailable: Boolean): CachedTelegramVaultChannelDecision =
    if (isAvailable) CachedTelegramVaultChannelDecision.USE_SAVED
    else CachedTelegramVaultChannelDecision.RETAIN_REFERENCE_AND_FAIL

/** Recovery authorization deliberately bypasses even a reachable cached channel. */
internal fun shouldUseCachedTelegramVaultChannel(
    isAvailable: Boolean,
    recoveryAuthorized: Boolean
): Boolean = isAvailable && !recoveryAuthorized

internal data class TelegramVaultChannelMatch(
    val chatId: Long,
    val fileCount: Int,
    val manifestDateEpochSeconds: Long
)

/**
 * Select the strongest password-matching Vault: most recoverable files first,
 * then the oldest known manifest as the original-channel tie breaker.
 */
internal fun selectPreferredTelegramVaultChannelId(matches: List<TelegramVaultChannelMatch>): Long? {
    require(matches.map { it.chatId }.distinct().size == matches.size) {
        "Telegram Vault discovery returned duplicate references for one channel."
    }
    return matches.sortedWith(
        compareByDescending<TelegramVaultChannelMatch> { it.fileCount }
            .thenBy { if (it.manifestDateEpochSeconds > 0L) it.manifestDateEpochSeconds else Long.MAX_VALUE }
            .thenBy { it.chatId }
    ).firstOrNull()?.chatId
}

internal fun canCreateFirstTelegramVaultChannel(
    hasEverSavedReference: Boolean,
    hasSavedReference: Boolean,
    hasPotentialExistingChannel: Boolean = false,
    discoveryComplete: Boolean,
    candidateCount: Int
): Boolean = discoveryComplete &&
    !hasEverSavedReference &&
    !hasSavedReference &&
    !hasPotentialExistingChannel &&
    candidateCount == 0

internal fun canCreateReplacementTelegramVaultChannel(
    explicitlyAuthorized: Boolean,
    discoveryComplete: Boolean,
    candidateCount: Int,
    cachedChannelAvailable: Boolean = false
): Boolean = explicitlyAuthorized && discoveryComplete &&
    candidateCount == 0 && !cachedChannelAvailable

internal fun selectUniqueTelegramVaultChannelId(matchingChatIds: List<Long>): Long? {
    require(matchingChatIds.distinct().size == matchingChatIds.size) {
        "Telegram Vault discovery returned duplicate channel references."
    }
    require(matchingChatIds.size <= 1) {
        "More than one Telegram Vault channel matches this password. Resolve the duplicate channels before uploading."
    }
    return matchingChatIds.singleOrNull()
}

/**
 * Reuses an existing private Vault channel only after its encrypted manifest decrypts
 * with the current Vault password and every remote reference maps back to that channel.
 */
private fun resolveOrCreateTelegramVaultChannel(
    client: TdLibTelegramPersonalAccountClient,
    accountId: String,
    channels: TelegramVaultChannelRepository,
    cacheDirectory: File,
    passphraseProvider: (() -> CharArray)?
): Long {
    val hadPreviousReference = channels.hasEverSavedChannelReference(accountId)
    var recoveryAuthorized = channels.hasChannelRecoveryAuthorization(accountId)
    var cachedChannelAvailable = false
    channels.getChannelId(accountId)?.let { cachedChannelId ->
        val stillAvailable = runBlocking(Dispatchers.IO) {
            client.isPrivateVaultChannelAvailable(cachedChannelId)
        }
        cachedChannelAvailable = stillAvailable
        if (shouldUseCachedTelegramVaultChannel(stillAvailable, recoveryAuthorized)) {
            // Without an explicit recovery request, a reachable saved destination is
            // the fast path. Recovery authorization intentionally forces full discovery.
            channels.clearChannelRecoveryAuthorization(accountId)
            return cachedChannelId
        }
        if (!stillAvailable) {
            recoveryAuthorized = channels.hasChannelRecoveryAuthorization(accountId)
            check(recoveryAuthorized) {
                "The saved Telegram Vault channel is unavailable. Its reference was retained. If Telegram confirms it was permanently deleted, use Recover missing Vault channel in this account's settings."
            }
        }
        // If it is available but recovery is authorized, continue into complete
        // discovery so an older password-matching channel can replace this duplicate.
    }
    if (hadPreviousReference) {
        check(recoveryAuthorized) {
            "A previous Telegram Vault channel reference exists. No new channel will be created without your one-time recovery confirmation."
        }
    }
    return runBlocking(Dispatchers.IO) {
        client.awaitReady()
        // Discovery must complete before either recovery or first-time creation.
        // Any inaccessible chat aborts the scan and keeps the old reference intact.
        val candidates = client.discoverPrivateVaultManifestChannels()
        if (candidates.isEmpty()) {
            val mayCreate = if (hadPreviousReference) {
                canCreateReplacementTelegramVaultChannel(
                    explicitlyAuthorized = recoveryAuthorized,
                    discoveryComplete = true,
                    candidateCount = candidates.size,
                    cachedChannelAvailable = cachedChannelAvailable
                )
            } else {
                canCreateFirstTelegramVaultChannel(
                    hasEverSavedReference = false,
                    hasSavedReference = channels.getChannelId(accountId) != null,
                    hasPotentialExistingChannel = false,
                    discoveryComplete = true,
                    candidateCount = candidates.size
                )
            }
            check(mayCreate) {
                "Telegram Vault discovery found no verifiable channel, but a previous channel reference exists. No new channel was created."
            }
            val replacement = client.createPrivateVaultChannel()
            channels.saveChannelId(accountId, replacement)
            if (hadPreviousReference) {
                check(channels.consumeChannelRecoveryAuthorization(accountId)) {
                    "The one-time Telegram Vault recovery authorization expired. The replacement reference was saved."
                }
            }
            return@runBlocking replacement
        }
        val passphrase = passphraseProvider?.invoke()
            ?: error("An existing Telegram Vault was found. Unlock it with its Vault password before uploading.")
        try {
            val matches = mutableListOf<TelegramVaultChannelMatch>()
            check(cacheDirectory.isDirectory || cacheDirectory.mkdirs()) {
                "Could not prepare temporary Vault manifest verification storage."
            }
            candidates.forEach { candidate ->
                client.verifyPrivateVaultManifestCandidate(candidate)
                val encrypted = File.createTempFile("hsv-vault-channel-", ".encrypted", cacheDirectory)
                try {
                    client.downloadEncryptedDocument(candidate.chatId, candidate.manifestMessageId, encrypted)
                    check(encrypted.length() == candidate.encryptedManifestSizeBytes) {
                        "Telegram Vault manifest failed its remote size verification."
                    }
                    val plaintext = ByteArrayOutputStream()
                    try {
                        FileInputStream(encrypted).use { input ->
                            VaultFileCrypto().decrypt(input, plaintext, passphrase.copyOf())
                        }
                        val decodedBytes = plaintext.toByteArray()
                        try {
                            val decoded = VaultCatalogCodec.decode(decodedBytes)
                            val mapped = TelegramVaultManifestRecoveryMapper.forAccount(
                                decoded, accountId, candidate.chatId
                            )
                            if (mapped.files.size == decoded.files.size &&
                                mapped.recycleBin.size == decoded.recycleBin.size) {
                                matches += TelegramVaultChannelMatch(
                                    chatId = candidate.chatId,
                                    fileCount = mapped.files.size + mapped.recycleBin.size,
                                    manifestDateEpochSeconds = candidate.manifestDateEpochSeconds
                                )
                            }
                        } finally {
                            decodedBytes.fill(0)
                        }
                    } catch (cancelled: kotlinx.coroutines.CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        // A wrong password or invalid manifest is not an eligible channel.
                    } finally {
                        plaintext.toByteArray().fill(0)
                    }
                } finally {
                    encrypted.delete()
                }
            }
            val selected = selectPreferredTelegramVaultChannelId(matches)
                ?: error("Existing Telegram Vault channels were found, but none matched this Vault password. No new channel was created.")
            channels.saveChannelId(accountId, selected)
            if (hadPreviousReference) {
                check(channels.consumeChannelRecoveryAuthorization(accountId)) {
                    "The one-time Telegram Vault recovery authorization expired. The recovered channel reference was saved."
                }
            }
            selected
        } finally {
            passphrase.fill(0.toChar())
        }
    }
}

/**
 * Creates an isolated temporary directory containing a file whose local name is
 * exactly the opaque name TDLib will publish. TDLib rejects uploads when these differ.
 */
internal fun createTelegramUploadStagingFile(
    cacheDirectory: File,
    opaqueFileName: String
): Pair<File, File> {
    require(opaqueFileName.matches(Regex("^[a-f0-9-]{16,80}\\.hsv$"))) {
        "Telegram backup filename must be an opaque generated identifier."
    }
    check(cacheDirectory.isDirectory || cacheDirectory.mkdirs()) {
        "Could not prepare temporary encrypted upload storage."
    }
    val directory = File(cacheDirectory, "telegram-upload-${UUID.randomUUID()}")
    check(directory.mkdir()) { "Could not create isolated Telegram upload staging storage." }
    return directory to File(directory, opaqueFileName)
}

/** Adds the Telegram adapter without changing other provider registrations. */
class TelegramAwareVaultUploadProviderResolver(
    private val telegram: VaultUploadProvider,
    private val otherProviders: Map<CloudProvider, VaultUploadProvider> = emptyMap()
) : VaultUploadProviderResolver {
    override fun resolve(provider: CloudProvider): VaultUploadProvider? =
        if (provider == CloudProvider.TELEGRAM) telegram else otherProviders[provider]
}


/**
 * Publishes an account-scoped encrypted catalogue snapshot to that account's private
 * Telegram Vault channel. The fixed opaque document name is only a locator; all
 * filenames, folders, file IDs and remote message IDs remain inside Vault encryption.
 */
class TelegramVaultManifestPublisher(
    private val clients: TelegramTdLibClientResolver,
    private val channels: TelegramVaultChannelRepository,
    private val cacheDirectory: File,
    private val crypto: VaultFileCrypto = VaultFileCrypto()
) {
    @Synchronized
    fun publish(
        catalog: VaultCatalog,
        account: CloudAccount,
        vaultPassphrase: CharArray
    ): TelegramRemoteDocument {
        try {
            require(account.provider == CloudProvider.TELEGRAM)
            require(account.enabled && account.connectionState == CloudConnectionState.CONNECTED) {
                "Telegram account is not connected."
            }
            val client = clients.resolve(account.id)
                ?: error("Telegram session is not active. Reopen the Telegram account and retry.")
            val channelId = resolveOrCreateTelegramVaultChannel(
                client = client,
                accountId = account.id,
                channels = channels,
                cacheDirectory = cacheDirectory,
                passphraseProvider = { vaultPassphrase.copyOf() }
            )

            // Merge the latest remote state before publishing. This is essential when
            // another phone has uploaded files using its own local catalogue.
            var reconciled = mergeTelegramVaultCatalogs(
                catalog,
                readLatestRemoteCatalog(client, channelId, account, vaultPassphrase)
            )
            repeat(MAX_RECONCILIATION_ATTEMPTS) {
                val snapshot = TelegramVaultManifestSnapshot.forAccount(
                    reconciled,
                    account.id,
                    account.vaultBackupGeneration
                )
                val uploaded = uploadSnapshot(client, channelId, snapshot, vaultPassphrase)
                val readBack = readLatestRemoteCatalog(client, channelId, account, vaultPassphrase)
                    ?: error("Telegram did not return the Vault manifest after publishing it.")
                val expectedIds = (snapshot.files + snapshot.recycleBin.map { it.file })
                    .map { it.fileId }
                    .toSet()
                val readBackIds = (readBack.files + readBack.recycleBin.map { it.file })
                    .map { it.fileId }
                    .toSet()

                // The read-back may be newer than this phone's upload if another device
                // published concurrently. Merge it and republish until every file is present.
                reconciled = mergeTelegramVaultCatalogs(reconciled, readBack)
                val reconciledSnapshot = TelegramVaultManifestSnapshot.forAccount(
                    reconciled,
                    account.id,
                    account.vaultBackupGeneration
                )
                val reconciledIds = (reconciledSnapshot.files +
                    reconciledSnapshot.recycleBin.map { it.file })
                    .map { it.fileId }
                    .toSet()
                if (reconciledIds.all { it in readBackIds } &&
                    expectedIds.all { it in readBackIds }) {
                    return uploaded
                }
            }
            error("Telegram Vault manifest kept changing during concurrent uploads. The backup will be retried.")
        } finally {
            vaultPassphrase.fill(0.toChar())
        }
    }

    private fun uploadSnapshot(
        client: TdLibTelegramPersonalAccountClient,
        channelId: Long,
        snapshot: VaultCatalog,
        vaultPassphrase: CharArray
    ): TelegramRemoteDocument {
        val plaintext = VaultCatalogCodec.encode(snapshot)
        try {
            check(cacheDirectory.isDirectory || cacheDirectory.mkdirs()) {
                "Could not prepare temporary encrypted manifest storage."
            }
            val opaqueFileName = TelegramVaultManifestLocator.newOpaqueFileName()
            val (stagingDirectory, temporary) =
                createTelegramUploadStagingFile(cacheDirectory, opaqueFileName)
            try {
                FileOutputStream(temporary).use { output ->
                    crypto.encrypt(
                        java.io.ByteArrayInputStream(plaintext),
                        output,
                        vaultPassphrase.copyOf()
                    )
                    output.fd.sync()
                }
                val expectedSize = temporary.length()
                val uploaded = runBlocking(Dispatchers.IO) {
                    client.awaitReady()
                    client.uploadEncryptedDocument(channelId, temporary, opaqueFileName)
                }
                check(uploaded.chatId == channelId)
                check(uploaded.sizeBytes == expectedSize) {
                    "Telegram manifest size verification failed."
                }
                return uploaded
            } finally {
                temporary.delete()
                stagingDirectory.delete()
            }
        } finally {
            plaintext.fill(0)
        }
    }

    private fun readLatestRemoteCatalog(
        client: TdLibTelegramPersonalAccountClient,
        channelId: Long,
        account: CloudAccount,
        vaultPassphrase: CharArray
    ): VaultCatalog? = runBlocking(Dispatchers.IO) {
        val candidate = client.findLatestPrivateVaultManifest(channelId)
            ?: return@runBlocking null
        client.verifyPrivateVaultManifestCandidate(candidate)
        check(cacheDirectory.isDirectory || cacheDirectory.mkdirs()) {
            "Could not prepare temporary Vault manifest verification storage."
        }
        val encrypted = File.createTempFile("hsv-vault-readback-", ".encrypted", cacheDirectory)
        try {
            val actualSize = client.downloadEncryptedDocument(
                channelId,
                candidate.manifestMessageId,
                encrypted
            )
            check(actualSize == candidate.encryptedManifestSizeBytes &&
                encrypted.length() == candidate.encryptedManifestSizeBytes) {
                "Telegram Vault manifest failed its remote size verification."
            }
            val encryptedBytes = encrypted.readBytes()
            val plaintext = ByteArrayOutputStream()
            val password = vaultPassphrase.copyOf()
            try {
                crypto.decrypt(ByteArrayInputStream(encryptedBytes), plaintext, password)
                val decodedBytes = plaintext.toByteArray()
                try {
                    val decoded = VaultCatalogCodec.decode(decodedBytes)
                    TelegramVaultManifestRecoveryMapper.forAccount(
                        decoded,
                        account.id,
                        channelId,
                        account.vaultBackupGeneration
                    )
                } finally {
                    decodedBytes.fill(0)
                }
            } finally {
                password.fill(0.toChar())
                encryptedBytes.fill(0)
                plaintext.toByteArray().fill(0)
            }
        } finally {
            encrypted.delete()
        }
    }

    companion object {
        /** Reserved opaque locator; it contains no Vault identity or user metadata. */
        const val MANIFEST_OPAQUE_FILE_NAME = TelegramVaultManifestLocator.OPAQUE_FILE_NAME
        private const val MAX_RECONCILIATION_ATTEMPTS = 3
    }
}

/**
 * Preserves files found on either device while preferring the current phone's
 * active/recycle-bin placement. Verified remote replicas are never discarded
 * merely because another device has an older local catalogue.
 */
internal fun mergeTelegramVaultCatalogs(
    preferred: VaultCatalog,
    remote: VaultCatalog?
): VaultCatalog {
    if (remote == null) return preferred
    val remoteFilesById = (remote.files + remote.recycleBin.map { it.file })
        .associateBy { it.fileId }
    val preferredIds = (preferred.files + preferred.recycleBin.map { it.file })
        .map { it.fileId }
        .toSet()

    fun mergeFile(local: VaultCatalogFile, other: VaultCatalogFile?): VaultCatalogFile {
        if (other == null) return local
        val mergedCopies = linkedMapOf<String, VaultDestinationCopy>()
        (other.destinations + local.destinations).forEach { copy ->
            val existing = mergedCopies[copy.accountId]
            if (existing == null ||
                (copy.status == VaultRemoteCopyStatus.VERIFIED &&
                    existing.status != VaultRemoteCopyStatus.VERIFIED)) {
                mergedCopies[copy.accountId] = copy
            }
        }
        return local.copy(destinations = mergedCopies.values.toList())
    }

    val mergedFiles = preferred.files.map { file ->
        mergeFile(file, remoteFilesById[file.fileId])
    } + remote.files.filter { it.fileId !in preferredIds }

    val mergedRecycleBin = preferred.recycleBin.map { entry ->
        entry.copy(file = mergeFile(entry.file, remoteFilesById[entry.file.fileId]))
    } + remote.recycleBin.filter { it.file.fileId !in preferredIds }

    return preferred.copy(
        files = mergedFiles,
        folders = (preferred.folders + remote.folders).distinct(),
        recycleBin = mergedRecycleBin
    )
}

/** Builds a recovery snapshot containing only verified replicas for one Telegram account. */
internal object TelegramVaultManifestSnapshot {
    fun forAccount(catalog: VaultCatalog, accountId: String, accountGeneration: Long = 0L): VaultCatalog {
        require(accountId.isNotBlank())
        fun eligible(file: VaultCatalogFile): VaultCatalogFile? {
            val copies = file.destinations.filter {
                it.accountId == accountId &&
                    it.accountGeneration == accountGeneration &&
                    it.status == VaultRemoteCopyStatus.VERIFIED &&
                    !it.remoteObjectId.isNullOrBlank() &&
                    it.actualRemoteSizeBytes == file.encryptedObjectSizeBytes
            }
            return if (copies.isEmpty()) null else file.copy(
                destinations = copies,
                localEncryptedObjectId = null
            )
        }
        return catalog.copy(
            files = catalog.files.mapNotNull(::eligible),
            recycleBin = catalog.recycleBin.mapNotNull { entry ->
                eligible(entry.file)?.let { entry.copy(file = it) }
            }
        )
    }
}


/** Rebinds a decrypted remote manifest to the newly linked Telegram account. */
internal object TelegramVaultManifestRecoveryMapper {
    fun forAccount(catalog: VaultCatalog, accountId: String, chatId: Long, accountGeneration: Long = 0L): VaultCatalog {
        require(accountId.isNotBlank())
        require(chatId != 0L)

        fun eligible(file: VaultCatalogFile): VaultCatalogFile? {
            val copies = file.destinations.mapNotNull { copy ->
                val parts = copy.remoteObjectId?.split(':') ?: return@mapNotNull null
                if (
                    copy.status != VaultRemoteCopyStatus.VERIFIED ||
                    parts.size != 2 ||
                    parts[0].toLongOrNull() != chatId ||
                    (parts[1].toLongOrNull() ?: 0L) <= 0L ||
                    copy.actualRemoteSizeBytes != file.encryptedObjectSizeBytes
                ) return@mapNotNull null
                copy.copy(accountId = accountId, accountGeneration = accountGeneration)
            }
            if (copies.isEmpty()) return null
            return file.copy(destinations = copies, localEncryptedObjectId = null)
        }

        return catalog.copy(
            files = catalog.files.mapNotNull(::eligible),
            recycleBin = catalog.recycleBin.mapNotNull { entry ->
                eligible(entry.file)?.let { entry.copy(file = it) }
            }
        )
    }

}

/** Deterministic opaque locator ensures interrupted retries find the same Telegram document. */
internal fun telegramVaultOpaqueFileName(
    accountId: String,
    accountGeneration: Long,
    fileId: String
): String {
    require(accountId.isNotBlank() && accountGeneration >= 0L && fileId.isNotBlank())
    return UUID.nameUUIDFromBytes(
        "$accountId:$accountGeneration:$fileId".toByteArray(Charsets.UTF_8)
    ).toString() + ".hsv"
}
