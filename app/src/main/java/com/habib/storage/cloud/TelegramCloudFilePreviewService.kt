package com.habib.storage.cloud

import android.content.Context
import com.habib.storage.telegram.TelegramApiCredentials
import com.habib.storage.telegram.TelegramSessionLocation
import com.habib.storage.telegram.TelegramTdLibSessionRegistry
import java.io.File
import java.io.FileOutputStream
import java.io.FilterOutputStream
import java.io.OutputStream
import java.util.UUID

import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal const val TELEGRAM_CLOUD_MAX_PREVIEW_BYTES = 1000L * 1024L * 1024L

internal fun telegramCloudPreviewSizeAllowed(sizeBytes: Long): Boolean =
    sizeBytes in 1L..TELEGRAM_CLOUD_MAX_PREVIEW_BYTES

internal fun telegramCloudPreviewSaveSizeAllowed(sizeBytes: Long, allowLargeFiles: Boolean): Boolean =
    sizeBytes > 0L && (allowLargeFiles || telegramCloudPreviewSizeAllowed(sizeBytes))

/**
 * Downloads and decrypts one authenticated ordinary Telegram Cloud entry for in-app preview.
 * Plaintext is written only to the bounded app-private session cache and is cleared when
 * the Gallery session ends, the account changes, or the app is locked.
 * No Private Vault, Fake Vault, MediaStore, or external-storage path is used.
 */
internal fun ensureTelegramCloudPreviewDirectory(directory: File) {
    check(directory.mkdirs() || directory.isDirectory) {
        "Could not create private temporary storage for Telegram Cloud preview."
    }
}

internal enum class TelegramCloudPreviewSessionDecision {
    FULL_AUTHENTICATION,
    AUTHENTICATED_CACHE_HIT,
    AUTHENTICATED_CACHE_MISS,
    REJECT_ENTRY
}

internal data class TelegramCloudAuthenticatedPreviewSession(
    val accountId: String,
    val channelId: Long,
    val generation: Int,
    val snapshot: TelegramCloudCatalogSnapshot,
    val entries: Map<String, TelegramCloudCatalogEntry> = snapshot.entries.associateBy { it.entryId }
) {

    fun decide(
        requestedAccountId: String,
        requestedEntry: TelegramCloudCatalogEntry,
        requestedGeneration: Int,
        cacheHit: Boolean
    ): TelegramCloudPreviewSessionDecision {
        if (requestedAccountId != accountId || requestedGeneration != generation) {
            return TelegramCloudPreviewSessionDecision.FULL_AUTHENTICATION
        }
        val authenticatedEntry = entries[requestedEntry.entryId]
            ?: return TelegramCloudPreviewSessionDecision.REJECT_ENTRY
        if (authenticatedEntry != requestedEntry) return TelegramCloudPreviewSessionDecision.REJECT_ENTRY
        return if (cacheHit) TelegramCloudPreviewSessionDecision.AUTHENTICATED_CACHE_HIT
        else TelegramCloudPreviewSessionDecision.AUTHENTICATED_CACHE_MISS
    }
}

internal fun telegramCloudPreviewSessionMatchesOperation(
    currentSession: TelegramCloudAuthenticatedPreviewSession?,
    accountId: String,
    channelId: Long,
    generation: Int,
    entry: TelegramCloudCatalogEntry
): Boolean = currentSession?.let {
    it.accountId == accountId &&
        it.channelId == channelId &&
        it.generation == generation &&
        it.entries[entry.entryId] == entry
} == true

internal data class TelegramCloudPreviewCacheAccess(
    val session: TelegramCloudAuthenticatedPreviewSession?,
    val decision: TelegramCloudPreviewSessionDecision,
    val leasedFile: File?
)

internal fun telegramCloudSessionEpochMatches(currentEpoch: Long, expectedEpoch: Long): Boolean =
    currentEpoch == expectedEpoch

internal fun telegramCloudPreviewOperationMatchesEpoch(
    currentEpoch: Long,
    expectedEpoch: Long,
    currentSession: TelegramCloudAuthenticatedPreviewSession?,
    accountId: String,
    channelId: Long,
    generation: Int,
    entry: TelegramCloudCatalogEntry
): Boolean = telegramCloudSessionEpochMatches(currentEpoch, expectedEpoch) &&
    telegramCloudPreviewSessionMatchesOperation(currentSession, accountId, channelId, generation, entry)

