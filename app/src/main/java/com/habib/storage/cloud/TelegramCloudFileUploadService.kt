package com.habib.storage.cloud

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.habib.storage.vault.VaultCatalogFile
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

data class TelegramCloudUploadResult(
    val accountId: String,
    val accountName: String,
    val success: Boolean,
    val message: String
)

/**
 * Imports selected device files into the Original Private Vault first, then
 * uploads their encrypted staged objects through the same destination and
 * manifest pipeline used by files added directly inside the Vault.
 *
 * The source URI is read-only. The local encrypted Vault object is retained
 * after upload, and the encrypted catalogue entry is eligible for recovery.
 */
class TelegramCloudFileUploadService(context: Context) {
    private val appContext = context.applicationContext
    private val accountRepository = SharedPreferencesCloudAccountRepository(appContext)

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

            val vaultFactory = AndroidVaultImportServiceFactory(appContext)
            check(vaultFactory.hasVault()) {
                "Set up the Original Private Vault before using encrypted Cloud Upload."
            }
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

            currentCoroutineContext().ensureActive()
            val resolver = appContext.contentResolver
            val mimeType = resolver.getType(sourceUri)
            val displayName = resolver.query(
                sourceUri,
                arrayOf(OpenableColumns.DISPLAY_NAME),
                null,
                null,
                null
            )?.use { cursor ->
                val column = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (cursor.moveToFirst() && column >= 0) cursor.getString(column) else null
            }?.takeIf(String::isNotBlank) ?: "Imported file"
            val targetFolder = folderForMimeType(mimeType)

            onProgress("Adding $displayName to Private Vault…")
            val source = resolver.openInputStream(sourceUri)
                ?: error("Android could not open the selected source file.")
            val importedFile: VaultCatalogFile = vaultFactory.create().import(
                source = source,
                displayName = displayName,
                mimeType = mimeType,
                vaultPassphrase = password.copyOf(),
                folder = targetFolder
            )

            // The file is now safely present in the encrypted local Vault catalogue.
            // If upload fails or is cancelled, the local encrypted copy remains.
            currentCoroutineContext().ensureActive()
            onProgress("Uploading the Vault-encrypted file to selected Telegram drives…")
            val uploadResult = vaultFactory.uploadFileToTelegram(
                fileId = importedFile.fileId,
                vaultPassphrase = password.copyOf(),
                destinationAccountIds = selectedAccountIds
            )

            destinations.map { account ->
                when {
                    account.id in uploadResult.verifiedDestinationIds -> TelegramCloudUploadResult(
                        accountId = account.id,
                        accountName = account.displayName,
                        success = true,
                        message = "Added to Private Vault and encrypted copy uploaded and verified."
                    )
                    account.id in uploadResult.failedDestinationIds -> TelegramCloudUploadResult(
                        accountId = account.id,
                        accountName = account.displayName,
                        success = false,
                        message = "File is safely stored in Private Vault on this device, but the Telegram upload failed."
                    )
                    else -> TelegramCloudUploadResult(
                        accountId = account.id,
                        accountName = account.displayName,
                        success = false,
                        message = "File is safely stored in Private Vault on this device, but this destination was not completed."
                    )
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } finally {
            password.fill('\u0000')
        }
    }

    private fun folderForMimeType(mimeType: String?): String {
        val mime = mimeType?.lowercase(Locale.ROOT).orEmpty()
        return when {
            mime.startsWith("image/") -> "Pictures"
            mime.startsWith("video/") -> "Videos"
            mime.startsWith("audio/") -> "Audio"
            else -> "Files"
        }
    }
}
