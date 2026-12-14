package com.habib.storage.vault

/** Safe routing policy for exporting media out of an unlocked Local Vault. */
enum class VaultGalleryMediaKind(val publicDirectory: String) {
    IMAGE("Pictures"),
    VIDEO("Movies"),
    AUDIO("Music")
}

object VaultGalleryExportPolicy {
    private val extensionMimeTypes = mapOf(
        "jpg" to "image/jpeg", "jpeg" to "image/jpeg", "png" to "image/png",
        "webp" to "image/webp", "gif" to "image/gif", "bmp" to "image/bmp",
        "heic" to "image/heic", "heif" to "image/heif",
        "mp4" to "video/mp4", "m4v" to "video/x-m4v", "3gp" to "video/3gpp",
        "webm" to "video/webm", "mkv" to "video/x-matroska", "mov" to "video/quicktime",
        "mp3" to "audio/mpeg", "m4a" to "audio/mp4", "aac" to "audio/aac",
        "wav" to "audio/wav", "ogg" to "audio/ogg", "flac" to "audio/flac",
        "opus" to "audio/opus", "amr" to "audio/amr"
    )

    fun resolveMimeType(declaredMimeType: String?, displayName: String): String? {
        val declared = declaredMimeType?.substringBefore(';')?.trim()?.lowercase()
        if (declared?.startsWith("image/") == true ||
            declared?.startsWith("video/") == true ||
            declared?.startsWith("audio/") == true
        ) return declared
        val extension = displayName.substringAfterLast('.', "").lowercase()
        return extensionMimeTypes[extension]
    }

    fun mediaKind(mimeType: String): VaultGalleryMediaKind? = when {
        mimeType.startsWith("image/") -> VaultGalleryMediaKind.IMAGE
        mimeType.startsWith("video/") -> VaultGalleryMediaKind.VIDEO
        mimeType.startsWith("audio/") -> VaultGalleryMediaKind.AUDIO
        else -> null
    }

    /** Keep a display filename only; never allow path separators or control characters. */
    fun safeDisplayName(displayName: String): String {
        val leaf = displayName.substringAfterLast('/').substringAfterLast('\\\\')
        val safe = leaf.filterNot { it == '\\u0000' || it.isISOControl() }.trim()
        return safe.takeIf { it.isNotBlank() && it != "." && it != ".." } ?: "Vault media"
    }
}