internal fun telegramCloudEstablishIfEpochMatches(
    sessionLock: Any,
    currentEpoch: () -> Long,
    expectedEpoch: Long,
    establish: () -> Unit
): Boolean = synchronized(sessionLock) {
    if (currentEpoch() != expectedEpoch) false else {
        establish()
        true
    }
}

internal suspend fun releaseTelegramCloudPreviewLeaseOnCancellation(
    file: File?,
    release: (File) -> Unit
) {
    if (file != null) withContext(NonCancellable) { release(file) }
}

/** Serializes authenticated entry validation and lease acquisition against session writers. */
internal fun telegramCloudLookupAndLeasePreview(
    sessionLock: Any,
    currentSession: () -> TelegramCloudAuthenticatedPreviewSession?,
    accountId: String,
    entry: TelegramCloudCatalogEntry,
    generation: Int,
    expectedEpoch: Long? = null,
    currentEpoch: () -> Long = { 0L },
    acquireCacheLease: () -> File?,
    onFullAuthentication: (TelegramCloudAuthenticatedPreviewSession?) -> Unit = {}
): TelegramCloudPreviewCacheAccess = synchronized(sessionLock) {
    if (expectedEpoch != null && currentEpoch() != expectedEpoch) {
        throw CancellationException("The authenticated Gallery session changed before its cache lease was acquired.")
    }
    val session = currentSession()
    val decision = session?.decide(accountId, entry, generation, cacheHit = true)
        ?: TelegramCloudPreviewSessionDecision.FULL_AUTHENTICATION
    when (decision) {
        TelegramCloudPreviewSessionDecision.AUTHENTICATED_CACHE_HIT -> {
            val file = acquireCacheLease()
            TelegramCloudPreviewCacheAccess(
                session,
                if (file != null) decision else TelegramCloudPreviewSessionDecision.AUTHENTICATED_CACHE_MISS,
                file
            )
        }
        TelegramCloudPreviewSessionDecision.FULL_AUTHENTICATION -> {
            onFullAuthentication(session)
            TelegramCloudPreviewCacheAccess(null, decision, null)
        }
        else -> TelegramCloudPreviewCacheAccess(session, decision, null)
    }
}

class TelegramCloudFilePreviewService(context: Context) {
    private val appContext = context.applicationContext
    private val accounts = SharedPreferencesCloudAccountRepository(appContext)
    private val catalogStore = TelegramCloudCatalogRemoteStore(
        File(appContext.filesDir, "telegram_cloud_catalog_staging")
    )
    private val passwordManager = TelegramCloudPasswordManager(
        File(appContext.noBackupFilesDir, "telegram_cloud_password")
    )
    private val crypto = TelegramCloudFileCrypto()
    private val channelCache = TelegramCloudChannelCache(appContext)
    private val sessionCache = TelegramCloudPreviewSessionCache(
        File(appContext.cacheDir, "telegram_cloud_previews")
    )
    private val authenticatedSessions = ConcurrentHashMap<String, TelegramCloudAuthenticatedPreviewSession>()
    private val authenticatedSessionLock = Any()
    private var authenticatedSessionEpoch = 0L

    fun captureAuthenticatedSessionEpoch(): Long = synchronized(authenticatedSessionLock) {
        authenticatedSessionEpoch
    }

    fun establishAuthenticatedSession(
        catalog: TelegramCloudAccountCatalog,
        generation: Int,
        expectedEpoch: Long
    ): Boolean {
        return synchronized(authenticatedSessionLock) {
            if (!telegramCloudSessionEpochMatches(authenticatedSessionEpoch, expectedEpoch)) return@synchronized false
            val snapshot = catalog.snapshot ?: run {
                authenticatedSessionEpoch++
                authenticatedSessions.remove(catalog.accountId)
                sessionCache.clear()
                return@synchronized false
            }
            val channelId = catalog.channelId ?: run {
                authenticatedSessionEpoch++
                authenticatedSessions.remove(catalog.accountId)
                sessionCache.clear()
                return@synchronized false
            }
            val previous = authenticatedSessions[catalog.accountId]
            val nextEntries = snapshot.entries.associateBy { it.entryId }
            if (previous != null && (
                    previous.generation != generation || previous.channelId != channelId
                )
            ) {
                // A new lock generation or verified Telegram channel cannot inherit old plaintext.
                sessionCache.clear()
            } else if (previous != null) {
                previous.entries.forEach { (entryId, oldEntry) ->
                    if (nextEntries[entryId] != oldEntry) {
                        sessionCache.invalidate(catalog.accountId, entryId)
                    }
                }
            }
            authenticatedSessions[catalog.accountId] = TelegramCloudAuthenticatedPreviewSession(
                accountId = catalog.accountId,
                channelId = channelId,
                generation = generation,
                snapshot = snapshot,
                entries = nextEntries
            )
            true
        }
    }

