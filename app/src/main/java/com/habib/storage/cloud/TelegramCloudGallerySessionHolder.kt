package com.habib.storage.cloud

import android.content.Context
import android.graphics.Bitmap
import java.util.LinkedHashMap
import kotlinx.coroutines.CancellationException

/** Process-local Cloud Gallery state retained for the unlocked Private Vault session. */
internal object TelegramCloudGallerySessionHolder {
    private var service: TelegramCloudFilePreviewService? = null
    private val catalogues = LinkedHashMap<String, TelegramCloudAccountCatalog>()
    private var passwordAccountId: String? = null
    private var passwordGeneration: Int? = null
    private var sessionPassword: CharArray? = null

    /** Keeps only an in-memory copy scoped to one account and lock generation. */
    @Synchronized
    fun rememberPassword(accountId: String, generation: Int, password: CharArray, verificationSucceeded: Boolean) {
        if (!verificationSucceeded) {
            password.fill(Char.MIN_VALUE)
            return
        }
        require(accountId.isNotBlank())
        clearPasswordLocked()
        passwordAccountId = accountId
        passwordGeneration = generation
        sessionPassword = password.copyOf()
    }

    @Synchronized
    fun passwordCopy(accountId: String, generation: Int): CharArray? {
        if (passwordAccountId != accountId || passwordGeneration != generation) return null
        return sessionPassword?.copyOf()
    }

    @Synchronized
    fun hasPassword(accountId: String, generation: Int): Boolean =
        passwordAccountId == accountId && passwordGeneration == generation && sessionPassword != null

    @Synchronized
    fun authenticatedGeneration(accountId: String): Int? {
        if (passwordAccountId != accountId || sessionPassword == null) return null
        val generation = passwordGeneration ?: return null
        return generation.takeIf { service?.isSessionAuthenticated(accountId, it) == true }
    }

    @Synchronized
    fun captureSessionEpoch(context: Context): Long =
        previewService(context).captureAuthenticatedSessionEpoch()

    suspend fun seedUploadedPreview(
        catalog: TelegramCloudAccountCatalog,
        generation: Int,
        entry: TelegramCloudCatalogEntry,
        encryptedSource: java.io.File,
        password: CharArray,
        expectedSessionEpoch: Long
    ): Boolean {
        try {
            val current = synchronized(this) {
                val activeService = service ?: return false
                if (activeService.captureAuthenticatedSessionEpoch() != expectedSessionEpoch) return false
                if (passwordAccountId != catalog.accountId || passwordGeneration != generation ||
                    sessionPassword?.contentEquals(password) != true ||
                    catalogues[catalog.accountId]?.channelId != catalog.channelId ||
                    catalog.snapshot?.entries?.singleOrNull { it.entryId == entry.entryId } != entry
                ) return false
                if (!activeService.isSessionAuthenticated(catalog.accountId, generation)) return false
                if (!activeService.establishAuthenticatedSession(catalog, generation, expectedSessionEpoch)) return false
                catalogues[catalog.accountId] = catalog
                activeService
            }
            return current.seedUploadedPreview(
                catalog.accountId, entry, generation, encryptedSource, password,
                expectedSessionEpoch = expectedSessionEpoch
            ) {
                val passwordStillMatches = synchronized(this) {
                    passwordAccountId == catalog.accountId &&
                        passwordGeneration == generation &&
                        sessionPassword?.contentEquals(password) == true &&
                        catalogues[catalog.accountId]?.channelId == catalog.channelId
                }
                if (activeService.captureAuthenticatedSessionEpoch() != expectedSessionEpoch ||
                    !passwordStillMatches
                ) throw CancellationException(
                    "The authenticated Gallery password or account changed during upload preview seeding."
                )
            }
        } finally {
            password.fill(Char.MIN_VALUE)
        }
    }

    @Synchronized
    fun invalidateAuthenticatedSession(accountId: String) {
        service?.invalidateAuthenticatedSession(accountId)
        catalogues.remove(accountId)
        clearPasswordLocked()
    }

    @Synchronized
    fun clearPassword(accountId: String? = null) {
        if (accountId == null || passwordAccountId == accountId) clearPasswordLocked()
    }

