package com.habib.storage.cloud

import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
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
    @Test
    fun authenticatedEntryValidationAndCacheLeaseAreSerializedWithSessionReplacement() {
        val activeEntry = entry()
        val sessionLock = Any()
        var currentSession = session(entries = listOf(activeEntry))
        val leaseStarted = CountDownLatch(1)
        val allowLeaseToFinish = CountDownLatch(1)
        val replacementFinished = CountDownLatch(1)
        var replacementFile: File? = null

        val leaseThread = thread {
            replacementFile = telegramCloudLookupAndLeasePreview(
                sessionLock = sessionLock,
                currentSession = { currentSession },
                accountId = "account-1",
                entry = activeEntry,
                generation = 7,
                acquireCacheLease = {
                    leaseStarted.countDown()
                    check(allowLeaseToFinish.await(2, TimeUnit.SECONDS))
                    File("leased-preview")
                }
            ).leasedFile
        }
        assertTrue(leaseStarted.await(2, TimeUnit.SECONDS))

        val replacement = thread {
            synchronized(sessionLock) {
                currentSession = session(entries = listOf(activeEntry, entry(entryId = "new-entry")))
            }
            replacementFinished.countDown()
        }
        assertFalse(
            "Session replacement must wait until the authenticated cache lease is acquired.",
            replacementFinished.await(100, TimeUnit.MILLISECONDS)
        )
        allowLeaseToFinish.countDown()
        leaseThread.join(2000)
        replacement.join(2000)
        assertFalse(leaseThread.isAlive)
        assertFalse(replacement.isAlive)
        assertEquals(File("leased-preview"), replacementFile)
        assertTrue(replacementFinished.count == 0L)
    }

    @Test
    fun oldEpochCannotAcquireCacheLeaseFromSameTupleReauthenticatedSession() {
        var leaseRequested = false
        val lock = Any()
        val access = runCatching {
            telegramCloudLookupAndLeasePreview(
                sessionLock = lock,
                currentSession = { session() },
                accountId = "account-1",
                entry = entry(),
                generation = 7,
                expectedEpoch = 20L,
                currentEpoch = { 21L },
                acquireCacheLease = {
                    leaseRequested = true
                    File("must-not-be-leased")
                }
            )
        }
        assertTrue(access.exceptionOrNull() is kotlinx.coroutines.CancellationException)
        assertFalse(leaseRequested)
    }

    @Test
    fun changedEntryIsRejectedBeforeAnyCacheLeaseCanBeAcquired() {
        val original = entry()
        val changed = entry(displayName = "renamed.jpg")
        var cacheLeaseRequested = false
        val access = telegramCloudLookupAndLeasePreview(
            sessionLock = Any(),
            currentSession = { session(entries = listOf(changed)) },
            accountId = "account-1",
            entry = original,
            generation = 7,
            acquireCacheLease = {
                cacheLeaseRequested = true
                File("must-not-be-leased")
            }
        )
        assertEquals(TelegramCloudPreviewSessionDecision.REJECT_ENTRY, access.decision)
        assertEquals(null, access.leasedFile)
        assertFalse(cacheLeaseRequested)
    }


    @Test
    fun clearDuringFullAuthenticationPreventsOldSessionFromBeingPublished() {
        val lock = Any()
        var epoch = 0L
        var published = false
        var downloadOrDecryptStarted = false
        val operationEpoch = synchronized(lock) { epoch }
        synchronized(lock) { epoch++ } // clearPreviewCache / invalidateAuthenticatedSession
        val established = telegramCloudEstablishIfEpochMatches(
            sessionLock = lock,
            currentEpoch = { epoch },
            expectedEpoch = operationEpoch
        ) {
            published = true
        }
        if (established) downloadOrDecryptStarted = true

        assertFalse(established)
        assertFalse(published)
        assertFalse("No download or plaintext decryption may start after the epoch fence rejects authentication.", downloadOrDecryptStarted)
    }

    @Test
    fun clearBeforeRefreshRecoveryMutationOrUploadSeedEstablishPreventsStaleCatalogueRestore() {
        for (operation in listOf("refresh", "recovery", "rename", "delete", "upload-seed")) {
            val lock = Any()
            var epoch = 4L
            var restored = false
            val workEpoch = synchronized(lock) { epoch }
            synchronized(lock) { epoch++ }
            assertFalse(
                operation,
                telegramCloudEstablishIfEpochMatches(lock, { epoch }, workEpoch) { restored = true }
            )
            assertFalse(operation, restored)
        }
    }

    @Test
    fun uploadSeedFromClearedSessionCannotUseSameTupleAfterReauthentication() {
        val lock = Any()
        var epoch = 10L
        val staleSeedEpoch = synchronized(lock) { epoch }
        var session = session()

        // The seed authenticated the old session, then Gallery clear invalidated it.
        synchronized(lock) { epoch++ }
        session = session() // same account/channel/generation/password/entry after a new unlock

        assertTrue(telegramCloudPreviewSessionMatchesOperation(
            session, "account-1", 9001L, 7, entry()
        ))
        assertFalse("The old seed must still be fenced by its original session epoch.",
            telegramCloudSessionEpochMatches(epoch, staleSeedEpoch))
        assertTrue("A fresh seed may use the newly authenticated epoch.",
            telegramCloudSessionEpochMatches(epoch, epoch))
    }

    @Test
    fun oldPreviewIsRejectedAfterClearEvenWhenSameTupleIsReauthenticated() {
        val activeEntry = entry()
        val oldSession = session(entries = listOf(activeEntry))
        val oldEpoch = 12L
        val newEpoch = 13L
        val sameTupleNewSession = session(entries = listOf(activeEntry, entry(entryId = "new-entry")))

        assertTrue(telegramCloudPreviewOperationMatchesEpoch(
            oldEpoch, oldEpoch, oldSession, "account-1", 9001L, 7, activeEntry
        ))
        assertFalse(telegramCloudPreviewOperationMatchesEpoch(
            newEpoch, oldEpoch, sameTupleNewSession, "account-1", 9001L, 7, activeEntry
        ))
        assertTrue("A same-epoch refresh adding another entry must not cancel the active preview.",
            telegramCloudPreviewOperationMatchesEpoch(
                oldEpoch, oldEpoch, sameTupleNewSession, "account-1", 9001L, 7, activeEntry
            ))
    }

    @Test
    fun newUnlockAfterClearCapturesNewEpochAndCanEstablishNormally() {
        val lock = Any()
        var epoch = 0L
        synchronized(lock) { epoch++ } // prior session was cleared
        val newUnlockEpoch = synchronized(lock) { epoch }
        var established = false
        assertTrue(
            telegramCloudEstablishIfEpochMatches(lock, { epoch }, newUnlockEpoch) {
                established = true
            }
        )
        assertTrue(established)
    }

}