    fun isSessionAuthenticated(accountId: String, generation: Int): Boolean =
        synchronized(authenticatedSessionLock) {
            authenticatedSessions[accountId]?.let {
                it.accountId == accountId && it.generation == generation
            } == true
        }

    fun getCachedPreviewFile(
        accountId: String,
        entry: TelegramCloudCatalogEntry,
        generation: Int
    ): File? = synchronized(authenticatedSessionLock) {
        val session = authenticatedSessions[accountId] ?: return@synchronized null
        if (session.decide(accountId, entry, generation, cacheHit = true) !=
            TelegramCloudPreviewSessionDecision.AUTHENTICATED_CACHE_HIT
        ) return@synchronized null
        sessionCache.peekIfPresent(accountId, entry.entryId, entry.originalSizeBytes)
    }

    /** Authenticated validation and cache lease acquisition share the session-writer lock. */
    fun getLeasedCachedPreviewFile(
        accountId: String,
        entry: TelegramCloudCatalogEntry,
        generation: Int
    ): File? {
        val operationEpoch = captureAuthenticatedSessionEpoch()
        return telegramCloudLookupAndLeasePreview(
        sessionLock = authenticatedSessionLock,
        currentSession = { authenticatedSessions[accountId] },
        accountId = accountId,
        entry = entry,
        generation = generation,
        expectedEpoch = operationEpoch,
        currentEpoch = { authenticatedSessionEpoch },
        acquireCacheLease = {
            sessionCache.getLeasedIfPresent(accountId, entry.entryId, entry.originalSizeBytes)
        }
    ).leasedFile
    }

    /** A cancellation at the dispatcher hand-off must not orphan a just-acquired lease. */
    suspend fun getLeasedCachedPreviewFileCancellable(
        accountId: String,
        entry: TelegramCloudCatalogEntry,
        generation: Int
    ): File? {
        var acquired: File? = null
        try {
            val result = withContext(Dispatchers.IO) {
                acquired = getLeasedCachedPreviewFile(accountId, entry, generation)
                currentCoroutineContext().ensureActive()
                acquired
            }
            acquired = null
            return result
        } catch (cancelled: CancellationException) {
            acquired?.let { file ->
                withContext(NonCancellable + Dispatchers.IO) { sessionCache.release(file) }
            }
            throw cancelled
        }
    }

    fun hasCachedPreview(
        accountId: String,
        entry: TelegramCloudCatalogEntry,
        generation: Int
    ): Boolean = getCachedPreviewFile(accountId, entry, generation) != null

    fun updateAuthenticatedCatalogue(
        catalog: TelegramCloudAccountCatalog,
        generation: Int,
        expectedEpoch: Long
    ): Boolean = establishAuthenticatedSession(catalog, generation, expectedEpoch)

