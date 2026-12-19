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

        val failures = mutableListOf<String>()
        val existing = clients[accountId]
        if (existing != null || accountDirectory.exists()) {
            val client = existing ?: getOrCreate(app, accountId)
            if (existing == null) {
                runCatching {
                    client.start(
                        TelegramApiCredentials.fromBuildConfig(),
                        TelegramSessionLocation.forAccount(accountId)
                    )
                }.onFailure { failures += "Could not initialize Telegram session for logout: ${it.message}" }
            }
            val logout = runCatching { client.logOutAndClose() }
            if (logout.isFailure) {
                // Remote logout can fail offline. Still close TDLib and remove local secrets.
                runCatching { client.closeAndWait() }
                    .onFailure { failures += "TDLib shutdown: ${it.message ?: it.javaClass.simpleName}" }
            }
            clients.remove(accountId, client)
        }

        runCatching {
            if (accountDirectory.exists()) {
                check(accountDirectory.deleteRecursively()) {
                    "Could not remove the Telegram session and downloaded files for this account."
                }
            }
        }.onFailure { failures += "Telegram local files: ${it.message ?: it.javaClass.simpleName}" }

        runCatching {
            check(AndroidKeystoreTelegramDatabaseKeyProvider(app).removeKey(accountId)) {
                "Could not remove the Telegram database encryption key for this account."
            }
        }.onFailure { failures += "Telegram encryption key: ${it.message ?: it.javaClass.simpleName}" }

        if (failures.isNotEmpty()) {
            throw IllegalStateException("Local Telegram session cleanup failed: ${failures.joinToString("; ")}")
        }
    }

    fun activeAccountIds(): Set<String> = clients.keys.toSet()
}
