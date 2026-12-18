package com.habib.storage.telegram

import android.content.Context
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
        clients[accountId]?.let { return it }
        return synchronized(clients) {
            clients[accountId] ?: TdLibTelegramPersonalAccountClient(
                context.applicationContext,
                AndroidKeystoreTelegramDatabaseKeyProvider(context.applicationContext)
            ).also { clients[accountId] = it }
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

        val existing = clients[accountId]
        if (existing != null || accountDirectory.exists()) {
            val client = existing ?: getOrCreate(app, accountId)
            if (existing == null) {
                client.start(
                    TelegramApiCredentials.fromBuildConfig(),
                    TelegramSessionLocation.forAccount(accountId)
                )
            }
            client.logOutAndClose()
            clients.remove(accountId, client)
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
