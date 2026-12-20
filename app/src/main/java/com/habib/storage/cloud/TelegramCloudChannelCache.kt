package com.habib.storage.cloud

import android.content.Context
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.UUID

/**
 * Stores only the last password-verified Telegram Cloud channel ID.
 * The ID is encrypted with the Cloud password and never persisted as plaintext.
 * A missing cache is a normal discovery case. A present but corrupt/unreadable
 * cache fails closed so it cannot silently trigger creation of a replacement channel.
 */
internal class TelegramCloudChannelCache(context: Context) {
    private class WipingByteArrayOutputStream : ByteArrayOutputStream() {
        fun wipe() { buf.fill(0); reset() }
    }
    private val root = File(context.applicationContext.noBackupFilesDir, "telegram_cloud_channel_cache")
    private val crypto = TelegramCloudFileCrypto()

    fun load(accountId: String, password: CharArray): Long? {
        val file = fileFor(accountId)
        if (!file.isFile) {
            password.fill('\u0000')
            return null
        }
        val plaintext = WipingByteArrayOutputStream()
        return try {
            file.inputStream().use { input -> crypto.decrypt(input, plaintext, password) }
            val channelId = plaintext.toString(Charsets.UTF_8.name()).toLongOrNull()
            check(channelId != null && channelId != 0L) {
                "The saved Telegram Cloud channel reference is invalid."
            }
            channelId
        } catch (failure: Exception) {
            password.fill('\u0000')
            throw IllegalStateException(
                "The saved Telegram Cloud channel reference could not be verified. It was retained; no replacement channel will be created.",
                failure
            )
        } finally {
            plaintext.wipe()
        }
    }

    fun save(accountId: String, channelId: Long, password: CharArray) {
        require(channelId != 0L)
        check(root.mkdirs() || root.isDirectory) {
            "Could not create private Telegram Cloud channel cache storage."
        }
        val destination = fileFor(accountId)
        val temporary = File(root, destination.name + ".tmp")
        val bytes = channelId.toString().toByteArray(Charsets.UTF_8)
        try {
            FileOutputStream(temporary).use { output ->
                crypto.encrypt(ByteArrayInputStream(bytes), output, password)
                output.fd.sync()
            }
            check(temporary.renameTo(destination)) {
                "Could not safely save the encrypted Telegram Cloud channel reference."
            }
        } finally {
            bytes.fill(0)
            if (temporary.exists()) temporary.delete()
        }
    }

    /**
     * Clears a saved channel reference when fresh TDLib discovery no longer returns it.
     */
    fun invalidateIfMissing(
        accountId: String,
        cachedChannelId: Long?,
        discoveredChannelIds: Collection<Long>
    ): Boolean {
        if (!shouldInvalidateCachedCloudChannel(cachedChannelId, discoveredChannelIds)) return false
        return remove(accountId)
    }
    fun remove(accountId: String): Boolean {
        val destination = fileFor(accountId)
        val temporary = File(root, destination.name + ".tmp")
        val destinationRemoved = !destination.exists() || destination.delete()
        val temporaryRemoved = !temporary.exists() || temporary.delete()
        return destinationRemoved && temporaryRemoved
    }

    private fun fileFor(accountId: String): File {
        require(runCatching { UUID.fromString(accountId) }.isSuccess) {
            "Telegram Cloud channel cache requires a valid account ID."
        }
        return File(root, "$accountId.channel")
    }
}

/** Shared stale-reference policy for Cloud Gallery and Cloud Upload. */
internal fun shouldInvalidateCachedCloudChannel(
    cachedChannelId: Long?,
    discoveredChannelIds: Collection<Long>
): Boolean = cachedChannelId != null && cachedChannelId !in discoveredChannelIds


/**
 * Creating a channel is allowed only after a complete scan found no candidate and
 * there is no saved channel reference that might merely be temporarily unavailable.
 */
internal fun shouldCreateNewTelegramCloudChannel(
    hasSavedChannelReference: Boolean,
    discoveredCandidateCount: Int,
    discoveryCompleted: Boolean
): Boolean = discoveryCompleted && !hasSavedChannelReference && discoveredCandidateCount == 0
