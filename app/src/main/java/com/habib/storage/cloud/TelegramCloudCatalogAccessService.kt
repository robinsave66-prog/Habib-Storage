package com.habib.storage.cloud

import android.content.Context
import com.habib.storage.telegram.TelegramApiCredentials
import com.habib.storage.telegram.TelegramSessionLocation
import com.habib.storage.telegram.TelegramTdLibSessionRegistry
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/** A decrypted ordinary Cloud catalogue and the Telegram account that owns it. */
data class TelegramCloudAccountCatalog(
    val accountId: String,
    val accountName: String,
    val snapshot: TelegramCloudCatalogSnapshot?,
    val warning: String? = null,
    val channelId: Long? = null
)

/** Result of a best-effort batch delete within exactly one Telegram account. */
data class TelegramCloudBatchDeleteResult(
    val catalog: TelegramCloudAccountCatalog,
    val deletedEntryIds: Set<String>,
    val failures: List<String>,
    val wasCancelled: Boolean = false
)

data class TelegramCloudPostUnlockRecoveryResult(
    val catalog: TelegramCloudAccountCatalog,
    val resumedUploadCount: Int,
    val failedUploadCount: Int,
    val warning: String? = null
)

internal fun telegramCloudUploadRequiresPostUnlockRecovery(state: TelegramCloudUploadJobState): Boolean =
    state in setOf(
        TelegramCloudUploadJobState.QUEUED,
        TelegramCloudUploadJobState.UPLOADING,
        TelegramCloudUploadJobState.FAILED,
        TelegramCloudUploadJobState.CATALOG_PENDING
    )

internal fun telegramCloudUploadNeedsRecoveryAttention(state: TelegramCloudUploadJobState): Boolean =
    state == TelegramCloudUploadJobState.FAILED ||
        state == TelegramCloudUploadJobState.CATALOG_PENDING

internal fun telegramCloudUploadRecoveryIsActive(
    job: TelegramCloudUploadJob,
    nowEpochMillis: Long = System.currentTimeMillis()
): Boolean = when (job.state) {
    TelegramCloudUploadJobState.QUEUED,
    TelegramCloudUploadJobState.UPLOADING -> true
    TelegramCloudUploadJobState.CATALOG_PENDING ->
        job.leaseOwner != null && (job.leaseExpiresAtEpochMillis ?: 0L) > nowEpochMillis
    else -> false
}

/**
 * Authenticates a connected Telegram account, verifies the Cloud password against
 * its private-channel marker, and reads that account's encrypted ordinary Cloud
 * catalogue. Private Vault manifests/catalogues are never accessed here.
 *
 * No remote channel or message is created, changed, or deleted by this service.
 */
class TelegramCloudCatalogAccessService(context: Context) {
    private val appContext = context.applicationContext
    private val accounts = SharedPreferencesCloudAccountRepository(appContext)
    private val catalogStore = TelegramCloudCatalogRemoteStore(
        File(appContext.filesDir, "telegram_cloud_catalog_staging"),
        migrationTemporaryDirectory = File(appContext.cacheDir, "telegram_cloud_migration_temp")
    )
    private val passwordManager = TelegramCloudPasswordManager(
        File(appContext.noBackupFilesDir, "telegram_cloud_password")
    )
    private val channelCache = TelegramCloudChannelCache(appContext)

