package com.habib.storage.cloud

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class TelegramCloudCatalogRecoveryTest {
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
}
