package com.habib.storage.telegram

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TelegramCloudHistoryMarkerTest {
    @Test
    fun findsPasswordMarkerBeyondTwentyHistoryPagesAndKeepsItsMessageId() = runBlocking {
        val history = (3005L downTo 1L).toList()
        var pagesRead = 0

        val found = findTelegramHistoryMarker(
            fetchPage = { fromMessageId ->
                pagesRead += 1
                history.asSequence()
                    .filter { fromMessageId == 0L || it < fromMessageId }
                    .take(100)
                    .toList()
            },
            messageId = { it },
            isMarker = { it == 5L }
        )

        assertNotNull(found)
        assertEquals(5L, found)
        assertTrue("Marker should be found after more than 20 pages", pagesRead > 20)
    }

    @Test
    fun returnsNullWhenHistoryEndsWithoutMarker() = runBlocking {
        val history = listOf(300L, 299L, 298L)
        val found = findTelegramHistoryMarker(
            fetchPage = { fromMessageId ->
                history.filter { fromMessageId == 0L || it < fromMessageId }
            },
            messageId = { it },
            isMarker = { it == 1L }
        )

        assertEquals(null, found)
    }
}
