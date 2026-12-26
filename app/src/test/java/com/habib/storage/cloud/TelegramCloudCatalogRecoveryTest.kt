package com.habib.storage.cloud

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class TelegramCloudCatalogRecoveryTest {

    @Test
    fun emptyChannelWithoutFilesProducesValidEmptyCatalogue() {
        val result = emptyTelegramCloudCatalogLoadResult(
            hasOrdinaryFiles = false,
            nowEpochMillis = 1234L
        )
        assertNotNull(result.snapshot)
        assertEquals(0L, result.snapshot?.revision)
        assertEquals(1234L, result.snapshot?.updatedAtEpochMillis)
        assertEquals(emptyList<TelegramCloudCatalogEntry>(), result.snapshot?.entries)
        assertNull(result.warning)
    }

    @Test
    fun ordinaryFilesWithoutCatalogueProduceExplicitDamageWarning() {
        val result = emptyTelegramCloudCatalogLoadResult(
            hasOrdinaryFiles = true,
            nowEpochMillis = 1234L
        )
        assertNull(result.snapshot)
        assertNotNull(result.warning)
        assertTrue(result.warning!!.contains("damaged"))
        assertTrue(result.warning!!.contains("Do not upload or delete"))
    }

    @Test
    fun fallsBackToPreviousSnapshotWhenNewestCannotBeRead() = runBlocking {
        val result = recoverFirstReadableCloudSnapshot(listOf("newest", "previous", "oldest")) { candidate ->
            if (candidate == "newest") error("corrupt newest snapshot")
            candidate.uppercase()
        }

        assertEquals("PREVIOUS", result.value)
        assertEquals(1, result.successfulCandidateIndex)
        assertNotNull(result.lastFailure)
    }

    @Test
    fun reportsFailureWhenEverySnapshotIsUnreadable() = runBlocking {
        val result = recoverFirstReadableCloudSnapshot(listOf(3, 2, 1)) { candidate: Int ->
            error("unreadable $candidate")
        }

        assertNull(result.value)
        assertNull(result.successfulCandidateIndex)
        assertEquals("unreadable 1", result.lastFailure?.message)
    }

    @Test
    fun returnsNewestSnapshotWithoutTryingOlderOnes() = runBlocking {
        val attempted = mutableListOf<Int>()
        val result = recoverFirstReadableCloudSnapshot(listOf(3, 2, 1)) { candidate ->
            attempted += candidate
            "snapshot-$candidate"
        }

        assertEquals("snapshot-3", result.value)
        assertEquals(0, result.successfulCandidateIndex)
        assertEquals(listOf(3), attempted)
    }
    
    @Test
    fun permitsUploadMutationWhenReadableSnapshotExistsAlongsideDamagedHistory() {
        val verified = TelegramCloudCatalogSnapshot(
            revision = 4L,
            updatedAtEpochMillis = 100L,
            entries = emptyList()
        )
        val result = TelegramCloudCatalogLoadResult(
            snapshot = verified,
            warning = "One older Cloud file-list version could not be verified."
        )

        assertSame(verified, requireSafeCloudCatalogForMutation(result))
    }

    @Test
    fun refusesUploadMutationWhenNoVerifiedSnapshotExists() {
        val result = TelegramCloudCatalogLoadResult(
            snapshot = null,
            warning = "Every saved Cloud file-list version is damaged."
        )

        try {
            requireSafeCloudCatalogForMutation(result)
            fail("Upload must remain blocked when no verified catalogue snapshot exists.")
        } catch (expected: IllegalStateException) {
            assertEquals("Every saved Cloud file-list version is damaged.", expected.message)
        }
    }

    @Test
    fun allowsFirstUploadWhenCloudChannelHasNoFilesOrCatalogueYet() {
        assertNull(
            requireSafeCloudCatalogForMutation(
                TelegramCloudCatalogLoadResult(snapshot = null, warning = null)
            )
        )
    }
}
