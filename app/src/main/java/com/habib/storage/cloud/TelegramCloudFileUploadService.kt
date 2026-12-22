package com.habib.storage.cloud

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.habib.storage.TelegramFileLimitPolicy
import com.habib.storage.telegram.TelegramApiCredentials
import com.habib.storage.telegram.TelegramSessionLocation
import com.habib.storage.telegram.TelegramTdLibSessionRegistry
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.FilterInputStream
import java.io.InputStream
import java.util.UUID
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * Reads the pre-unification upload channel preference only for one-time migration.
 * New channel references are stored in TelegramCloudChannelCache, shared with Gallery.
 */
internal class TelegramCloudLegacyChannelRepository(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences(
        "telegram_cloud_upload_channels_v1",
        Context.MODE_PRIVATE
    )

    @Synchronized
    fun getChannelId(accountId: String): Long? {
        require(accountId.isNotBlank())
        return preferences.getString(key(accountId), null)?.toLongOrNull()?.takeIf { it != 0L }
    }

    @Synchronized
    fun removeChannelId(accountId: String): Boolean {
        require(accountId.isNotBlank())
        return preferences.edit().remove(key(accountId)).commit()
    }

    private fun key(accountId: String): String =
        "channel_" + UUID.nameUUIDFromBytes(accountId.toByteArray(Charsets.UTF_8)).toString()
}

data class TelegramCloudUploadResult(
    val accountId: String,
    val accountName: String,
    val success: Boolean,
    val message: String
)

/**
 * Uploads ordinary device files directly to independent Telegram Cloud Storage.
 * The source URI is read-only and never moved or deleted. A temporary copy is encrypted
 * with the separate Cloud Storage password using Argon2id + AES-256-GCM. Only an opaque
 * encrypted document is sent to Telegram. The Private Vault is never accessed or changed.
 */
class TelegramCloudFileUploadService(context: Context) {
    private val appContext = context.applicationContext
    private val accountRepository = SharedPreferencesCloudAccountRepository(appContext)
    private val channelCache = TelegramCloudChannelCache(appContext)
    private val legacyChannels = TelegramCloudLegacyChannelRepository(appContext)
    private val uploadQueue = TelegramCloudUploadQueueStore(appContext)
    private val passwordManager = TelegramCloudPasswordManager(
        File(appContext.noBackupFilesDir, "telegram_cloud_password")
    )
    private val crypto = TelegramCloudFileCrypto()
    private val catalogStore = TelegramCloudCatalogRemoteStore(
        File(appContext.filesDir, "telegram_cloud_catalog_staging")
    )
    private val catalogMetadataStore = TelegramCloudUploadCatalogMetadataStore(
        File(appContext.filesDir, "telegram_cloud_upload_staging")
    )

