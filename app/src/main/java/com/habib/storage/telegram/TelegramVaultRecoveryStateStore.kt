package com.habib.storage.telegram

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.io.FileOutputStream
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import org.json.JSONArray
import org.json.JSONObject

/**
 * Keeps the one-time discovery marker and pending Telegram message locators encrypted
 * with an Android Keystore key. Channel names, chat IDs and message IDs are never
 * written as plaintext app preferences or backup data.
 */
data class TelegramVaultRecoveryState(
    val searchComplete: Boolean = false,
    val candidates: List<TelegramVaultChannelCandidate> = emptyList()
)

class TelegramVaultRecoveryStateStore internal constructor(
    context: Context,
    private val keyProvider: TelegramVaultRecoveryKeyProvider
) {
    constructor(context: Context) : this(context.applicationContext, AndroidKeystoreTelegramVaultRecoveryKeyProvider())

    private val directory = File(context.applicationContext.noBackupFilesDir, DIRECTORY_NAME)

    @Synchronized
    fun load(accountId: String): TelegramVaultRecoveryState {
        validateAccountId(accountId)
        val source = fileFor(accountId)
        if (!source.isFile) return TelegramVaultRecoveryState()
        val record = source.readBytes()
        require(record.size > IV_LENGTH + 1 && record[0] == RECORD_VERSION) {
            "Encrypted Telegram recovery state is invalid."
        }
        val iv = record.copyOfRange(1, 1 + IV_LENGTH)
        val encrypted = record.copyOfRange(1 + IV_LENGTH, record.size)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, keyProvider.getOrCreateKey(), GCMParameterSpec(TAG_LENGTH_BITS, iv))
        cipher.updateAAD(accountId.toByteArray(Charsets.UTF_8))
        val plaintext = cipher.doFinal(encrypted)
        return try {
            val root = JSONObject(String(plaintext, Charsets.UTF_8))
            val candidatesJson = root.optJSONArray("candidates") ?: JSONArray()
            val candidates = buildList {
                for (index in 0 until candidatesJson.length()) {
                    val item = candidatesJson.getJSONObject(index)
                    add(
                        TelegramVaultChannelCandidate(
                            chatId = item.getLong("chatId"),
                            title = item.optString("title", "Private Telegram Vault backup"),
                            manifestMessageId = item.getLong("messageId"),
                            encryptedManifestSizeBytes = item.getLong("size"),
                            manifestDateEpochSeconds = item.optLong("manifestDateEpochSeconds", 0L)
                        )
                    )
                }
            }
            TelegramVaultRecoveryState(root.optBoolean("searchComplete", false), candidates)
        } finally {
            plaintext.fill(0)
        }
    }

    @Synchronized
    fun save(accountId: String, state: TelegramVaultRecoveryState) {
        validateAccountId(accountId)
        check(directory.exists() || directory.mkdirs()) { "Could not create Telegram recovery state storage." }
        val plaintext = JSONObject().apply {
            put("searchComplete", state.searchComplete)
            put("candidates", JSONArray().apply {
                state.candidates.forEach { candidate ->
                    put(
                        JSONObject()
                            .put("chatId", candidate.chatId)
                            .put("title", candidate.title)
                            .put("messageId", candidate.manifestMessageId)
                            .put("size", candidate.encryptedManifestSizeBytes)
                            .put("manifestDateEpochSeconds", candidate.manifestDateEpochSeconds)
                    )
                }
            })
        }.toString().toByteArray(Charsets.UTF_8)
        try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, keyProvider.getOrCreateKey())
            cipher.updateAAD(accountId.toByteArray(Charsets.UTF_8))
            val record = byteArrayOf(RECORD_VERSION) + cipher.iv + cipher.doFinal(plaintext)
            val destination = fileFor(accountId)
            val temporary = File(directory, "${destination.name}.tmp")
            try {
                FileOutputStream(temporary).use { output ->
                    output.write(record)
                    output.fd.sync()
                }
                check(temporary.renameTo(destination)) { "Could not safely save encrypted Telegram recovery state." }
            } finally {
                if (temporary.exists()) temporary.delete()
                record.fill(0)
            }
        } finally {
            plaintext.fill(0)
        }
    }

    @Synchronized
    fun delete(accountId: String): Boolean {
        validateAccountId(accountId)
        val file = fileFor(accountId).canonicalFile
        require(file.parentFile == directory.canonicalFile) {
            "Telegram recovery state path escaped its private directory."
        }
        return !file.exists() || file.delete()
    }

    private fun fileFor(accountId: String): File = File(directory, "$accountId.state")

    private fun validateAccountId(accountId: String) {
        require(accountId.matches(Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$"))) {
            "Telegram recovery state requires a valid account ID."
        }
    }

    private companion object {
        const val DIRECTORY_NAME = "telegram_vault_recovery_v1"
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val KEY_ALIAS = "habib_storage_telegram_recovery_aes_v1"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val RECORD_VERSION: Byte = 1
        const val IV_LENGTH = 12
        const val TAG_LENGTH_BITS = 128
    }
}

internal fun interface TelegramVaultRecoveryKeyProvider {
    fun getOrCreateKey(): SecretKey
}

private class AndroidKeystoreTelegramVaultRecoveryKeyProvider : TelegramVaultRecoveryKeyProvider {
    override fun getOrCreateKey(): SecretKey {
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (keyStore.getKey("habib_storage_telegram_recovery_aes_v1", null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(
                "habib_storage_telegram_recovery_aes_v1",
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setRandomizedEncryptionRequired(true)
                .build()
        )
        return generator.generateKey()
    }
}