    /**
     * Seeds a newly published upload only into the already-authenticated Gallery
     * session that contains this exact account/entry/generation identity.
     */
    suspend fun seedUploadedPreview(
        accountId: String,
        entry: TelegramCloudCatalogEntry,
        generation: Int,
        encryptedSource: File,
        password: CharArray,
        expectedSessionEpoch: Long,
        validatePassword: () -> Unit
    ): Boolean = withContext(Dispatchers.IO) {
        var seededPreview: File? = null
        try {
            if (entry.originalSizeBytes > TelegramCloudPreviewSessionCache.DEFAULT_MAX_BYTES ||
                !encryptedSource.isFile || encryptedSource.length() != entry.encryptedSizeBytes
            ) return@withContext false
            val session = synchronized(authenticatedSessionLock) {
                if (!telegramCloudSessionEpochMatches(authenticatedSessionEpoch, expectedSessionEpoch)) {
                    return@synchronized null
                }
                authenticatedSessions[accountId]
            } ?: return@withContext false
            if (!telegramCloudPreviewSessionMatchesOperation(
                    session, accountId, session.channelId, generation, entry
                )
            ) return@withContext false
            validatePassword()
            val extension = entry.displayName.substringAfterLast('.', "")
                .lowercase()
                .takeIf { it.matches(Regex("^[a-z0-9]{1,12}$")) }
                ?.let { ".$it" }.orEmpty()
            seededPreview = sessionCache.getOrCreate(
                accountId = accountId,
                entryId = entry.entryId,
                expectedSizeBytes = entry.originalSizeBytes,
                extension = extension,
                onLeaseAcquired = { seededPreview = it },
                validate = {
                    if (!isOperationSessionValidAtEpoch(
                            accountId, session.channelId, generation, entry, expectedSessionEpoch
                        )) throw CancellationException(
                        "The authenticated Gallery account, channel, file, or lock generation changed during upload preview seeding."
                    )
                    validatePassword()
                }
            ) { target, checkpoint ->
                val seedPassword = password.copyOf()
                try {
                    encryptedSource.inputStream().use { input ->
                        FileOutputStream(target).use { raw ->
                            val bounded = BoundedOutputStream(raw, entry.originalSizeBytes) {
                                checkpoint()
                                if (!isOperationSessionValidAtEpoch(
                                        accountId, session.channelId, generation, entry, expectedSessionEpoch
                                    )) throw CancellationException(
                                    "The authenticated Gallery account, channel, file, or lock generation changed during upload preview seeding."
                                )
                                validatePassword()
                            }
                            crypto.decrypt(input, bounded, seedPassword)
                            raw.fd.sync()
                            check(bounded.bytesWritten == entry.originalSizeBytes) {
                                "Decrypted upload preview size does not match its authenticated catalogue entry."
                            }
                        }
                    }
                } finally {
                    seedPassword.fill(Char.MIN_VALUE)
                }
            }
            val stillValid = isOperationSessionValidAtEpoch(
                accountId, session.channelId, generation, entry, expectedSessionEpoch
            ) &&
                runCatching { validatePassword() }.isSuccess
            if (!stillValid) {
                sessionCache.invalidate(accountId, entry.entryId)
                false
            } else true
        } finally {
            seededPreview?.let(sessionCache::release)
            password.fill(Char.MIN_VALUE)
        }
    }

