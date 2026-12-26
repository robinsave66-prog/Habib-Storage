package com.habib.storage.cloud

import org.junit.Assert.assertEquals
import org.junit.Test

class TelegramCloudAuthenticatedPreviewSessionTest {
    private fun entry(
        entryId: String = "entry-1",
        displayName: String = "photo.jpg"
    ) = TelegramCloudCatalogEntry(
        entryId = entryId,
        displayName = displayName,
        mimeType = "image/jpeg",
        folderPath = "",
        originalSizeBytes = 120L,
        encryptedSizeBytes = 180L,
        opaqueFileName = "opaque-file",
        messageId = 42L,
        remoteFileId = "remote-1",
        uploadedAtEpochMillis = 1000L
    )

    private fun session(
        generation: Int = 7,
        entries: List<TelegramCloudCatalogEntry> = listOf(entry())
    ) = TelegramCloudAuthenticatedPreviewSession(
        accountId = "account-1",
        channelId = 9001L,
        generation = generation,
        snapshot = TelegramCloudCatalogSnapshot(
            revision = 3L,
            updatedAtEpochMillis = 3000L,
            entries = entries
        )
    )

    @Test
    fun cacheHitUsesAuthenticatedSessionWithoutRequestingVerifierOrCatalogueReload() {
        assertEquals(
            TelegramCloudPreviewSessionDecision.AUTHENTICATED_CACHE_HIT,
            session().decide("account-1", entry(), 7, cacheHit = true)
        )
    }

    @Test
    fun cacheMissKeepsAuthenticatedSessionAndOnlyRequiresMediaDownload() {
        assertEquals(
            TelegramCloudPreviewSessionDecision.AUTHENTICATED_CACHE_MISS,
            session().decide("account-1", entry(), 7, cacheHit = false)
        )
    }

    @Test
    fun lockGenerationChangeRequiresFullAuthenticationAgain() {
        assertEquals(
            TelegramCloudPreviewSessionDecision.FULL_AUTHENTICATION,
            session(generation = 7).decide("account-1", entry(), 8, cacheHit = true)
        )
    }

    @Test
    fun refreshedCatalogueReplacesTheAuthenticatedEntryMap() {
        val oldEntry = entry()
        val refreshedEntry = entry(displayName = "renamed.jpg")
        val refreshed = session(generation = 7, entries = listOf(refreshedEntry))

        assertEquals(
            TelegramCloudPreviewSessionDecision.REJECT_ENTRY,
            refreshed.decide("account-1", oldEntry, 7, cacheHit = true)
        )
        assertEquals(
            TelegramCloudPreviewSessionDecision.AUTHENTICATED_CACHE_HIT,
            refreshed.decide("account-1", refreshedEntry, 7, cacheHit = true)
        )
    }

    @Test
    fun wrongAccountOrEntryCannotReuseSessionCache() {
        assertEquals(
            TelegramCloudPreviewSessionDecision.FULL_AUTHENTICATION,
            session().decide("another-account", entry(), 7, cacheHit = true)
        )
        assertEquals(
            TelegramCloudPreviewSessionDecision.REJECT_ENTRY,
            session().decide("account-1", entry(entryId = "other-entry"), 7, cacheHit = true)
        )
        assertEquals(
            TelegramCloudPreviewSessionDecision.REJECT_ENTRY,
            session().decide("account-1", entry(displayName = "changed.jpg"), 7, cacheHit = true)
        )
    }
    @Test
    fun uploadedEntryCanUseSeedOnlyAfterExactPublishedCatalogueAndGenerationMatch() {
        val uploaded = entry(entryId = "uploaded-entry", displayName = "new-photo.jpg")
        assertEquals(
            TelegramCloudPreviewSessionDecision.REJECT_ENTRY,
            session().decide("account-1", uploaded, 7, cacheHit = false)
        )
        val published = session(entries = listOf(entry(), uploaded))
        assertEquals(
            TelegramCloudPreviewSessionDecision.AUTHENTICATED_CACHE_MISS,
            published.decide("account-1", uploaded, 7, cacheHit = false)
        )
        assertEquals(
            TelegramCloudPreviewSessionDecision.FULL_AUTHENTICATION,
            published.decide("account-1", uploaded, 8, cacheHit = false)
        )
        assertEquals(
            TelegramCloudPreviewSessionDecision.FULL_AUTHENTICATION,
            published.decide("other-account", uploaded, 7, cacheHit = false)
        )
    }


    @Test
    fun operationValidationAcceptsReplacementSessionWithSameTupleAndExactEntry() {
        val activeEntry = entry()
        val replacement = session(entries = listOf(activeEntry, entry(entryId = "new-entry")))
        assertEquals(
            true,
            telegramCloudPreviewSessionMatchesOperation(
                replacement, "account-1", 9001L, 7, activeEntry
            )
        )
    }

    @Test
    fun operationValidationRejectsAccountChannelGenerationAndEntryChanges() {
        val activeEntry = entry()
        val current = session(entries = listOf(activeEntry))
        assertEquals(false, telegramCloudPreviewSessionMatchesOperation(
            current, "other-account", 9001L, 7, activeEntry
        ))
        assertEquals(false, telegramCloudPreviewSessionMatchesOperation(
            current, "account-1", 9002L, 7, activeEntry
        ))
        assertEquals(false, telegramCloudPreviewSessionMatchesOperation(
            current, "account-1", 9001L, 8, activeEntry
        ))
        assertEquals(false, telegramCloudPreviewSessionMatchesOperation(
            session(entries = listOf(entry(displayName = "changed.jpg"))),
            "account-1", 9001L, 7, activeEntry
        ))
        assertEquals(false, telegramCloudPreviewSessionMatchesOperation(
            session(entries = emptyList()), "account-1", 9001L, 7, activeEntry
        ))
        assertEquals(false, telegramCloudPreviewSessionMatchesOperation(
            null, "account-1", 9001L, 7, activeEntry
        ))
    }
}
