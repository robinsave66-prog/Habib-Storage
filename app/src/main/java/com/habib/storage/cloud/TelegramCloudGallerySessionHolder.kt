package com.habib.storage.cloud

import android.content.Context
import android.graphics.Bitmap
import android.util.LruCache

/** Process-local Cloud Gallery state retained for the unlocked Private Vault session. */
internal object TelegramCloudGallerySessionHolder {
    private var service: TelegramCloudFilePreviewService? = null
    private val catalogues = LinkedHashMap<String, TelegramCloudAccountCatalog>()
    private val media = object : LruCache<String, Bitmap>(64 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.allocationByteCount.coerceAtLeast(1)
    }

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
    fun establish(catalog: TelegramCloudAccountCatalog, generation: Int) {
        val current = service ?: return
        val previous = catalogues[catalog.accountId]
        current.establishAuthenticatedSession(catalog, generation)
        val next = catalog.snapshot?.entries.orEmpty().associateBy { it.entryId }
        previous?.snapshot?.entries.orEmpty().forEach { old ->
            if (next[old.entryId] != old) invalidateMediaLocked(catalog.accountId, old.entryId)
        }
        catalogues[catalog.accountId] = catalog
    }

    fun imageBitmap(accountId: String, entryId: String): Bitmap? =
        synchronized(media) { media.get(cacheKey("image", accountId, entryId)) }

    fun videoPoster(accountId: String, entryId: String): Bitmap? =
        synchronized(media) { media.get(cacheKey("video", accountId, entryId)) }

    fun putImageBitmap(accountId: String, entryId: String, bitmap: Bitmap) =
        putMedia("image", accountId, entryId, bitmap)

    fun putVideoPoster(accountId: String, entryId: String, bitmap: Bitmap) =
        putMedia("video", accountId, entryId, bitmap)

    private fun putMedia(kind: String, accountId: String, entryId: String, bitmap: Bitmap) {
        if (accountId.isBlank() || entryId.isBlank() || bitmap.isRecycled) return
        synchronized(media) { media.put(cacheKey(kind, accountId, entryId), bitmap) }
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
        // Keep the now-empty service instance so a still-composed Gallery can
        // continue using the same object after an account switch or a new unlock.
        catalogues.clear()
        synchronized(media) { media.evictAll() }
    }

    private fun invalidateMediaLocked(accountId: String, entryId: String) {
        synchronized(media) {
            media.remove(cacheKey("image", accountId, entryId))
            media.remove(cacheKey("video", accountId, entryId))
        }
    }

    private fun cacheKey(kind: String, accountId: String, entryId: String): String =
        "$kind:$accountId:$entryId"
}
