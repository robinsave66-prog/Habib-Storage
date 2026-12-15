package com.habib.storage.telegram

import android.content.Context
import java.util.concurrent.ConcurrentHashMap

/**
 * Keeps authenticated TDLib sessions alive while the user navigates between app
 * screens. Closing a screen is not a Telegram disconnect; explicit logout or
 * account removal must call closeAccount().
 *
 * TDLib itself persists the encrypted session database, so after process death a
 * fresh client can reopen the same per-account database through getOrCreate().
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

    fun get(accountId: String): TdLibTelegramPersonalAccountClient? =
        clients[accountId]

    fun closeAccount(accountId: String) {
        clients.remove(accountId)?.close()
    }

    fun activeAccountIds(): Set<String> = clients.keys.toSet()
}
