package com.habib.storage.telegram

import android.content.Context
import com.habib.storage.cloud.TelegramAccountDeletionGate
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Keeps authenticated TDLib sessions alive while the user navigates between app
 * screens. Explicit logout/removal closes TDLib before its encrypted files are deleted.
 */
object TelegramTdLibSessionRegistry {
    private val clients = ConcurrentHashMap<String, TdLibTelegramPersonalAccountClient>()

    fun getOrCreate(context: Context, accountId: String): TdLibTelegramPersonalAccountClient {
        require(accountId.isNotBlank())
        return synchronized(clients) {
            check(!TelegramAccountDeletionGate.isDeleting(context, accountId)) {
                "This Telegram account is being deleted. Background work is paused until deletion is completed or retried."
            }
            clients[accountId] ?: TdLibTelegramPersonalAccountClient(
                context.applicationContext,
                AndroidKeystoreTelegramDatabaseKeyProvider(context.applicationContext)
            ).also { clients[accountId] = it }
        }
    }

    /** Atomically closes the door to new clients before deletion starts draining work. */
    fun beginAccountDeletion(context: Context, accountId: String) {
        synchronized(clients) {
            TelegramAccountDeletionGate.begin(context, accountId)
        }
    }

    fun get(accountId: String): TdLibTelegramPersonalAccountClient? = clients[accountId]

    fun closeAccount(accountId: String) {
        clients.remove(accountId)?.close()
    }

    /** Revoke this device's Telegram authorization, then remove only this account's local session. */
    suspend fun clearAccountSession(context: Context, accountId: String) {
        AndroidKeystoreTelegramDatabaseKeyProvider.validateAccountId(accountId)
        val app = context.applicationContext
        val telegramRoot = File(app.filesDir, "telegram").canonicalFile
        val accountDirectory = File(telegramRoot, accountId).canonicalFile
        require(accountDirectory.parentFile == telegramRoot) {
            "Telegram account directory escaped app-private storage."
        }

        // Never create a new TDLib client during deletion. If this process owns a
        // live client, close it and wait for AuthorizationStateClosed before touching
        // its database, downloaded files, or Keystore key.
        val registeredClient = clients[accountId]
        // Preserve the existing behavior of revoking Telegram authorization even
        // when this process has not opened the account yet. This temporary client is
        // deliberately not registered, so the deletion barrier cannot be bypassed.
        val client = registeredClient ?: if (accountDirectory.exists()) {
            TdLibTelegramPersonalAccountClient(
                app,
                AndroidKeystoreTelegramDatabaseKeyProvider(app)
            ).also { temporary ->
                runCatching {
                    temporary.start(
                        TelegramApiCredentials.fromBuildConfig(),
                        TelegramSessionLocation.forAccount(accountId)
                    )
                }
            }
        } else null

        if (client != null) {
            val logoutFailure = runCatching { client.logOutAndClose() }.exceptionOrNull()
            if (logoutFailure != null) {
                try {
                    client.closeAndWait()
                } catch (closeFailure: Exception) {
                    // Keep any registered client and preserve every local secret/file.
                    throw IllegalStateException(
                        "TDLib could not be confirmed closed; account data was preserved for a safe retry.",
                        closeFailure
                    )
                }
            }
            if (registeredClient != null) clients.remove(accountId, registeredClient)
        }

        if (accountDirectory.exists()) {
            check(accountDirectory.deleteRecursively()) {
                "Could not remove the Telegram session and downloaded files for this account."
            }
        }
        check(AndroidKeystoreTelegramDatabaseKeyProvider(app).removeKey(accountId)) {
            "Could not remove the Telegram database encryption key for this account."
        }
    }

    fun activeAccountIds(): Set<String> = clients.keys.toSet()
}