    suspend fun upload(
        sourceUri: Uri,
        selectedAccountIds: Set<String>,
        password: CharArray,
        premiumAccountIds: Set<String> = emptySet(),
        folderPath: String = "",
        onProgress: (String) -> Unit = {}
    ): List<TelegramCloudUploadResult> = withContext(Dispatchers.IO) {
        var encryptedSource: File? = null
        var remoteVerifier: ByteArray? = null
        var originalSizeBytes = 0L
        var sourceSha256 = ""
        fun reportProgress(message: String) {
            onProgress(message)
            TelegramCloudUploadNotifications.showProgress(appContext, message)
        }
        try {
            val targetFolderPath = normalizeTelegramCloudFolderPath(folderPath)
            require(password.size in 6..128) {
                "Enter the Telegram Cloud Storage encryption password (at least 6 characters)."
            }
            require(selectedAccountIds.isNotEmpty()) { "Select at least one Telegram account." }
            check(passwordManager.verify(password.copyOf())) {
                "The entered password does not match the configured Telegram Cloud password."
            }
            remoteVerifier = passwordManager.exportRemoteVerifier()

            val configuredAccounts = accountRepository.getAccounts()
                .filter { it.id in selectedAccountIds }
            require(configuredAccounts.size == selectedAccountIds.size) {
                "One or more selected Telegram accounts are no longer available."
            }
            val destinations = configuredAccounts.filter {
                it.provider == CloudProvider.TELEGRAM &&
                    it.enabled &&
                    it.connectionState == CloudConnectionState.CONNECTED
            }
            require(destinations.size == selectedAccountIds.size) {
                "Every selected Telegram account must be enabled and connected."
            }

            reconcilePendingCatalogEntries(configuredAccounts, remoteVerifier!!, password)
            currentCoroutineContext().ensureActive()
            val resolver = appContext.contentResolver
            val displayName = resolver.query(
                sourceUri,
                arrayOf(OpenableColumns.DISPLAY_NAME),
                null,
                null,
                null
            )?.use { cursor ->
                val column = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (cursor.moveToFirst() && column >= 0) cursor.getString(column) else null
            }?.takeIf(String::isNotBlank) ?: "Selected file"
            val catalogDisplayName = safeCatalogDisplayName(displayName)
            val catalogMimeType = safeCatalogMimeType(runCatching { resolver.getType(sourceUri) }.getOrNull())

            val stagingDirectory = File(appContext.filesDir, "telegram_cloud_upload_staging")
            check(stagingDirectory.mkdirs() || stagingDirectory.isDirectory) {
                "Could not create the private Telegram Cloud upload staging directory."
            }
            encryptedSource = File(stagingDirectory, "source-" + UUID.randomUUID().toString().replace("-", "") + ".hsc")
            reportProgress("Encrypting a temporary copy of " + displayName + "…")
            val input = resolver.openInputStream(sourceUri)
                ?: error("Android could not open the selected source file.")
            input.use { source ->
                val countedSource = CountingInputStream(source, MessageDigest.getInstance("SHA-256"))
                FileOutputStream(encryptedSource!!).use { output ->
                    val encryptionPassword = password.copyOf()
                    try {
                        crypto.encrypt(countedSource, output, encryptionPassword)
                    } finally {
                        encryptionPassword.fill('\u0000')
                    }
                    output.fd.sync()
                }
                originalSizeBytes = countedSource.bytesRead
                sourceSha256 = countedSource.sha256Hex()
            }
            check(originalSizeBytes > 0L) {
                "Empty files cannot be added to Telegram Cloud Storage."
            }
            check(encryptedSource!!.isFile && encryptedSource!!.length() > 0L) {
                "The encrypted temporary copy could not be created."
            }
            val oversizedDestination = destinations.firstOrNull { account ->
                originalSizeBytes > TelegramFileLimitPolicy.maximumBytes(account.id in premiumAccountIds)
            }
            require(oversizedDestination == null) {
                val premium = oversizedDestination?.let { it.id in premiumAccountIds } == true
                "The selected file exceeds the ${if (premium) "4 GB Premium" else "2 GB standard"} per-file limit for ${oversizedDestination?.displayName ?: "a selected Telegram account"}. No destination was uploaded."
            }
            val oversizedEncryptedDestination = destinations.firstOrNull { account ->
                encryptedSource!!.length() >
                    TelegramFileLimitPolicy.maximumBytes(account.id in premiumAccountIds)
            }
            require(oversizedEncryptedDestination == null) {
                val premium = oversizedEncryptedDestination?.let { it.id in premiumAccountIds } == true
                "The encrypted copy exceeds the ${if (premium) "4 GB Premium" else "2 GB standard"} per-file Telegram limit for ${oversizedEncryptedDestination?.displayName ?: "a selected account"}. No destination was uploaded."
            }

            destinations.map { account ->
                currentCoroutineContext().ensureActive()
                var queuedJob: TelegramCloudUploadJob? = null
                val leaseOwner = "foreground-" + UUID.randomUUID().toString()
                var destinationCopy: File? = null
                var uploadLeaseHeartbeat: kotlinx.coroutines.Job? = null
                try {
                    reportProgress("Preparing " + account.displayName + "…")
                    val client = TelegramTdLibSessionRegistry.getOrCreate(appContext, account.id)
                    client.start(
                        TelegramApiCredentials.fromBuildConfig(),
                        TelegramSessionLocation.forAccount(account.id)
                    )
                    client.awaitReady()

                    val channelId = resolveExistingOrCreateCloudChannel(
                        client = client,
                        accountId = account.id,
                        password = password.copyOf()
                    )

                    val storedVerifier = client.loadOrCreateCloudPasswordVerifier(
                        channelId,
                        remoteVerifier ?: error("Cloud password verifier is unavailable.")
                    )
                    try {
                        check(passwordManager.verifyRemoteVerifier(storedVerifier, password.copyOf())) {
                            "This Telegram account already has a different Cloud password. No files were uploaded to it."
                        }
                    } finally {
                        storedVerifier.fill(0)
                    }

                    // A damaged historical snapshot is not a reason to block uploads when
                    // at least one independently verified snapshot can reconstruct the list.
                    // Keep the damaged remote copy and explain the limitation to the user.
                    val catalogueStatus = catalogStore.loadSnapshotWithStatus(
                        client = client,
                        channelId = channelId,
                        accountId = account.id,
                        password = password.copyOf()
                    )
                    val existingSnapshot = requireSafeCloudCatalogForMutation(catalogueStatus)
                    val catalogueWarning = catalogueStatus.warning
                    catalogueWarning?.let { warning ->
                        reportProgress(
                            "Cloud list warning for ${account.displayName}: $warning " +
                                "Upload is continuing using verified entries; damaged history is preserved."
                        )
                    }

                    // The remote Telegram document name is random and independent of both
                    // the password and file contents. The content fingerprint is stored only
                    // inside the password-encrypted catalogue for duplicate detection.
                    val opaqueName = newTelegramCloudOpaqueFileName()
                    val legacyName = legacyCloudFingerprintFileName(sourceSha256, password)
                    val matchingEntries = existingSnapshot?.entries?.filter {
                        it.contentFingerprint == sourceSha256 ||
                            (it.contentFingerprint == null && it.opaqueFileName == legacyName)
                    }.orEmpty()
                    var matchingRemoteCopyExists = false
                    matchingEntries.forEach { entry ->
                        if (client.isVerifiedCloudDocumentPresent(
                                channelId = channelId,
                                messageId = entry.messageId,
                                expectedOpaqueFileName = entry.opaqueFileName,
                                expectedRemoteFileId = entry.remoteFileId,
                                expectedEncryptedSizeBytes = entry.encryptedSizeBytes
                            )
                        ) {
                            matchingRemoteCopyExists = true
                        } else {
                            // Telegram confirms the old file was deleted outside the app.
                            // Repair the encrypted catalogue before creating a new upload.
                            catalogStore.deleteEntry(
                                client = client,
                                channelId = channelId,
                                accountId = account.id,
                                expectedEntry = entry,
                                password = password.copyOf()
                            )
                        }
                    }
                    if (matchingRemoteCopyExists) {
                        return@map TelegramCloudUploadResult(
                            accountId = account.id,
                            accountName = account.displayName,
                            success = true,
                            message = "This file is already present in this Telegram account. No duplicate was uploaded." +
                                (catalogueWarning?.let { " Cloud list warning: $it" } ?: "")
                        )
                    }
                    if (matchingEntries.isNotEmpty()) {
                        reportProgress(
                            "A previous copy of this file was deleted from ${account.displayName}. " +
                                "The old catalogue entry was repaired; uploading a fresh encrypted copy…"
                        )
                    }

                    // TDLib consumes/renames its input file. Give each destination its own
                    // disposable copy so mirrored uploads remain independent.
                    val jobId = UUID.randomUUID().toString()
                    val jobStagingDirectory = File(stagingDirectory, "job-$jobId")
                    check(jobStagingDirectory.mkdirs() || jobStagingDirectory.isDirectory) {
                        "Could not create isolated encrypted staging for this Telegram upload job."
                    }
                    val accountStagingFile = File(jobStagingDirectory, opaqueName)
                    destinationCopy = accountStagingFile
                    if (accountStagingFile.exists()) {
                        check(accountStagingFile.isFile && accountStagingFile.length() == encryptedSource!!.length()) {
                            "An existing encrypted staging copy does not match the selected upload."
                        }
                    } else {
                        FileInputStream(encryptedSource!!).use { source ->
                            FileOutputStream(accountStagingFile).use { output ->
                                source.copyTo(output)
                                output.fd.sync()
                            }
                        }
                    }
                    check(destinationCopy!!.length() == encryptedSource!!.length()) {
                        "The encrypted destination copy is incomplete."
                    }
                    val jobIdentity = TelegramCloudUploadJob(
                        jobId = jobId,
                        accountId = account.id,
                        channelId = channelId,
                        opaqueFileName = opaqueName,
                        stagingPath = accountStagingFile.canonicalPath,
                        expectedSizeBytes = accountStagingFile.length()
                    )
                    val encryptedMetadataPath = catalogMetadataStore.write(
                        jobId = jobIdentity.jobId,
                        displayName = catalogDisplayName,
                        mimeType = catalogMimeType,
                        originalSizeBytes = originalSizeBytes,
                        folderPath = targetFolderPath,
                        contentFingerprint = sourceSha256,
                        password = password.copyOf()
                    )
                    val initialJob = jobIdentity.copy(catalogMetadataPath = encryptedMetadataPath)
                    uploadQueue.save(initialJob)
                    queuedJob = uploadQueue.claim(
                        initialJob.jobId, leaseOwner, leaseDurationMillis = 15L * 60L * 1000L
                    ) ?: error("This upload is already being processed by another task.")
                    uploadLeaseHeartbeat = kotlinx.coroutines.CoroutineScope(currentCoroutineContext()).launch {
                        while (true) {
                            delay(60_000L)
                            check(uploadQueue.renewLease(
                                initialJob.jobId, leaseOwner, leaseDurationMillis = 15L * 60L * 1000L
                            ) != null) {
                                "The foreground upload lost its processing lease; encrypted staging was retained."
                            }
                        }
                    }
                    // The worker is durable recovery; the foreground upload keeps the lease.
                    // If the process dies, the worker resumes after the lease expires.
                    runCatching { TelegramCloudUploadScheduler.enqueue(appContext, initialJob.jobId) }
                        .onFailure { failure ->
                            if (failure is CancellationException) throw failure
                            uploadQueue.recordEnqueueFailure(
                                initialJob.jobId,
                                failure.message ?: "WorkManager enqueue failed."
                            )
                        }
                    reportProgress("Uploading encrypted copy to " + account.displayName + "…")
                    val remote = client.uploadEncryptedDocument(
                        channelId,
                        accountStagingFile,
                        opaqueName,
                        onMessageQueued = { messageId ->
                            val current = queuedJob ?: initialJob
                            val updated = current.copy(
                                messageId = messageId,
                                state = TelegramCloudUploadJobState.UPLOADING,
                                updatedAtEpochMillis = System.currentTimeMillis()
                            )
                            uploadQueue.save(updated)
                            queuedJob = updated
                        },
                        onProgress = { uploaded, total ->
                            val current = uploadQueue.renewLease(initialJob.jobId, leaseOwner, leaseDurationMillis = 15L * 60L * 1000L)
                                ?: error("The upload processing lease was lost; the encrypted staging file was retained.")
                            val safeTotal = total.coerceAtLeast(1L)
                            val updated = current.copy(
                                uploadedBytes = uploaded.coerceIn(0L, current.expectedSizeBytes),
                                state = TelegramCloudUploadJobState.UPLOADING,
                                updatedAtEpochMillis = System.currentTimeMillis()
                            )
                            uploadQueue.save(updated)
                            queuedJob = updated
                            val percent = (uploaded * 100L / safeTotal).coerceIn(0L, 100L)
                            reportProgress("Uploading to " + account.displayName + "… " + percent + "%")
                        }
                    )

                    check(remote.chatId == channelId && remote.sizeBytes == encryptedSource!!.length()) {
                        "Telegram upload verification did not match the encrypted source."
                    }
                    check(remote.remoteFileId.isNotBlank() && remote.messageId > 0L) {
                        "Telegram did not return a verified remote file reference."
                    }
                    // Publish the account-scoped encrypted catalogue only after the file copy
                    // is confirmed by Telegram. If this fails, keep the durable upload job and
                    // encrypted staging copy so a retry can reconcile the same remote message.
                    val catalogEntry = TelegramCloudCatalogEntry(
                        // Stable for this durable job (including catalogue recovery), but
                        // different for a later user-initiated upload of the same content.
                        entryId = UUID.nameUUIDFromBytes(
                            (account.id + ":" + initialJob.jobId).toByteArray(Charsets.UTF_8)
                        ).toString(),
                        displayName = catalogDisplayName,
                        mimeType = catalogMimeType,
                        folderPath = targetFolderPath,
                        originalSizeBytes = originalSizeBytes,
                        encryptedSizeBytes = remote.sizeBytes,
                        opaqueFileName = opaqueName,
                        messageId = remote.messageId,
                        remoteFileId = remote.remoteFileId,
                        uploadedAtEpochMillis = System.currentTimeMillis(),
                        contentFingerprint = sourceSha256
                    )
                    check(uploadQueue.renewLease(
                        initialJob.jobId, leaseOwner, leaseDurationMillis = 15L * 60L * 1000L
                    ) != null) {
                        "The upload processing lease was lost before catalogue publication; encrypted staging was retained."
                    }
                    catalogStore.appendEntry(
                        client = client,
                        channelId = channelId,
                        accountId = account.id,
                        entry = catalogEntry,
                        password = password.copyOf(),
                        beforePublish = {
                            uploadQueue.isLeaseOwned(initialJob.jobId, leaseOwner)
                        }
                    )
                    check(uploadQueue.renewLease(
                        initialJob.jobId, leaseOwner, leaseDurationMillis = 15L * 60L * 1000L
                    ) != null) {
                        "The upload processing lease was lost after catalogue publication; retry will reconcile the same entry."
                    }
                    // The staging file is released only after both the remote file and
                    // its encrypted catalogue entry have been verified.
                    // encrypted remote copy. Interrupted/failed sends keep their source.
                    queuedJob?.let { job ->
                        uploadQueue.save(job.copy(
                            uploadedBytes = job.expectedSizeBytes,
                            state = TelegramCloudUploadJobState.VERIFIED,
                            lastError = null,
                            updatedAtEpochMillis = System.currentTimeMillis()
                        ))
                    }
                    check(destinationCopy!!.delete() || !destinationCopy!!.exists()) {
                        "The verified encrypted staging copy could not be cleaned up."
                    }
                    check(destinationCopy!!.parentFile?.delete() != false) {
                        "The isolated encrypted staging directory could not be cleaned up."
                    }
                    uploadLeaseHeartbeat?.cancel()
                    check(uploadQueue.renewLease(
                        initialJob.jobId, leaseOwner, leaseDurationMillis = 15L * 60L * 1000L
                    ) != null) {
                        "The upload processing lease was lost before queue finalization."
                    }
                    queuedJob?.let { job ->
                        check(uploadQueue.removeOwned(
                            job.jobId, leaseOwner, TelegramCloudUploadJobState.VERIFIED
                        )) {
                            "The verified upload could not be finalized under its original lease."
                        }
                        catalogMetadataStore.delete(job.catalogMetadataPath, job.jobId)
                    }
                    TelegramCloudUploadResult(
                        accountId = account.id,
                        accountName = account.displayName,
                        success = true,
                        message = "Encrypted copy uploaded and verified. The original phone file was not changed." +
                            (catalogueWarning?.let { " Cloud list warning: $it" } ?: "")
                    )
                } catch (cancelled: CancellationException) {
                    uploadLeaseHeartbeat?.cancel()
                    queuedJob?.let { job ->
                        uploadQueue.save(job.copy(
                            state = TelegramCloudUploadJobState.QUEUED,
                            lastError = "Upload interrupted; encrypted staging copy retained.",
                            updatedAtEpochMillis = System.currentTimeMillis()
                        ))
                        uploadQueue.release(job.jobId, leaseOwner)
                    }
                    throw cancelled
                } catch (error: Exception) {
                    uploadLeaseHeartbeat?.cancel()
                    if (queuedJob == null) {
                        destinationCopy?.delete()
                        destinationCopy?.parentFile?.delete()
                    }
                    queuedJob?.let { job ->
                        val failureReason = error.message ?: "Upload failed."
                        val failed = uploadQueue.recordFailure(job.jobId, leaseOwner, failureReason)
                        if (failed?.state == TelegramCloudUploadJobState.QUEUED) {
                            runCatching { TelegramCloudUploadScheduler.enqueue(appContext, job.jobId) }
                                .onFailure { failure ->
                                    if (failure is CancellationException) throw failure
                                    uploadQueue.recordEnqueueFailure(
                                        job.jobId,
                                        failure.message ?: "WorkManager enqueue failed."
                                    )
                                }
                        } else if (failed?.state == TelegramCloudUploadJobState.FAILED) {
                            TelegramCloudUploadNotifications.showResult(
                                appContext, "Telegram upload stopped",
                                failed.lastError ?: failureReason
                            )
                        }
                    }
                    TelegramCloudUploadResult(
                        accountId = account.id,
                        accountName = account.displayName,
                        success = false,
                        message = error.message ?: "Upload failed."
                    )
                } finally {
                    uploadLeaseHeartbeat?.cancel()
                }
            }.also { uploadResults ->
                val succeeded = uploadResults.isNotEmpty() && uploadResults.all { it.success }
                TelegramCloudUploadNotifications.showResult(
                    appContext,
                    if (succeeded) "Telegram upload complete" else "Telegram upload finished",
                    if (succeeded) "All selected encrypted files were uploaded and verified."
                    else "Upload finished with one or more destination errors."
                )
            }
        } catch (cancelled: CancellationException) {
            TelegramCloudUploadNotifications.showResult(
                appContext,
                "Telegram upload stopped",
                "The current operation was interrupted. Unfinished encrypted staging is retained for recovery."
            )
            throw cancelled
        } finally {
            encryptedSource?.delete()
            remoteVerifier?.fill(0)
            password.fill('\u0000')
        }
    }

