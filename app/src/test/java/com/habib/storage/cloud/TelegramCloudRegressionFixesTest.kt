package com.habib.storage.cloud

import com.habib.storage.telegram.shouldClearTelegramAccountData
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TelegramCloudRegressionFixesTest {

    @Test
    fun previewDirectoryIsCreatedWhenCacheStartsEmpty() {
        val root = Files.createTempDirectory("habib-cloud-preview-test").toFile()
        try {
            val emptyCache = File(root, "cache")
            val previewDirectory = File(emptyCache, "telegram_cloud_file_preview")
            assertFalse(previewDirectory.exists())

            ensureTelegramCloudPreviewDirectory(previewDirectory)

            assertTrue(previewDirectory.isDirectory)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun accountDataIsClearedOnlyForKnownDifferentTelegramIdentity() {
        assertFalse(shouldClearTelegramAccountData(null, "1001"))
        assertFalse(shouldClearTelegramAccountData("", "1001"))
        assertFalse(shouldClearTelegramAccountData("   ", "1001"))
        assertFalse(shouldClearTelegramAccountData("1001", "1001"))
        assertTrue(shouldClearTelegramAccountData("1001", "2002"))
    }

    @Test
    fun emptyCatalogueWithoutWarningRemainsValidForFirstUpload() {
        assertNull(
            requireSafeCloudCatalogForMutation(
                TelegramCloudCatalogLoadResult(snapshot = null, warning = null)
            )
        )
    }

    @Test(expected = IllegalStateException::class)
    fun unreadableCatalogueWarningBlocksEveryMutation() {
        requireSafeCloudCatalogForMutation(
            TelegramCloudCatalogLoadResult(
                snapshot = null,
                warning = "Cloud files are present, but every saved file list is damaged or unreadable."
            )
        )
    }

    @Test(expected = IllegalStateException::class)
    fun recoveredOlderCatalogueWithWarningStillBlocksMutation() {
        requireSafeCloudCatalogForMutation(
            TelegramCloudCatalogLoadResult(
                snapshot = null,
                warning = "The newest Cloud file list could not be read. An older saved list was restored."
            )
        )
    }
}