    /**
     * The supplied Cloud password is consumed and wiped. The returned plaintext file is
     * owned by the app-private Gallery session cache and is cleared when that session ends.
     */
    suspend fun downloadForPreview(
        accountId: String,
        entry: TelegramCloudCatalogEntry,
        password: CharArray,
        allowLargeFiles: Boolean = false,
        sessionGeneration: Int = 0,
        onLeaseAcquired: ((File) -> Unit)? = null,
        onProgress: suspend (downloadedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> }
    ): File {
        val operationEpoch = captureAuthenticatedSessionEpoch()
        var cacheHitLeaseToTransfer: File? = null
        return try {
            withContext(Dispatchers.IO) {
        try {
            require(accountId.isNotBlank()) { "Select a Telegram account." }
            require(telegramCloudPreviewSaveSizeAllowed(entry.originalSizeBytes, allowLargeFiles)) {
                "This file is larger than the 1000 MB in-app preview limit. Use Save to Phone or Save to Vault instead."
            }
            val account = accounts.getAccounts().singleOrNull { it.id == accountId }
                ?: error("The selected Telegram account is no longer available.")
            require(account.provider == CloudProvider.TELEGRAM &&
                account.enabled && account.connectionState == CloudConnectionState.CONNECTED) {
                "Connect and enable this Telegram account before previewing Cloud files."
            }

            // A session cache hit is usable only after this exact account/entry was
            // authenticated in the current Gallery lock generation.
            val cacheAccess = telegramCloudLookupAndLeasePreview(
                sessionLock = authenticatedSessionLock,
                currentSession = { authenticatedSessions[account.id] },
                accountId = account.id,
                entry = entry,
                generation = sessionGeneration,
                expectedEpoch = operationEpoch,
                currentEpoch = { authenticatedSessionEpoch },
                acquireCacheLease = {
                    sessionCache.getLeasedIfPresent(account.id, entry.entryId, entry.originalSizeBytes)
                },
                onFullAuthentication = { previous ->
                    if (previous != null &&
                        (previous.accountId != account.id || previous.generation != sessionGeneration)
                    ) sessionCache.clear()
                    authenticatedSessions.remove(account.id)
                }
            )
            var authenticated = cacheAccess.session
            when (cacheAccess.decision) {
                TelegramCloudPreviewSessionDecision.AUTHENTICATED_CACHE_HIT -> {
                    val leasedFile = checkNotNull(cacheAccess.leasedFile)
                    cacheHitLeaseToTransfer = leasedFile
                    currentCoroutineContext().ensureActive()
                    password.fill(Char.MIN_VALUE)
                    onLeaseAcquired?.invoke(leasedFile)
                    if (onLeaseAcquired != null) cacheHitLeaseToTransfer = null
                    return@withContext leasedFile
                }
                TelegramCloudPreviewSessionDecision.AUTHENTICATED_CACHE_MISS -> Unit
                TelegramCloudPreviewSessionDecision.FULL_AUTHENTICATION -> Unit
                TelegramCloudPreviewSessionDecision.REJECT_ENTRY ->
                    error("This Cloud file does not match the authenticated Gallery catalogue. Refresh and try again.")
            }

            // TDLib is started only for a cache miss. An authenticated cache hit above
            // returns without channel discovery, verifier download, Argon2id, or snapshot I/O.
            val client = TelegramTdLibSessionRegistry.getOrCreate(appContext, account.id)
            client.start(
                TelegramApiCredentials.fromBuildConfig(),
                TelegramSessionLocation.forAccount(account.id)
            )
            client.awaitReady()
            // The encrypted media staging directory is also needed for authenticated cache misses.
            ensureTelegramCloudPreviewDirectory(stagingDirectory)

            val channelId: Long
            val authenticatedEntry: TelegramCloudCatalogEntry
            if (authenticated == null) {
                val cachedChannelId = channelCache.load(account.id, password.copyOf())
                val candidates = client.discoverPrivateCloudPasswordVerifierChannels(
                    preferredChatId = cachedChannelId
                )
                channelCache.invalidateIfMissing(account.id, cachedChannelId, candidates.map { it.chatId })
                check(candidates.isNotEmpty()) { "No Habib Storage Cloud channel was found in this Telegram account." }
                val matching = mutableListOf<com.habib.storage.telegram.TelegramCloudPasswordVerifierCandidate>()
                candidates.forEach { candidate ->
                    client.verifyPrivateCloudPasswordVerifierCandidate(candidate)
                    val marker = File(stagingDirectory, "verifier-" + UUID.randomUUID() + ".tmp")
                    try {
                        val size = client.downloadEncryptedDocument(
                            candidate.chatId,
                            candidate.verifierMessageId,
                            marker,
                            cancelRemoteDownloadOnCancellation = true
                        )
                        check(size == candidate.encryptedVerifierSizeBytes &&
                            marker.length() == candidate.encryptedVerifierSizeBytes &&
                            size in 1L..(128L * 1024L)) {
                            "Telegram Cloud password marker failed its size verification."
                        }
                        val verifier = marker.readBytes()
                        try {
                            if (passwordManager.verifyRemoteVerifier(verifier, password.copyOf())) {
                                matching += candidate
                            }
                        } finally {
                            verifier.fill(0)
                        }
                    } finally {
                        marker.delete()
                    }
                }
                check(matching.isNotEmpty()) { "The Cloud password is incorrect, or no matching Cloud Storage channel exists." }
                check(matching.size == 1) {
                    "More than one Cloud Storage channel matches this password. Resolve the duplicate channels before continuing."
                }

                channelId = matching.single().chatId
                runCatching { channelCache.save(account.id, channelId, password.copyOf()) }
                val latest = catalogStore.loadSnapshot(client, channelId, account.id, password.copyOf())
                    ?: error("The Telegram Cloud catalogue is empty.")
                authenticatedEntry = latest.entries.singleOrNull { it.entryId == entry.entryId }
                    ?: error("This file is no longer present in the latest Cloud catalogue. Refresh and try again.")
                check(authenticatedEntry == entry) {
                    "This Cloud file changed after the gallery was loaded. Refresh before previewing it."
                }
                val newlyAuthenticated = TelegramCloudAuthenticatedPreviewSession(
                    accountId = account.id,
                    channelId = channelId,
                    generation = sessionGeneration,
                    snapshot = latest
                )
                val established = telegramCloudEstablishIfEpochMatches(
                    sessionLock = authenticatedSessionLock,
                    currentEpoch = { authenticatedSessionEpoch },
                    expectedEpoch = operationEpoch
                ) {
                    authenticatedSessions[account.id] = newlyAuthenticated
                }
                if (!established) throw CancellationException(
                    "The Cloud Gallery session was cleared while authentication was in progress."
                )
                authenticated = newlyAuthenticated
            } else {
                channelId = authenticated.channelId
                authenticatedEntry = authenticated.entries[entry.entryId]
                    ?: error("This file is not part of the authenticated Cloud Gallery session. Refresh and try again.")
                check(authenticatedEntry == entry) {
                    "This Cloud file changed after the gallery was loaded. Refresh before previewing it."
                }
            }

            val operationSession = authenticated ?: error("The authenticated Gallery session is unavailable.")
            fun validateOperationSession() {
                if (!isOperationSessionValidAtEpoch(
                        account.id, channelId, sessionGeneration, authenticatedEntry, operationEpoch
                    )) throw CancellationException(
                    "The authenticated Gallery account, channel, file, or lock generation changed during download."
                )
            }
            val safeExtension = authenticatedEntry.displayName.substringAfterLast('.', "")
                .lowercase()
                .takeIf { it.matches(Regex("^[a-z0-9]{1,12}$")) }
                ?.let { ".$it" }.orEmpty()

            val downloadedPreviewLease = sessionCache.getOrCreate(
                accountId = account.id,
                entryId = authenticatedEntry.entryId,
                expectedSizeBytes = authenticatedEntry.originalSizeBytes,
                extension = safeExtension,
                // TDLib's managed encrypted download, our encrypted staging copy,
                // and the decrypted plaintext target can coexist during transfer/decryption.
                requiredSpaceBytes = Math.addExact(
                    Math.multiplyExact(authenticatedEntry.encryptedSizeBytes, 2L),
                    authenticatedEntry.originalSizeBytes
                ),
                validate = ::validateOperationSession,
                onLeaseAcquired = {
                    cacheHitLeaseToTransfer = it
                    onLeaseAcquired?.invoke(it)
                    if (onLeaseAcquired != null) cacheHitLeaseToTransfer = null
                }
            ) { plaintextFile, checkpoint ->
                var encryptedFile: File? = null
                try {
                    encryptedFile = File(stagingDirectory, "encrypted-" + UUID.randomUUID() + ".tmp")
                    val downloaded = client.downloadVerifiedCloudDocument(
                        channelId = channelId,
                        messageId = authenticatedEntry.messageId,
                        expectedOpaqueFileName = authenticatedEntry.opaqueFileName,
                        expectedRemoteFileId = authenticatedEntry.remoteFileId,
                        expectedEncryptedSizeBytes = authenticatedEntry.encryptedSizeBytes,
                        destination = encryptedFile!!,
                        onProgress = { downloadedBytes, totalBytes ->
                            checkpoint()
                            validateOperationSession()
                            onProgress(downloadedBytes, totalBytes)
                        },
                        cancelRemoteDownloadOnCancellation = true
                    )
                    validateOperationSession()
                    check(downloaded == authenticatedEntry.encryptedSizeBytes &&
                        encryptedFile!!.length() == authenticatedEntry.encryptedSizeBytes) {
                        "Downloaded Telegram Cloud file failed its encrypted size check."
                    }

                    ensureTelegramCloudPreviewDirectory(previewDirectory)
                    FileOutputStream(plaintextFile).use { raw ->
                        val bounded = BoundedOutputStream(raw, authenticatedEntry.originalSizeBytes) {
                            checkpoint()
                            validateOperationSession()
                        }
                        encryptedFile!!.inputStream().use { input ->
                            validateOperationSession()
                            crypto.decrypt(input, bounded, password.copyOf())
                        }
                        validateOperationSession()
                        raw.fd.sync()
                        check(bounded.bytesWritten == authenticatedEntry.originalSizeBytes) {
                            "Decrypted Telegram Cloud file size does not match its authenticated catalogue entry."
                        }
                    }
                    check(plaintextFile.isFile && plaintextFile.length() == authenticatedEntry.originalSizeBytes) {
                        "Decrypted Telegram Cloud preview failed its final size verification."
                    }
                } finally {
                    encryptedFile?.delete()
                }
            }
            if (onLeaseAcquired == null) cacheHitLeaseToTransfer = downloadedPreviewLease
            currentCoroutineContext().ensureActive()
            downloadedPreviewLease
        } finally {
            password.fill('\u0000')
        }
            }.also { cacheHitLeaseToTransfer = null }
        } catch (cancelled: CancellationException) {
            releaseTelegramCloudPreviewLeaseOnCancellation(cacheHitLeaseToTransfer, sessionCache::release)
            throw cancelled
        }
    }

