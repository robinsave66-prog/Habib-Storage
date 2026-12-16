package com.habib.storage.telegram

import java.util.UUID

/**
 * Reserved opaque filename namespace for ordinary Telegram Cloud catalogue snapshots.
 * User-file uploads use hyphen-free random identifiers, while catalog snapshots use this
 * fixed prefix so account history can distinguish metadata from stored user content.
 */
object TelegramCloudCatalogLocator {
    private const val RESERVED_PREFIX = "00000000-"
    private val pattern = Regex(
        "^00000000-[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}\\\\.hsv$"
    )

    fun newOpaqueFileName(): String = RESERVED_PREFIX + UUID.randomUUID().toString() + ".hsv"

    fun isCatalogFileName(fileName: String): Boolean = pattern.matches(fileName)
}