    private suspend fun resolveExistingOrCreateCloudChannel(
        client: com.habib.storage.telegram.TdLibTelegramPersonalAccountClient,
        accountId: String,
        password: CharArray
    ): Long {
        try {
            // Gallery and Upload share this encrypted channel cache. Read the old
            // upload preference only as a migration hint; validate it through TDLib.
            val cachedChannelId = channelCache.load(accountId, password.copyOf())
                ?: legacyChannels.getChannelId(accountId)
            val candidates = client.discoverPrivateCloudPasswordVerifierChannels(
                preferredChatId = cachedChannelId
            )
            if (candidates.isEmpty()) {
                check(shouldCreateNewTelegramCloudChannel(
                    hasSavedChannelReference = cachedChannelId != null,
                    discoveredCandidateCount = candidates.size,
                    discoveryCompleted = true
                )) {
                    "The saved Habib Storage Cloud channel could not be verified. No new channel was created, to avoid splitting your files. Reconnect Telegram or retry when the original channel is available."
                }
                return client.createPrivateVaultChannel(
                    title = "Habib Storage Cloud Storage",
                    description = "Private Habib Storage encrypted cloud files. File contents and names are encrypted before upload."
                ).also { createdChannelId ->
                    channelCache.save(accountId, createdChannelId, password.copyOf())
                    legacyChannels.removeChannelId(accountId)
                }
            }

            check(!shouldInvalidateCachedCloudChannel(cachedChannelId, candidates.map { it.chatId })) {
                "The saved Cloud channel was not found in this discovery scan. Its reference was retained; no alternate channel was selected. Retry when the original channel is available."
            }

            val matches = mutableListOf<Long>()
            val verifierFile = File(appContext.cacheDir, "cloud-verifier-" + UUID.randomUUID() + ".tmp")
            try {
                candidates.forEach { candidate ->
                    client.verifyPrivateCloudPasswordVerifierCandidate(candidate)
                    val downloaded = client.downloadEncryptedDocument(
                        candidate.chatId, candidate.verifierMessageId, verifierFile
                    )
                    check(downloaded == candidate.encryptedVerifierSizeBytes &&
                        verifierFile.length() == candidate.encryptedVerifierSizeBytes) {
                        "An existing Telegram Cloud password marker failed verification."
                    }
                    val verifier = verifierFile.readBytes()
                    try {
                        if (passwordManager.verifyRemoteVerifier(verifier, password.copyOf())) {
                            matches += candidate.chatId
                        }
                    } finally {
                        verifier.fill(0)
                        verifierFile.delete()
                    }
                }
            } finally {
                verifierFile.delete()
            }
            check(matches.size == 1) {
                if (matches.isEmpty()) {
                    "An existing Habib Storage Cloud channel was found, but its password does not match. No new channel was created."
                } else {
                    "More than one Habib Storage Cloud channel matches this password. Resolve duplicate channels before uploading."
                }
            }
            return matches.single().also { channelId ->
                channelCache.save(accountId, channelId, password.copyOf())
                check(legacyChannels.removeChannelId(accountId)) {
                    "The legacy Telegram Cloud channel reference could not be cleared."
                }
            }
        } finally {
            password.fill('\u0000')
        }
    }