    private fun isOperationSessionValidAtEpoch(
        accountId: String,
        channelId: Long,
        generation: Int,
        entry: TelegramCloudCatalogEntry,
        expectedEpoch: Long
    ): Boolean = synchronized(authenticatedSessionLock) {
        telegramCloudPreviewOperationMatchesEpoch(
            authenticatedSessionEpoch, expectedEpoch, authenticatedSessions[accountId],
            accountId, channelId, generation, entry
        )
    }

    private fun isOperationSessionValid(
        accountId: String,
        channelId: Long,
        generation: Int,
        entry: TelegramCloudCatalogEntry
    ): Boolean = synchronized(authenticatedSessionLock) {
        telegramCloudPreviewSessionMatchesOperation(
            authenticatedSessions[accountId], accountId, channelId, generation, entry
        )
    }

    /** Drops authentication after a failed session-password operation so the next attempt must verify again. */
    fun invalidateAuthenticatedSession(accountId: String) {
        synchronized(authenticatedSessionLock) {
            authenticatedSessionEpoch++
            authenticatedSessions.remove(accountId)
            // Plaintext from a session that no longer has authenticated credentials
            // must not remain available for a later re-authentication attempt.
            sessionCache.clear()
        }
    }

    /** Wipes cached preview plaintext when the gallery/session is closed. */
    fun clearPreviewCache() {
        synchronized(authenticatedSessionLock) {
            authenticatedSessionEpoch++
            authenticatedSessions.clear()
            sessionCache.clear()
        }
        TelegramCloudGallerySessionHolder.clearPassword()
        stagingDirectory.listFiles()?.filter { it.name.startsWith("verifier-") || it.name.startsWith("encrypted-") }
            ?.forEach { it.delete() }
    }

