package com.habib.storage.telegram

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TelegramCloudCatalogDiscoveryPolicyTest {
    @Test
    fun normalLookupStopsAfterNewestSnapshot() {
        assertFalse(shouldContinueCloudCatalogHistoryScan(false, true))
    }

    @Test
    fun normalLookupContinuesUntilSnapshotFound() {
        assertTrue(shouldContinueCloudCatalogHistoryScan(false, false))
    }

    @Test
    fun recoveryLookupContinuesThroughOlderSnapshots() {
        assertTrue(shouldContinueCloudCatalogHistoryScan(true, true))
    }
}