    /**
     * Requeues interrupted encrypted transfers and publishes completed background uploads
     * when the user opens/unlocks Cloud Gallery. Each catalogue job is isolated so one
     * corrupt or unavailable item cannot prevent the remaining jobs from reconciling.
     */
    suspend fun resumePendingUploads(accountId: String, password: CharArray) = withContext(Dispatchers.IO) {
        try {
            val account = accountRepository.getAccounts().singleOrNull { it.id == accountId }
                ?: error("The selected Telegram account is no longer available.")
            require(account.provider == CloudProvider.TELEGRAM && account.enabled &&
                account.connectionState == CloudConnectionState.CONNECTED) {
                "Connect and enable the selected Telegram account before resuming uploads."
            }
            check(passwordManager.verify(password.copyOf())) {
                "The entered password does not match the configured Telegram Cloud password."
            }
            val recoveredJobs = uploadQueue.recoverExpiredLeases()
            recoveredJobs.forEach { job ->
                runCatching {
                    TelegramCloudUploadScheduler.enqueue(appContext, job.jobId, replaceExisting = true)
                }.onFailure { failure ->
                    if (failure is CancellationException) throw failure
                    uploadQueue.recordEnqueueFailure(
                        job.jobId,
                        failure.message ?: "WorkManager enqueue failed."
                    )
                }
            }
            uploadQueue.getAll().filter {
                it.accountId == accountId && it.state in setOf(
                    TelegramCloudUploadJobState.QUEUED,
                    TelegramCloudUploadJobState.UPLOADING
                ) && it.jobId !in recoveredJobs.map { recovered -> recovered.jobId }.toSet()
            }.forEach { job ->
                runCatching { TelegramCloudUploadScheduler.enqueue(appContext, job.jobId) }
                    .onFailure { failure ->
                        if (failure is CancellationException) throw failure
                        uploadQueue.recordEnqueueFailure(
                            job.jobId,
                            failure.message ?: "WorkManager enqueue failed."
                        )
                    }
            }
            val remoteVerifier = passwordManager.exportRemoteVerifier()
            try {
                reconcilePendingCatalogEntries(listOf(account), remoteVerifier, password.copyOf())
            } finally {
                remoteVerifier.fill(0)
            }
        } finally {
            password.fill('\u0000')
        }
    }

