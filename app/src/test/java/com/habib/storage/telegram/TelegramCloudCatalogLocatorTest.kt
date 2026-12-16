package com.habib.storage.telegram

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TelegramCloudCatalogLocatorTest {
    @Test
    fun generatedCatalogNameUsesReservedOpaqueNamespace() {
        val name = TelegramCloudCatalogLocator.newOpaqueFileName()
        assertTrue(TelegramCloudCatalogLocator.isCatalogFileName(name))
        assertTrue(name.endsWith(".hsv"))
    }

    @Test
    fun ordinaryCloudFileNamesAreNotCatalogNames() {
        assertFalse(TelegramCloudCatalogLocator.isCatalogFileName("a1b2c3d4e5f6478899aabbccddeeff00.hsv"))
        assertFalse(TelegramCloudCatalogLocator.isCatalogFileName("00000000-not-a-uuid.hsv"))
        assertFalse(TelegramCloudCatalogLocator.isCatalogFileName("00000000-12345678-1234-1234-1234-123456789abc.txt"))
    }
}