    /** Remove one entry's decrypted preview after a confirmed rename or delete. */
    fun invalidatePreviewCache(accountId: String, entryId: String) {
        sessionCache.invalidate(accountId, entryId)
    }

    fun retainPreviewFile(file: File) = sessionCache.retain(file)

    fun releasePreviewFile(file: File) = sessionCache.release(file)

    private val stagingDirectory: File
        get() = File(appContext.cacheDir, "telegram_cloud_file_preview")

    private val previewDirectory: File
        get() = File(appContext.cacheDir, "telegram_cloud_previews")

    private class BoundedOutputStream(
        output: OutputStream,
        private val maximumBytes: Long,
        private val checkpoint: () -> Unit = {}
    ) : FilterOutputStream(output) {
        var bytesWritten: Long = 0L
            private set

        override fun write(value: Int) {
            checkpoint()
            check(bytesWritten < maximumBytes) { "Decrypted Cloud file exceeded its authenticated size limit." }
            out.write(value)
            bytesWritten++
        }

        override fun write(buffer: ByteArray, offset: Int, length: Int) {
            checkpoint()
            require(offset >= 0 && length >= 0 && offset + length <= buffer.size)
            check(length.toLong() <= maximumBytes - bytesWritten) {
                "Decrypted Cloud file exceeded its authenticated size limit."
            }
            out.write(buffer, offset, length)
            bytesWritten += length
        }
    }

}
