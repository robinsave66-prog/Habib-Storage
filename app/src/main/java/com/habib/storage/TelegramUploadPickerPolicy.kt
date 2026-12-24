package com.habib.storage

import android.net.Uri

internal const val TELEGRAM_UPLOAD_EXTERNAL_PICKER_KIND = "telegram-upload-files"

internal fun telegramUploadExternalPickerMimeTypes(): Array<String> = arrayOf("*/*")

/** Returns only new URIs, preserving incoming order and preventing duplicate additions. */
internal fun newTelegramUploadUris(existing: List<Uri>, incoming: List<Uri>): List<Uri> {
    val existingUris = existing.toSet()
    return incoming.distinct().filterNot { it in existingUris }
}