    private suspend fun reconcilePendingCatalogEntries(
        accounts: List<CloudAccount>,
        remoteVerifier: ByteArray,
        password: CharArray
    ) {
        val accountById = accounts.filter {
            it.provider == CloudProvider.TELEGRAM && it.enabled &&
                it.connectionState == CloudConnectionState.CONNECTED
        }.associateBy { it.id }
        val pending = uploadQueue.getAll().filter {
            it.state == TelegramCloudUploadJobState.CATALOG_PENDING && it.accountId in accountById
        }
        pending.forEach { job ->
            val leaseOwner = "catalog-sync-" + UUID.randomUUID().toString()
            val pendingJob = uploadQueue.claimCatalogPending(job.jobId, leaseOwner)
                ?: return@forEach
            val leaseHeartbeat = kotlinx.coroutines.CoroutineScope(currentCoroutineContext()).launch {
                while (true) {
                    delay(60_000L)
                    check(uploadQueue.renewLease(
                        pendingJob.jobId, leaseOwner, leaseDurationMillis = 15L * 60L * 1000L
                    ) != null) {
                        "Catalogue publisher lost its lease; the pending record was retained."
                    }
                }
            }
            try {
                val account = accountById[pendingJob.accountId]
                    ?: error("Telegram account for pending catalogue entry is unavailable.")
                require(account.provider == CloudProvider.TELEGRAM && account.enabled &&
                    account.connectionState == CloudConnectionState.CONNECTED
                ) {
                    "Reconnect ${account.displayName} to finish its pending Cloud catalogue sync."
                }
                if (!uploadQueue.verifyPendingCatalogMetadata(pendingJob.jobId, leaseOwner)) {
                    return@forEach
                }
                val metadataPath = pendingJob.catalogMetadataPath
                    ?: error("Encrypted metadata for a pending Telegram upload is missing.")
                val metadata = catalogMetadataStore.read(metadataPath, pendingJob.jobId, password.copyOf())
                val client = TelegramTdLibSessionRegistry.getOrCreate(appContext, account.id)
                client.start(TelegramApiCredentials.fromBuildConfig(), TelegramSessionLocation.forAccount(account.id))
                client.awaitReady()
                val storedVerifier = client.loadOrCreateCloudPasswordVerifier(
                    pendingJob.channelId, remoteVerifier.copyOf()
                )
                try {
                    check(passwordManager.verifyRemoteVerifier(storedVerifier, password.copyOf())) {
                        "The Telegram Cloud password for ${account.displayName} does not match. Pending catalogue data was retained."
                    }
                } finally {
                    storedVerifier.fill(0)
                }
                val messageId = pendingJob.messageId
                    ?: error("Pending Telegram upload has no verified message reference.")
                val remoteFileId = pendingJob.remoteFileId
                    ?: error("Pending Telegram upload has no verified file reference.")
                val remoteSize = pendingJob.remoteSizeBytes
                    ?: error("Pending Telegram upload has no verified size.")
                val uploadedAt = pendingJob.uploadedAtEpochMillis
                    ?: error("Pending Telegram upload timestamp is missing.")
                val entry = TelegramCloudCatalogEntry(
                    // One durable job maps to one deterministic entry. Retry reconciles
                    // that row and cannot revive a tombstoned entry.
                    entryId = UUID.nameUUIDFromBytes(
                        (account.id + ":" + pendingJob.jobId).toByteArray(Charsets.UTF_8)
                    ).toString(),
                    displayName = metadata.displayName,
                    mimeType = metadata.mimeType,
                    folderPath = metadata.folderPath,
                    originalSizeBytes = metadata.originalSizeBytes,
                    encryptedSizeBytes = remoteSize,
                    opaqueFileName = pendingJob.opaqueFileName,
                    messageId = messageId,
                    remoteFileId = remoteFileId,
                    uploadedAtEpochMillis = uploadedAt,
                    contentFingerprint = metadata.contentFingerprint
                )
                check(uploadQueue.renewLease(
                    pendingJob.jobId, leaseOwner, leaseDurationMillis = 15L * 60L * 1000L
                ) != null && uploadQueue.isCatalogPendingLeaseOwned(pendingJob.jobId, leaseOwner)) {
                    "Catalogue publication lost its processing lease; the pending record was retained."
                }
                catalogStore.appendEntry(
                    client, pendingJob.channelId, account.id, entry, password.copyOf(),
                    beforePublish = {
                        uploadQueue.isCatalogPendingLeaseOwned(
                            pendingJob.jobId, leaseOwner
                        )
                    }
                )
                check(uploadQueue.isCatalogPendingLeaseOwned(pendingJob.jobId, leaseOwner)) {
                    "Catalogue publication completed after its lease was lost; retry will reconcile the same entry."
                }
                val staged = File(pendingJob.stagingPath).canonicalFile
                val stagingRoot = File(appContext.filesDir, "telegram_cloud_upload_staging").canonicalFile
                val stagedParent = staged.parentFile
                val validLegacyPath = stagedParent == stagingRoot
                val validJobPath = stagedParent?.parentFile == stagingRoot &&
                    stagedParent.name == "job-${pendingJob.jobId}"
                check((validLegacyPath || validJobPath) && staged.name == pendingJob.opaqueFileName) {
                    "Pending encrypted upload staging path failed validation."
                }
                check(staged.delete() || !staged.exists()) {
                    "Catalogue was synced, but encrypted staging cleanup failed. Retry to finish cleanup."
                }
                if (validJobPath) check(stagedParent?.delete() != false) {
                    "Catalogue was synced, but isolated staging directory cleanup failed. Retry to finish cleanup."
                }
                check(uploadQueue.removeCatalogPending(pendingJob.jobId, leaseOwner)) {
                    "Catalogue entry was published, but its pending queue row could not be finalized."
                }
                catalogMetadataStore.delete(metadataPath, pendingJob.jobId)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                uploadQueue.recordCatalogPendingFailure(
                    pendingJob.jobId,
                    leaseOwner,
                    failure.message ?: "Catalogue recovery failed."
                )
            } finally {
                leaseHeartbeat.cancel()
                uploadQueue.release(pendingJob.jobId, leaseOwner)
            }
        }
    }
}


