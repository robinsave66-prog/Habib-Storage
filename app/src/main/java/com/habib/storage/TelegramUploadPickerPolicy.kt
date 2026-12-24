package com.habib.storage

internal const val TELEGRAM_UPLOAD_EXTERNAL_PICKER_KIND = "telegram-upload-files"

internal fun telegramUploadExternalPickerMimeTypes(): Array<String> = arrayOf("*/*")

/** Returns only new items, preserving incoming order and preventing duplicate additions. */
internal fun <T> newTelegramUploadUris(existing: List<T>, incoming: List<T>): List<T> {
    val existingItems = existing.toSet()
    return incoming.distinct().filterNot { it in existingItems }
}
