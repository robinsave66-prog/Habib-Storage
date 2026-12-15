package com.habib.storage.cloud

import android.content.Context
import android.net.Uri
import com.habib.storage.telegram.TelegramApiCredentials
import com.habib.storage.telegram.TelegramSessionLocation
import com.habib.storage.telegram.TelegramTdLibSessionRegistry
import com.habib.storage.vault.VaultFileCrypto
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Keeps ordinary device-file uploads separate from the Private Vault channel and
 * recovery manifest. Only an encrypted temporary copy is sent to Telegram.
 */
class TelegramCloudUploadChannelRepository(context: Context) {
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
    fun saveChannelId(accountId: String, channelId: Long) {
        require(accountId.isNotBlank() && channelId != 0L)
        check(preferences.edit().putString(key(accountId), channelId.toString()).commit()) {
            "Could not save the Telegram Cloud Uploads channel reference."
        }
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
 * Uploads arbitrary SAF-selected files as encrypted copies to the user's own
 * Telegram account(s). The original content URI is opened read-only and is never
 * renamed, moved, deleted, or modified.
 *
 * These uploads intentionally use a separate private channel and are not added
 * to the Private Vault catalogue or its recovery manifest in this stage.
 */
class TelegramCloudFileUploadService(context: Context) {
    private val appContext = context.applicationContext
    private val accountRepository = SharedPreferencesCloudAccountRepository(appContext)
    private val channels = TelegramCloudUploadChannelRepository(appContext)
    private val crypto = VaultFileCrypto()

    suspend fun upload(
        sourceUri: Uri,
        selectedAccountIds: Set<String>,
        password: CharArray,
        onProgress: (String) -> Unit = {}
    ): List<TelegramCloudUploadResult> = withContext(Dispatchers.IO) {
        try {
            require(password.size in 6..128) {
                "Enter the Original Vault password (at least 6 characters)."
            }
            require(selectedAccountIds.isNotEmpty()) { "Select at least one Telegram account." }

            // Authenticate against the existing Original Vault before encrypting.
            // This rejects arbitrary passwords and Fake Vault credentials.
            val vaultFactory = AndroidVaultImportServiceFactory(appContext)
            check(vaultFactory.hasVault()) { "Set up the Original Private Vault before using encrypted Cloud Upload." }
            val verifiedCatalog = vaultFactory.verifyOriginalVaultPassword(password.copyOf())
            check(verifiedCatalog.uploadsAllowed) {
                "Cloud Upload requires the Original Vault password. Fake Vault uploads are disabled."
            }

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

            val encryptedCopy = File.createTempFile("habib-cloud-encrypted-", ".tmp", appContext.cacheDir)
            try {
                onProgress("Encrypting a temporary copy on this device…")
                val input = appContext.contentResolver.openInputStream(sourceUri)
                    ?: error("Android could not open the selected source file.")
                input.use { source ->
                    val encryptionPassphrase = password.copyOf()
                    try {
                        FileOutputStream(encryptedCopy).use { output ->
                            crypto.encrypt(source, output, encryptionPassphrase)
                            output.fd.sync()
                        }
                    } finally {
                        encryptionPassphrase.fill('\u0000')
                    }
                }
                check(encryptedCopy.isFile && encryptedCopy.length() > 0L) {
                    "The encrypted temporary copy could not be created."
                }

                destinations.map { account ->
                    try {
                        onProgress("Preparing ${account.displayName}…")
                        val client = TelegramTdLibSessionRegistry.getOrCreate(appContext, account.id)
                        client.start(
                            TelegramApiCredentials.fromBuildConfig(),
                            TelegramSessionLocation.forAccount(account.id)
                        )
                        client.awaitReady()

                        val channelId = channels.getChannelId(account.id) ?: client
                            .createPrivateVaultChannel(
                                title = "Habib Storage Cloud Uploads",
                                description = "Encrypted device-file copies uploaded by Habib Storage. Original files remain on the device."
                            )
                            .also { channels.saveChannelId(account.id, it) }

                        onProgress("Uploading encrypted copy to ${account.displayName}…")
                        // TDLib renames and deletes the file handed to it after upload.
                        // Give each destination its own disposable copy so mirrored
                        // uploads can reuse the same encrypted staging object safely.
                        val destinationCopy = File.createTempFile(
                            "habib-cloud-destination-",
                            ".tmp",
                            appContext.cacheDir
                        )
                        val remote = try {
                            java.io.FileInputStream(encryptedCopy).use { source ->
                                FileOutputStream(destinationCopy).use { output ->
                                    source.copyTo(output)
                                    output.fd.sync()
                                }
                            }
                            check(destinationCopy.length() == encryptedCopy.length()) {
                                "The encrypted destination copy is incomplete."
                            }
                            val opaqueName = UUID.randomUUID().toString().replace("-", "") + ".hsv"
                            client.uploadEncryptedDocument(channelId, destinationCopy, opaqueName)
                        } finally {
                            destinationCopy.delete()
                        }
                        check(remote.chatId == channelId && remote.sizeBytes == encryptedCopy.length()) {
                            "Telegram upload verification did not match the encrypted source."
                        }
                        check(remote.remoteFileId.isNotBlank() && remote.messageId > 0L) {
                            "Telegram did not return a verified remote file reference."
                        }
                        TelegramCloudUploadResult(
                            accountId = account.id,
                            accountName = account.displayName,
                            success = true,
                            message = "Encrypted copy uploaded and verified."
                        )
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        TelegramCloudUploadResult(
                            accountId = account.id,
                            accountName = account.displayName,
                            success = false,
                            message = error.message ?: "Upload failed."
                        )
                    }
                }
            } finally {
                encryptedCopy.delete()
            }
        } finally {
            password.fill('\u0000')
        }
    }
}
