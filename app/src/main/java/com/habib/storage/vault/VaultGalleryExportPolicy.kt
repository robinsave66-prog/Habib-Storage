package com.habib.storage.vault

/**
 * MIME type policy for explicit Save to Phone exports. Unlike Gallery routing,
 * this accepts documents, archives, APKs and unknown binary file types.
 */
object VaultPhoneExportPolicy {
    private val documentMimeTypes = mapOf(
        "pdf" to "application/pdf",
        "txt" to "text/plain",
        "md" to "text/markdown",
        "rtf" to "application/rtf",
        "csv" to "text/csv",
        "json" to "application/json",
        "xml" to "application/xml",
        "html" to "text/html",
        "htm" to "text/html",
        "doc" to "application/msword",
        "docx" to "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
        "xls" to "application/vnd.ms-excel",
        "xlsx" to "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
        "ppt" to "application/vnd.ms-powerpoint",
        "pptx" to "application/vnd.openxmlformats-officedocument.presentationml.presentation",
        "zip" to "application/zip",
        "apk" to "application/vnd.android.package-archive"
    )

    fun resolveMimeType(declaredMimeType: String?, displayName: String): String {
        val declared = declaredMimeType?.substringBefore(';')?.trim()?.lowercase()
        if (!declared.isNullOrBlank() && declared != "application/octet-stream") return declared
        val extension = displayName.substringAfterLast('.', "").lowercase()
        return documentMimeTypes[extension]
            ?: VaultGalleryExportPolicy.resolveMimeType(null, displayName)
            ?: "application/octet-stream"
    }
}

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
        val leaf = displayName.substringAfterLast('/').substringAfterLast('\\')
        val safe = leaf.filterNot { it == '\u0000' || it.isISOControl() }.trim()
        return safe.takeIf { it.isNotBlank() && it != "." && it != ".." } ?: "Vault media"
    }
}