    private fun clearPasswordLocked() {
        sessionPassword?.fill(Char.MIN_VALUE)
        sessionPassword = null
        passwordAccountId = null
        passwordGeneration = null
    }
    private class BitmapMemoryLruCache(private val maxBytes: Long) {
        private val values = LinkedHashMap<String, Bitmap>(16, 0.75f, true)
        private var currentBytes = 0L

        @Synchronized
        fun get(key: String): Bitmap? = values[key]

        @Synchronized
        fun put(key: String, bitmap: Bitmap) {
            val size = bitmap.allocationByteCount.toLong().coerceAtLeast(1L)
            values.remove(key)?.let { currentBytes -= it.allocationByteCount.toLong().coerceAtLeast(1L) }
            if (size > maxBytes) return
            values[key] = bitmap
            currentBytes += size
            val iterator = values.entries.iterator()
            while (currentBytes > maxBytes && iterator.hasNext()) {
                val eldest = iterator.next()
                currentBytes -= eldest.value.allocationByteCount.toLong().coerceAtLeast(1L)
                iterator.remove()
            }
        }

        @Synchronized
        fun remove(key: String) {
            values.remove(key)?.let { currentBytes -= it.allocationByteCount.toLong().coerceAtLeast(1L) }
        }

        @Synchronized
        fun clear() {
            values.clear()
            currentBytes = 0L
        }
    }

    private val media = BitmapMemoryLruCache(64L * 1024L * 1024L)

    @Synchronized
    fun previewService(context: Context): TelegramCloudFilePreviewService =
        service ?: TelegramCloudFilePreviewService(context.applicationContext).also { service = it }

    @Synchronized
    fun catalog(accountId: String, generation: Int): TelegramCloudAccountCatalog? {
        val current = service ?: return null
        val value = catalogues[accountId] ?: return null
        return value.takeIf { it.accountId == accountId && current.isSessionAuthenticated(accountId, generation) }
    }

    @Synchronized
    fun establish(
        catalog: TelegramCloudAccountCatalog,
        generation: Int,
        expectedEpoch: Long
    ): Boolean {
        val current = service ?: return false
        val previous = catalogues[catalog.accountId]
        val epoch = expectedEpoch
        if (current.captureAuthenticatedSessionEpoch() != epoch) return false
        if (passwordAccountId != null &&
            (passwordAccountId != catalog.accountId || passwordGeneration != generation)
        ) clearPasswordLocked()
        if (!current.establishAuthenticatedSession(catalog, generation, epoch)) return false
        val next = catalog.snapshot?.entries.orEmpty().associateBy { it.entryId }
        previous?.snapshot?.entries.orEmpty().forEach { old ->
            if (next[old.entryId] != old) invalidateMediaLocked(catalog.accountId, old.entryId)
        }
        catalogues[catalog.accountId] = catalog
        return true
    }

    fun imageBitmap(accountId: String, entryId: String): Bitmap? =
        media.get(cacheKey("image", accountId, entryId))

    fun videoPoster(accountId: String, entryId: String): Bitmap? =
        media.get(cacheKey("video", accountId, entryId))

    fun putImageBitmap(accountId: String, entryId: String, bitmap: Bitmap) =
        putMedia("image", accountId, entryId, bitmap)

    fun putVideoPoster(accountId: String, entryId: String, bitmap: Bitmap) =
        putMedia("video", accountId, entryId, bitmap)

    private fun putMedia(kind: String, accountId: String, entryId: String, bitmap: Bitmap) {
        if (accountId.isBlank() || entryId.isBlank()) return
        media.put(cacheKey(kind, accountId, entryId), bitmap)
    }

    @Synchronized
    fun invalidateEntry(accountId: String, entryId: String) {
        service?.invalidatePreviewCache(accountId, entryId)
        invalidateMediaLocked(accountId, entryId)
    }

    @Synchronized
    fun clear(context: Context? = null) {
        if (service == null && context != null) service = TelegramCloudFilePreviewService(context.applicationContext)
        service?.clearPreviewCache()
        clearPasswordLocked()
        // Keep the now-empty service instance so a still-composed Gallery can
        // continue using the same object after an account switch or a new unlock.
        catalogues.clear()
        media.clear()
    }

    private fun invalidateMediaLocked(accountId: String, entryId: String) {
        media.remove(cacheKey("image", accountId, entryId))
        media.remove(cacheKey("video", accountId, entryId))
    }

    private fun cacheKey(kind: String, accountId: String, entryId: String): String =
        "$kind:$accountId:$entryId"
}
