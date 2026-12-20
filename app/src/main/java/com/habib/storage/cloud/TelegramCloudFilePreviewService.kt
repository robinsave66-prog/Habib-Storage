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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Downloads and decrypts one authenticated ordinary Telegram Cloud entry for in-app preview.
 * Plaintext is written only to app-private cache and must be deleted by the caller on dismissal.
 * No Private Vault, Fake Vault, MediaStore, or external-storage path is used.
 */
internal fun ensureTelegramCloudPreviewDirectory(directory: File) {
    check(directory.mkdirs() || directory.isDirectory) {
        "Could not create private temporary storage for Telegram Cloud preview."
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

    /**
     * The supplied Cloud password is consumed and wiped. The returned plaintext file is
     * caller-owned, resides under cacheDir, and must be deleted when preview ends.
     */
    suspend fun downloadForPreview(
        accountId: String,
        entry: TelegramCloudCatalogEntry,
        password: CharArray,
        allowLargeFiles: Boolean = false,
        onProgress: suspend (downloadedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> }
    ): File = withContext(Dispatchers.IO) {
        var encryptedFile: File? = null
        var plaintextFile: File? = null
        try {
            require(accountId.isNotBlank()) { "Select a Telegram account." }
            require(entry.originalSizeBytes > 0L && (allowLargeFiles || entry.originalSizeBytes <= MAX_PREVIEW_BYTES)) {
                "This file is too large for secure in-app preview. Use Save to Phone instead."
            }
            val account = accounts.getAccounts().singleOrNull { it.id == accountId }
                ?: error("The selected Telegram account is no longer available.")
            require(account.provider == CloudProvider.TELEGRAM &&
                account.enabled && account.connectionState == CloudConnectionState.CONNECTED) {
                "Connect and enable this Telegram account before previewing Cloud files."
            }

            val client = TelegramTdLibSessionRegistry.getOrCreate(appContext, account.id)
            client.start(
                TelegramApiCredentials.fromBuildConfig(),
                TelegramSessionLocation.forAccount(account.id)
            )
            client.awaitReady()

            ensureTelegramCloudPreviewDirectory(stagingDirectory)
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

            val channelId = matching.single().chatId
            runCatching { channelCache.save(account.id, channelId, password.copyOf()) }
            val latest = catalogStore.loadSnapshot(client, channelId, account.id, password.copyOf())
                ?: error("The Telegram Cloud catalogue is empty.")
            val authenticatedEntry = latest.entries.singleOrNull { it.entryId == entry.entryId }
                ?: error("This file is no longer present in the latest Cloud catalogue. Refresh and try again.")
            check(authenticatedEntry == entry) {
                "This Cloud file changed after the gallery was loaded. Refresh before previewing it."
            }

            encryptedFile = File(stagingDirectory, "encrypted-" + UUID.randomUUID() + ".tmp")
            val downloaded = client.downloadVerifiedCloudDocument(
                channelId = channelId,
                messageId = authenticatedEntry.messageId,
                expectedOpaqueFileName = authenticatedEntry.opaqueFileName,
                expectedRemoteFileId = authenticatedEntry.remoteFileId,
                expectedEncryptedSizeBytes = authenticatedEntry.encryptedSizeBytes,
                destination = encryptedFile!!,
                onProgress = onProgress,
                cancelRemoteDownloadOnCancellation = true
            )
            check(downloaded == authenticatedEntry.encryptedSizeBytes &&
                encryptedFile!!.length() == authenticatedEntry.encryptedSizeBytes) {
                "Downloaded Telegram Cloud file failed its encrypted size check."
            }

            ensureTelegramCloudPreviewDirectory(previewDirectory)
            val safeExtension = authenticatedEntry.displayName.substringAfterLast('.', "")
                .lowercase()
                .takeIf { it.matches(Regex("^[a-z0-9]{1,12}$")) }
                ?.let { ".$it" }.orEmpty()
            plaintextFile = File(previewDirectory, "preview-" + UUID.randomUUID() + safeExtension)
            FileOutputStream(plaintextFile!!).use { raw ->
                val bounded = BoundedOutputStream(raw, authenticatedEntry.originalSizeBytes)
                encryptedFile!!.inputStream().use { input ->
                    crypto.decrypt(input, bounded, password.copyOf())
                }
                raw.fd.sync()
                check(bounded.bytesWritten == authenticatedEntry.originalSizeBytes) {
                    "Decrypted Telegram Cloud file size does not match its authenticated catalogue entry."
                }
            }
            check(plaintextFile!!.isFile && plaintextFile!!.length() == authenticatedEntry.originalSizeBytes) {
                "Decrypted Telegram Cloud preview failed its final size verification."
            }
            plaintextFile!!
        } catch (failure: Exception) {
            plaintextFile?.delete()
            throw failure
        } finally {
            encryptedFile?.delete()
            password.fill('\u0000')
        }
    }

    /** Wipes cached preview plaintext when the gallery/session is closed. */
    fun clearPreviewCache() {
        previewDirectory.listFiles()?.forEach { file ->
            if (file.isFile) file.delete()
        }
        stagingDirectory.listFiles()?.filter { it.name.startsWith("verifier-") || it.name.startsWith("encrypted-") }
            ?.forEach { it.delete() }
    }

    private val stagingDirectory: File
        get() = File(appContext.cacheDir, "telegram_cloud_file_preview")

    private val previewDirectory: File
        get() = File(appContext.cacheDir, "telegram_cloud_previews")

    private class BoundedOutputStream(
        output: OutputStream,
        private val maximumBytes: Long
    ) : FilterOutputStream(output) {
        var bytesWritten: Long = 0L
            private set

        override fun write(value: Int) {
            check(bytesWritten < maximumBytes) { "Decrypted Cloud file exceeded its authenticated size limit." }
            out.write(value)
            bytesWritten++
        }

        override fun write(buffer: ByteArray, offset: Int, length: Int) {
            require(offset >= 0 && length >= 0 && offset + length <= buffer.size)
            check(length.toLong() <= maximumBytes - bytesWritten) {
                "Decrypted Cloud file exceeded its authenticated size limit."
            }
            out.write(buffer, offset, length)
            bytesWritten += length
        }
    }

    private companion object {
        const val MAX_PREVIEW_BYTES = 512L * 1024L * 1024L
    }
}