private class CountingInputStream(
    input: InputStream,
    private val digest: MessageDigest
) : FilterInputStream(input) {
    var bytesRead: Long = 0L
        private set

    override fun read(): Int {
        val value = super.read()
        if (value >= 0) {
            bytesRead += 1L
            digest.update(value.toByte())
        }
        return value
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val count = super.read(buffer, offset, length)
        if (count > 0) {
            bytesRead += count.toLong()
            digest.update(buffer, offset, count)
        }
        return count
    }

    fun sha256Hex(): String = digest.digest().joinToString("") { "%02x".format(it) }
}

internal fun newTelegramCloudOpaqueFileName(): String =
    UUID.randomUUID().toString().replace("-", "") + ".hsv"

/**
 * Legacy lookup only: this reproduces names used by older app versions so an
 * already-uploaded file remains protected from duplicate uploads. It is never
 * used to name a new remote document.
 */
internal fun legacyCloudFingerprintFileName(
    contentSha256: String,
    password: CharArray
): String {
    require(contentSha256.matches(Regex("^[a-f0-9]{64}$")))
    val passwordBytes = password.concatToString().toByteArray(Charsets.UTF_8)
    try {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(passwordBytes)
        digest.update(0.toByte())
        digest.update(contentSha256.toByteArray(Charsets.US_ASCII))
        return digest.digest().joinToString("") { "%02x".format(it) } + ".hsv"
    } finally {
        passwordBytes.fill(0)
    }
}

private fun safeCatalogDisplayName(value: String): String {
    val cleaned = value
        .replace('/', '_')
        .replace('\\', '_')
        .filterNot { it.code < 0x20 || it.code == 0x7f }
        .trim()
        .take(255)
    return cleaned.ifBlank { "Selected file" }
}

private fun safeCatalogMimeType(value: String?): String {
    val cleaned = value?.trim()?.take(255)
    return cleaned?.takeIf {
        it.isNotBlank() && it.none { character -> character.code < 0x20 || character.code == 0x7f }
    } ?: "application/octet-stream"
}
