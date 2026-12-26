package com.habib.storage.telegram

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TelegramCloudCatalogLocatorTest {

    @Test
    fun onlyQueueVerifiedPendingMessagesAreExcludedFromMissingCatalogueWarning() {
        val pending = setOf(100L, 200L)
        assertFalse(isUntrackedCloudOrdinaryMessage(100L, pending))
        assertFalse(isUntrackedCloudOrdinaryMessage(200L, pending))
        assertTrue(isUntrackedCloudOrdinaryMessage(300L, pending))
    }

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

    @Test
    fun generatedVaultManifestNamesAreUniqueAndRecognized() {
        val first = TelegramVaultManifestLocator.newOpaqueFileName()
        val second = TelegramVaultManifestLocator.newOpaqueFileName()

        assertTrue(first != second)
        assertTrue(TelegramVaultManifestLocator.isManifestFileName(first))
        assertTrue(TelegramVaultManifestLocator.isManifestFileName(second))
        assertTrue(TelegramVaultManifestLocator.isManifestFileName(TelegramVaultManifestLocator.OPAQUE_FILE_NAME))
        assertFalse(TelegramVaultManifestLocator.isManifestFileName("00000000-12345678-1234-1234-1234-123456789abc.hsv"))
    }
}