    /**
     * Loads one account's catalogue. The supplied password is consumed and wiped,
     * including when account/session discovery or catalogue decoding fails.
     */
    suspend fun loadAccountSnapshot(
        accountId: String,
        password: CharArray,
        deferPostUnlockWork: Boolean = false,
        onProgress: (String) -> Unit = {}
    ): TelegramCloudAccountCatalog = withContext(Dispatchers.IO) {
        try {
            require(accountId.isNotBlank()) { "Select a Telegram account." }
            val account = accounts.getAccounts().singleOrNull { it.id == accountId }
                ?: error("The selected Telegram account is no longer available.")
            require(
                account.provider == CloudProvider.TELEGRAM &&
                    account.enabled &&
                    account.connectionState == CloudConnectionState.CONNECTED
            ) { "Connect and enable the selected Telegram account before opening Cloud Storage." }

            val client = TelegramTdLibSessionRegistry.getOrCreate(appContext, account.id)
            client.start(
                TelegramApiCredentials.fromBuildConfig(),
                TelegramSessionLocation.forAccount(account.id)
            )
            client.awaitReady()

            val cachedChannelId = channelCache.load(account.id, password.copyOf())
            onProgress(if (cachedChannelId != null) {
                "Checking the saved Telegram Cloud channel…"
            } else {
                "Preparing a limited Telegram Cloud discovery scan…"
            })
            val candidates = client.discoverPrivateCloudPasswordVerifierChannels(
                preferredChatId = cachedChannelId,
                onProgress = onProgress
            )
            check(candidates.isNotEmpty()) {
                "No Habib Storage Cloud channel could be verified. Its saved reference was retained; reconnect Telegram or retry when the original channel is available."
            }
            check(!shouldInvalidateCachedCloudChannel(cachedChannelId, candidates.map { it.chatId })) {
                "The saved Cloud channel was not found in this discovery scan. Its reference was retained; no alternate channel was selected. Retry when the original channel is available."
            }

            ensureStagingDirectory()
            val matching = mutableListOf<com.habib.storage.telegram.TelegramCloudPasswordVerifierCandidate>()
            val verificationByDigest = mutableMapOf<String, Boolean>()
            candidates.forEachIndexed { index, candidate ->
                onProgress("Verifying Cloud password marker ${index + 1} of ${candidates.size}…")
                client.verifyPrivateCloudPasswordVerifierCandidate(candidate)
                val markerFile = File(stagingDirectory, "verifier-" + UUID.randomUUID() + ".tmp")
                try {
                    val downloadedSize = client.downloadEncryptedDocument(
                        candidate.chatId,
                        candidate.verifierMessageId,
                        markerFile
                    )
                    check(
                        downloadedSize == candidate.encryptedVerifierSizeBytes &&
                            markerFile.length() == candidate.encryptedVerifierSizeBytes &&
                            downloadedSize in 1L..(128L * 1024L)
                    ) { "Telegram Cloud password marker failed its size verification." }

                    val verifier = markerFile.readBytes()
                    try {
                        val digest = java.security.MessageDigest.getInstance("SHA-256")
                            .digest(verifier)
                            .joinToString("") { "%02x".format(it) }
                        val valid = verificationByDigest[digest] ?: run {
                            val verifierPassword = password.copyOf()
                            try {
                                passwordManager.verifyRemoteVerifier(verifier, verifierPassword)
                                    .also { verificationByDigest[digest] = it }
                            } finally {
                                verifierPassword.fill('\u0000')
                            }
                        }
                        if (valid) matching += candidate
                    } finally {
                        verifier.fill(0)
                    }
                } finally {
                    markerFile.delete()
                }
            }

            check(matching.isNotEmpty()) {
                "The Cloud password is incorrect, or no matching Cloud Storage channel exists."
            }
            check(matching.size == 1) {
                "More than one Cloud Storage channel matches this password. Resolve the duplicate channels before continuing."
            }

            val selected = matching.single()
            onProgress("Cloud password verified. Loading encrypted file catalogue…")
            val savedChannelPassword = password.copyOf()
            try {
                runCatching { channelCache.save(account.id, selected.chatId, savedChannelPassword) }
            } finally {
                savedChannelPassword.fill('\u0000')
            }
            var uploadRecoveryWarning: String? = null
            var migrationWarning: String? = null
            var knownPendingMessageIds: Set<Long> = emptySet()
            if (!deferPostUnlockWork) {
                val pendingJobs = try {
                    TelegramCloudUploadQueueStore(appContext).getAll().filter { job ->
                        job.accountId == account.id && telegramCloudUploadRequiresPostUnlockRecovery(job.state)
                    }
                } catch (failure: Exception) {
                    uploadRecoveryWarning = "Cloud Gallery is unlocked, but the pending upload queue could not be read: ${failure.message ?: "unknown queue error"}."
                    emptyList()
                }
                if (pendingJobs.isNotEmpty()) {
                    onProgress("Cloud password verified. Resuming ${pendingJobs.size} pending upload(s)…")
                    try {
                        TelegramCloudFileUploadService(appContext).resumePendingUploads(
                            account.id, password.copyOf()
                        )
                        val unresolvedJobs = TelegramCloudUploadQueueStore(appContext).getAll().filter { job ->
                            job.accountId == account.id &&
                                job.state in setOf(
                                    TelegramCloudUploadJobState.FAILED,
                                    TelegramCloudUploadJobState.CATALOG_PENDING
                                ) &&
                                !job.lastError.isNullOrBlank()
                        }
                        if (unresolvedJobs.isNotEmpty()) {
                            val reason = unresolvedJobs.first().lastError
                            uploadRecoveryWarning = "${unresolvedJobs.size} pending upload(s) still need attention: ${reason ?: "retry is required"}. Cloud Gallery is unlocked; retry uploads later."
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        uploadRecoveryWarning = "Cloud Gallery is unlocked. ${pendingJobs.size} pending upload(s) could not be completed now: ${failure.message ?: "upload recovery failed"}. You can retry them later."
                    }
                }
                knownPendingMessageIds = runCatching {
                    TelegramCloudUploadQueueStore(appContext).getAll()
                        .filter {
                            it.accountId == account.id &&
                                it.channelId == selected.chatId &&
                                it.state == TelegramCloudUploadJobState.CATALOG_PENDING
                        }
                        .mapNotNull { it.messageId }
                        .toSet()
                }.getOrDefault(emptySet())
                try {
                    onProgress("Checking older Cloud file names for secure migration…")
                    catalogStore.migrateLegacyNamedEntries(
                        client = client,
                        channelId = selected.chatId,
                        accountId = account.id,
                        password = password.copyOf(),
                        onProgress = onProgress,
                        knownPendingMessageIds = knownPendingMessageIds
                    )
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    migrationWarning = "Some older Cloud file names could not yet be secured: ${failure.message ?: "migration interrupted"}. Original files were preserved; reopen Cloud Gallery to retry."
                }

            }
            onProgress("Loading encrypted Cloud file catalogue…")
            // Also read this in deferred post-unlock mode; no queue-verified message
            // may be mistaken for an orphaned file while establishing the empty catalogue.
            if (knownPendingMessageIds.isEmpty()) {
                knownPendingMessageIds = runCatching {
                    TelegramCloudUploadQueueStore(appContext).getAll()
                        .filter {
                            it.accountId == account.id &&
                                it.channelId == selected.chatId &&
                                it.state == TelegramCloudUploadJobState.CATALOG_PENDING
                        }
                        .mapNotNull { it.messageId }
                        .toSet()
                }.getOrDefault(emptySet())
            }
            val cataloguePassword = password.copyOf()
            val loadResult = try {
                catalogStore.loadSnapshotWithStatus(
                    client = client,
                    channelId = selected.chatId,
                    accountId = account.id,
                    password = cataloguePassword,
                    knownPendingMessageIds = knownPendingMessageIds
                )
            } finally {
                cataloguePassword.fill('\u0000')
            }
            val warnings = listOfNotNull(loadResult.warning, uploadRecoveryWarning, migrationWarning)
            TelegramCloudAccountCatalog(
                accountId = account.id,
                accountName = account.displayName,
                snapshot = loadResult.snapshot,
                warning = warnings.takeIf { it.isNotEmpty() }?.joinToString(" "),
                channelId = selected.chatId
            )
        } finally {
            password.fill('\u0000')
        }
    }


    /**
     * Runs durable upload recovery and legacy-name migration after the Gallery has
     * already opened. Queue rows and their lease metadata remain owned by the
     * existing upload service; this method never rewrites or drops a pending job.
     */
    suspend fun recoverPostUnlockWork(
        accountId: String,
        channelId: Long,
        password: CharArray,
        onProgress: (String) -> Unit = {}
    ): TelegramCloudPostUnlockRecoveryResult = withContext(Dispatchers.IO) {
        try {
            require(accountId.isNotBlank()) { "Select a Telegram account." }
            require(channelId != 0L) { "The saved Telegram Cloud channel is unavailable." }
            val account = accounts.getAccounts().singleOrNull { it.id == accountId }
                ?: error("The selected Telegram account is no longer available.")
            require(
                account.provider == CloudProvider.TELEGRAM &&
                    account.enabled &&
                    account.connectionState == CloudConnectionState.CONNECTED
            ) { "Connect and enable the selected Telegram account before recovering Cloud uploads." }

            val client = TelegramTdLibSessionRegistry.getOrCreate(appContext, account.id)
            client.start(
                TelegramApiCredentials.fromBuildConfig(),
                TelegramSessionLocation.forAccount(account.id)
            )
            client.awaitReady()
            val channelCachePassword = password.copyOf()
            try {
                runCatching { channelCache.save(account.id, channelId, channelCachePassword) }
            } finally {
                channelCachePassword.fill('\u0000')
            }

            var warning: String? = null
            val queueStore = TelegramCloudUploadQueueStore(appContext)
            val pendingJobs = try {
                queueStore.getAll().filter { job ->
                    job.accountId == account.id && telegramCloudUploadRequiresPostUnlockRecovery(job.state)
                }
            } catch (failure: Exception) {
                warning = "The upload queue could not be read safely: ${failure.message ?: "unknown queue error"}. No saved jobs were changed."
                emptyList()
            }

            if (pendingJobs.isNotEmpty()) {
                onProgress("Resuming ${pendingJobs.size} pending upload(s)…")
                try {
                    val recoveryPassword = password.copyOf()
                    try {
                        TelegramCloudFileUploadService(appContext).resumePendingUploads(
                            account.id, recoveryPassword
                        )
                    } finally {
                        recoveryPassword.fill('\u0000')
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    warning = "Some pending uploads could not be resumed: ${failure.message ?: "upload recovery failed"}."
                }
            }

            val trackedJobIds = pendingJobs.map { it.jobId }.toSet()
            if (trackedJobIds.isNotEmpty()) {
                while (true) {
                    val trackedJobs = try {
                        queueStore.getAll().filter { it.jobId in trackedJobIds }
                    } catch (failure: Exception) {
                        warning = listOfNotNull(
                            warning,
                            "Upload progress could not be checked: ${failure.message ?: "unknown queue error"}."
                        ).joinToString(" ")
                        break
                    }
                    val activeJobs = trackedJobs.filter { job ->
                        telegramCloudUploadRecoveryIsActive(job)
                    }
                    if (activeJobs.isEmpty()) break
                    onProgress("${activeJobs.size} upload(s) still running in the background…")
                    delay(1_500L)
                }
            }

            val finalTrackedJobs = runCatching {
                queueStore.getAll().filter { it.jobId in trackedJobIds }
            }.getOrElse { failure ->
                warning = listOfNotNull(
                    warning,
                    "The final upload status could not be read: ${failure.message ?: "unknown queue error"}."
                ).joinToString(" ")
                emptyList()
            }
            val missingJobCount = (trackedJobIds.size - finalTrackedJobs.size).coerceAtLeast(0)
            val failedCount = finalTrackedJobs.count { telegramCloudUploadNeedsRecoveryAttention(it.state) }
            val resumedCount = finalTrackedJobs.count { it.state == TelegramCloudUploadJobState.VERIFIED }
            if (missingJobCount > 0) {
                warning = listOfNotNull(warning, "$missingJobCount upload queue record(s) could not be found after recovery.").joinToString(" ")
            }
            if (failedCount > 0 && warning == null) {
                warning = "$failedCount pending upload(s) still need attention."
            }

            val knownPendingMessageIds = runCatching {
                queueStore.getAll()
                    .filter {
                        it.accountId == account.id &&
                            it.channelId == channelId &&
                            it.state == TelegramCloudUploadJobState.CATALOG_PENDING
                    }
                    .mapNotNull { it.messageId }
                    .toSet()
            }.getOrDefault(emptySet())
            try {
                onProgress("Checking older Cloud file names for secure migration…")
                val migrationPassword = password.copyOf()
                try {
                    catalogStore.migrateLegacyNamedEntries(
                        client = client,
                        channelId = channelId,
                        accountId = account.id,
                        password = migrationPassword,
                        onProgress = onProgress,
                        knownPendingMessageIds = knownPendingMessageIds
                    )
                } finally {
                    migrationPassword.fill('\u0000')
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                warning = listOfNotNull(
                    warning,
                    "Some older Cloud file names could not yet be secured: ${failure.message ?: "migration interrupted"}. Original files were preserved."
                ).joinToString(" ")
            }

            onProgress("Refreshing the Cloud file catalogue…")
            val cataloguePassword = password.copyOf()
            val loadResult = try {
                catalogStore.loadSnapshotWithStatus(
                    client = client,
                    channelId = channelId,
                    accountId = account.id,
                    password = cataloguePassword,
                    knownPendingMessageIds = knownPendingMessageIds
                )
            } finally {
                cataloguePassword.fill('\u0000')
            }
            warning = listOfNotNull(warning, loadResult.warning).joinToString(" ").ifBlank { null }
            TelegramCloudPostUnlockRecoveryResult(
                catalog = TelegramCloudAccountCatalog(
                    accountId = account.id,
                    accountName = account.displayName,
                    snapshot = loadResult.snapshot,
                    warning = loadResult.warning,
                    channelId = channelId
                ),
                resumedUploadCount = resumedCount,
                failedUploadCount = failedCount,
                warning = warning
            )
        } finally {
            password.fill('\u0000')
        }
    }

    /**
     * Authenticates the selected Telegram account again, then commits a logical
     * display-name rename to its encrypted catalogue. The original encrypted
     * Telegram document and all remote identifiers remain unchanged.
     */
    suspend fun renameAccountFile(
        accountId: String,
        expectedEntry: TelegramCloudCatalogEntry,
        newDisplayName: String,
        password: CharArray
    ): TelegramCloudAccountCatalog = withContext(Dispatchers.IO) {
        try {
            require(accountId.isNotBlank()) { "Select a Telegram account." }
            val account = accounts.getAccounts().singleOrNull { it.id == accountId }
                ?: error("The selected Telegram account is no longer available.")
            require(
                account.provider == CloudProvider.TELEGRAM &&
                    account.enabled &&
                    account.connectionState == CloudConnectionState.CONNECTED
            ) { "Connect and enable the selected Telegram account before renaming Cloud files." }

            val client = TelegramTdLibSessionRegistry.getOrCreate(appContext, account.id)
            client.start(
                TelegramApiCredentials.fromBuildConfig(),
                TelegramSessionLocation.forAccount(account.id)
            )
            client.awaitReady()

            val cachedChannelId = channelCache.load(account.id, password.copyOf())
            val candidates = client.discoverPrivateCloudPasswordVerifierChannels(cachedChannelId)
            check(candidates.isNotEmpty()) {
                "No Habib Storage Cloud channel could be verified. The saved reference was retained; retry when the original channel is available."
            }
            check(!shouldInvalidateCachedCloudChannel(cachedChannelId, candidates.map { it.chatId })) {
                "The saved Cloud channel was not found in this discovery scan. Its reference was retained; no alternate channel was selected."
            }
            ensureStagingDirectory()
            val matching = mutableListOf<com.habib.storage.telegram.TelegramCloudPasswordVerifierCandidate>()
            candidates.forEach { candidate ->
                client.verifyPrivateCloudPasswordVerifierCandidate(candidate)
                val markerFile = File(stagingDirectory, "verifier-" + UUID.randomUUID() + ".tmp")
                try {
                    val downloadedSize = client.downloadEncryptedDocument(
                        candidate.chatId,
                        candidate.verifierMessageId,
                        markerFile
                    )
                    check(
                        downloadedSize == candidate.encryptedVerifierSizeBytes &&
                            markerFile.length() == candidate.encryptedVerifierSizeBytes &&
                            downloadedSize in 1L..(128L * 1024L)
                    ) { "Telegram Cloud password marker failed its size verification." }

                    val verifier = markerFile.readBytes()
                    try {
                        if (passwordManager.verifyRemoteVerifier(verifier, password.copyOf())) {
                            matching += candidate
                        }
                    } finally {
                        verifier.fill(0)
                    }
                } finally {
                    markerFile.delete()
                }
            }
            check(matching.isNotEmpty()) {
                "The Cloud password is incorrect, or no matching Cloud Storage channel exists."
            }
            check(matching.size == 1) {
                "More than one Cloud Storage channel matches this password. Resolve the duplicate channels before continuing."
            }

            val selected = matching.single()
            channelCache.save(account.id, selected.chatId, password.copyOf())
            val updated = catalogStore.renameEntry(
                client = client,
                channelId = selected.chatId,
                accountId = account.id,
                expectedEntry = expectedEntry,
                newDisplayName = newDisplayName,
                password = password.copyOf()
            )
            TelegramCloudAccountCatalog(
                accountId = account.id,
                accountName = account.displayName,
                snapshot = updated,
                channelId = selected.chatId
            )
        } finally {
            password.fill('\u0000')
        }
    }

    /**
     * Authenticates one Telegram account and deletes only the selected, verified
     * ordinary Cloud document. Other Telegram accounts and Vault data are untouched.
     */
    suspend fun deleteAccountFile(
        accountId: String,
        expectedEntry: TelegramCloudCatalogEntry,
        password: CharArray
    ): TelegramCloudAccountCatalog = withContext(Dispatchers.IO) {
        try {
            require(accountId.isNotBlank()) { "Select a Telegram account." }
            val account = accounts.getAccounts().singleOrNull { it.id == accountId }
                ?: error("The selected Telegram account is no longer available.")
            require(
                account.provider == CloudProvider.TELEGRAM &&
                    account.enabled &&
                    account.connectionState == CloudConnectionState.CONNECTED
            ) { "Connect and enable the selected Telegram account before deleting Cloud files." }

            val client = TelegramTdLibSessionRegistry.getOrCreate(appContext, account.id)
            client.start(
                TelegramApiCredentials.fromBuildConfig(),
                TelegramSessionLocation.forAccount(account.id)
            )
            client.awaitReady()

            val cachedChannelId = channelCache.load(account.id, password.copyOf())
            val candidates = client.discoverPrivateCloudPasswordVerifierChannels(cachedChannelId)
            check(candidates.isNotEmpty()) {
                "No Habib Storage Cloud channel could be verified. The saved reference was retained; retry when the original channel is available."
            }
            check(!shouldInvalidateCachedCloudChannel(cachedChannelId, candidates.map { it.chatId })) {
                "The saved Cloud channel was not found in this discovery scan. Its reference was retained; no alternate channel was selected."
            }
            ensureStagingDirectory()
            val matching = mutableListOf<com.habib.storage.telegram.TelegramCloudPasswordVerifierCandidate>()
            candidates.forEach { candidate ->
                client.verifyPrivateCloudPasswordVerifierCandidate(candidate)
                val markerFile = File(stagingDirectory, "verifier-" + UUID.randomUUID() + ".tmp")
                try {
                    val downloadedSize = client.downloadEncryptedDocument(
                        candidate.chatId,
                        candidate.verifierMessageId,
                        markerFile
                    )
                    check(
                        downloadedSize == candidate.encryptedVerifierSizeBytes &&
                            markerFile.length() == candidate.encryptedVerifierSizeBytes &&
                            downloadedSize in 1L..(128L * 1024L)
                    ) { "Telegram Cloud password marker failed its size verification." }

                    val verifier = markerFile.readBytes()
                    try {
                        if (passwordManager.verifyRemoteVerifier(verifier, password.copyOf())) {
                            matching += candidate
                        }
                    } finally {
                        verifier.fill(0)
                    }
                } finally {
                    markerFile.delete()
                }
            }
            check(matching.isNotEmpty()) {
                "The Cloud password is incorrect, or no matching Cloud Storage channel exists."
            }
            check(matching.size == 1) {
                "More than one Cloud Storage channel matches this password. Resolve the duplicate channels before continuing."
            }

            val selected = matching.single()
            channelCache.save(account.id, selected.chatId, password.copyOf())
            val updated = catalogStore.deleteEntry(
                client = client,
                channelId = selected.chatId,
                accountId = account.id,
                expectedEntry = expectedEntry,
                password = password.copyOf()
            )
            TelegramCloudAccountCatalog(
                accountId = account.id,
                accountName = account.displayName,
                snapshot = updated,
                channelId = selected.chatId
            )
        } finally {
            password.fill('\u0000')
        }
    }

    /**
     * Deletes selected ordinary Cloud files sequentially from one Telegram account.
     * Each item is independently re-authenticated and verified against the latest
     * catalogue. Successful items remain committed if a later item fails.
     */
    suspend fun deleteAccountFiles(
        currentCatalog: TelegramCloudAccountCatalog,
        expectedEntries: List<TelegramCloudCatalogEntry>,
        password: CharArray,
        shouldContinue: () -> Boolean = { true }
    ): TelegramCloudBatchDeleteResult = withContext(Dispatchers.IO) {
        try {
            require(expectedEntries.isNotEmpty()) { "Select at least one Cloud file." }
            require(currentCatalog.accountId.isNotBlank()) { "Select a Telegram account." }
            require(expectedEntries.map { it.entryId }.distinct().size == expectedEntries.size) {
                "The selection contains duplicate Cloud file references."
            }
            val deleted = linkedSetOf<String>()
            val failures = mutableListOf<String>()
            var latestCatalog = currentCatalog
            var wasCancelled = false
            for (entry in expectedEntries) {
                if (!shouldContinue()) {
                    wasCancelled = true
                    break
                }
                try {
                    latestCatalog = deleteAccountFile(
                        accountId = currentCatalog.accountId,
                        expectedEntry = entry,
                        password = password.copyOf()
                    )
                    deleted += entry.entryId
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    failures += "${entry.displayName}: ${failure.message ?: "Delete failed."}"
                }
            }
            TelegramCloudBatchDeleteResult(
                catalog = latestCatalog,
                deletedEntryIds = deleted,
                failures = failures,
                wasCancelled = wasCancelled
            )
        } finally {
            password.fill('\u0000')
        }
    }

    /** Loads multiple selected Telegram accounts independently, preserving account scope. */
    suspend fun loadSelectedAccountSnapshots(
        accountIds: Set<String>,
        password: CharArray
    ): List<TelegramCloudAccountCatalog> = withContext(Dispatchers.IO) {
        try {
            require(accountIds.isNotEmpty()) { "Select at least one Telegram account." }
            accountIds.sorted().map { accountId ->
                loadAccountSnapshot(accountId, password.copyOf())
            }
        } finally {
            password.fill('\u0000')
        }
    }

    private val stagingDirectory: File
        get() = File(appContext.cacheDir, "telegram_cloud_catalog_access")

    private fun ensureStagingDirectory() {
        check(stagingDirectory.mkdirs() || stagingDirectory.isDirectory) {
            "Could not create private temporary storage for Telegram Cloud verification."
        }
    }
}
