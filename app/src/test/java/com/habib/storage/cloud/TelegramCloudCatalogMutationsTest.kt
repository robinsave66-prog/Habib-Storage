package com.habib.storage.cloud

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class TelegramCloudCatalogMutationsTest {
    private fun snapshot() = TelegramCloudCatalogSnapshot(
        revision = 4L,
        updatedAtEpochMillis = 1_800_000_000_000L,
        entries = listOf(
            TelegramCloudCatalogEntry(
                entryId = "12345678-1234-1234-1234-123456789abc",
                displayName = "photo.jpg",
                mimeType = "image/jpeg",
                folderPath = "Photos/Family/2026",
                originalSizeBytes = 2048L,
                encryptedSizeBytes = 2368L,
                opaqueFileName = "abcdef12-3456-7890-abcd-ef1234567890.hsv",
                messageId = 912L,
                remoteFileId = "remote-file-id-opaque-912",
                uploadedAtEpochMillis = 1_799_999_999_000L
            ),
            TelegramCloudCatalogEntry(
                entryId = "22345678-1234-1234-1234-123456789abc",
                displayName = "other.jpg",
                mimeType = "image/jpeg",
                folderPath = "Photos/Family/2026/Trips",
                originalSizeBytes = 1024L,
                encryptedSizeBytes = 1320L,
                opaqueFileName = "bcdef123-4567-890a-bcde-f12345678901.hsv",
                messageId = 913L,
                remoteFileId = "remote-file-id-opaque-913",
                uploadedAtEpochMillis = 1_799_999_999_000L
            )
        )
    )

    @Test
    fun renameFileChangesOnlySelectedAccountEntryAndAdvancesRevision() {
        val original = snapshot()
        val updated = TelegramCloudCatalogMutations.renameFile(
            original, original.entries.first().entryId, "  renamed.jpg  ",
            original.updatedAtEpochMillis + 1L
        )
        assertEquals(5L, updated.revision)
        assertEquals("renamed.jpg", updated.entries.first().displayName)
        assertEquals(original.entries.last(), updated.entries.last())
        assertEquals(original.entries.first().messageId, updated.entries.first().messageId)
        assertEquals(original.entries.first().opaqueFileName, updated.entries.first().opaqueFileName)
    }

    @Test
    fun deleteMutationRemovesOnlyRequestedEntryAfterProviderConfirmation() {
        val original = snapshot()
        val updated = TelegramCloudCatalogMutations.removeDeletedFile(
            original, original.entries.first().entryId, original.updatedAtEpochMillis + 1L
        )
        assertEquals(1, updated.entries.size)
        assertEquals(original.entries.last(), updated.entries.single())
        assertEquals(5L, updated.revision)
    }


    @Test
    fun deletingFromOneAccountSnapshotDoesNotChangeMirroredAccountSnapshot() {
        val accountOne = snapshot()
        val accountTwo = snapshot()

        val updatedAccountOne = TelegramCloudCatalogMutations.removeDeletedFile(
            accountOne,
            accountOne.entries.first().entryId,
            accountOne.updatedAtEpochMillis + 1L
        )

        assertEquals(1, updatedAccountOne.entries.size)
        assertEquals(accountTwo, snapshot())
        assertEquals(2, accountTwo.entries.size)
        assertEquals(accountOne.entries, accountTwo.entries)
    }

    @Test
    fun renameFolderKeepsNestedPathsAndFileReferences() {
        val original = snapshot()
        val updated = TelegramCloudCatalogMutations.renameFolder(
            original, "Photos/Family", "Home",
            original.updatedAtEpochMillis + 1L
        )
        assertEquals("Photos/Home/2026", updated.entries.first().folderPath)
        assertEquals("Photos/Home/2026/Trips", updated.entries.last().folderPath)
        assertEquals(original.entries.map { it.messageId }, updated.entries.map { it.messageId })
    }


    @Test
    fun mergesConcurrentUploadsPublishedFromTwoDevices() {
        val base = snapshot()
        val firstNewEntry = base.entries.first().copy(
            entryId = "32345678-1234-1234-1234-123456789abc",
            displayName = "device-one.jpg",
            opaqueFileName = "cdef1234-5678-90ab-cdef-1234567890ab.hsv",
            messageId = 914L,
            remoteFileId = "remote-device-one",
            uploadedAtEpochMillis = base.updatedAtEpochMillis + 10L
        )
        val secondNewEntry = base.entries.first().copy(
            entryId = "42345678-1234-1234-1234-123456789abc",
            displayName = "device-two.jpg",
            opaqueFileName = "def12345-6789-0abc-def1-234567890abc.hsv",
            messageId = 915L,
            remoteFileId = "remote-device-two",
            uploadedAtEpochMillis = base.updatedAtEpochMillis + 20L
        )
        val deviceOne = base.copy(
            revision = 5L,
            updatedAtEpochMillis = base.updatedAtEpochMillis + 10L,
            entries = base.entries + firstNewEntry
        )
        val deviceTwo = base.copy(
            revision = 5L,
            updatedAtEpochMillis = base.updatedAtEpochMillis + 20L,
            entries = base.entries + secondNewEntry
        )

        val merged = TelegramCloudCatalogMutations.mergeConcurrentSnapshots(
            listOf(deviceOne, deviceTwo, base)
        )!!

        assertEquals(4, merged.entries.size)
        assertTrue(merged.entries.any { it.entryId == firstNewEntry.entryId })
        assertTrue(merged.entries.any { it.entryId == secondNewEntry.entryId })
    }

    @Test
    fun concurrentEqualTimeRemoteReplacementsRemainVisibleAndMergeDeterministically() {
        val base = snapshot()
        val original = base.entries.first()
        val sharedTimestamp = base.updatedAtEpochMillis + 10L
        val deviceOneEntry = original.copy(
            opaqueFileName = "11111111-1111-1111-1111-111111111111.hsv",
            messageId = 920L,
            remoteFileId = "concurrent-migration-one",
            modifiedAtEpochMillis = sharedTimestamp
        )
        val deviceTwoEntry = original.copy(
            opaqueFileName = "22222222-2222-2222-2222-222222222222.hsv",
            messageId = 921L,
            remoteFileId = "concurrent-migration-two",
            modifiedAtEpochMillis = sharedTimestamp
        )
        val deviceOne = base.copy(
            revision = 5L,
            updatedAtEpochMillis = sharedTimestamp,
            entries = base.entries.map { if (it.entryId == original.entryId) deviceOneEntry else it }
        )
        val deviceTwo = base.copy(
            revision = 5L,
            updatedAtEpochMillis = sharedTimestamp,
            entries = base.entries.map { if (it.entryId == original.entryId) deviceTwoEntry else it }
        )

        val merged = TelegramCloudCatalogMutations.mergeConcurrentSnapshots(
            listOf(deviceOne, deviceTwo, base)
        )!!
        val reversed = TelegramCloudCatalogMutations.mergeConcurrentSnapshots(
            listOf(base, deviceTwo, deviceOne)
        )!!

        assertEquals(3, merged.entries.size)
        assertTrue(merged.entries.any { it.remoteFileId == "concurrent-migration-one" })
        assertTrue(merged.entries.any { it.remoteFileId == "concurrent-migration-two" })
        assertEquals(merged, reversed)
        assertEquals(merged.entries.size, merged.entries.map { it.entryId }.distinct().size)
    }

    @Test
    fun deleteMarkerPreventsOlderDeviceSnapshotFromRestoringFile() {
        val base = snapshot()
        val deletedEntryId = base.entries.first().entryId
        val deviceOneDelete = TelegramCloudCatalogMutations.removeDeletedFile(
            base,
            deletedEntryId,
            base.updatedAtEpochMillis + 10L
        )
        val staleDeviceTwo = base.copy(
            revision = 5L,
            updatedAtEpochMillis = base.updatedAtEpochMillis + 20L
        )

        val merged = TelegramCloudCatalogMutations.mergeConcurrentSnapshots(
            listOf(staleDeviceTwo, deviceOneDelete)
        )!!

        assertFalse(merged.entries.any { it.entryId == deletedEntryId })
        assertTrue(merged.deletedEntries.any { it.entryId == deletedEntryId })
    }

    @Test
    fun reuploadAfterDeleteUsesNewEntryIdWithoutResurrectingTombstone() {
        val base = snapshot()
        val deletedEntry = base.entries.first()
        val deleted = TelegramCloudCatalogMutations.removeDeletedFile(
            base,
            deletedEntry.entryId,
            base.updatedAtEpochMillis + 1L
        )
        val reuploaded = deletedEntry.copy(
            entryId = "52345678-1234-1234-1234-123456789abc",
            opaqueFileName = "ffffffff-ffff-ffff-ffff-ffffffffffff.hsv",
            messageId = 1001L,
            remoteFileId = "new-upload-after-delete",
            uploadedAtEpochMillis = deleted.updatedAtEpochMillis + 1L
        )

        val updated = TelegramCloudCatalogMutations.upsertUploadedEntry(
            deleted,
            reuploaded,
            deleted.updatedAtEpochMillis + 1L
        )

        assertTrue(updated.entries.any { it.entryId == reuploaded.entryId })
        assertFalse(updated.entries.any { it.entryId == deletedEntry.entryId })
        assertTrue(updated.deletedEntries.any { it.entryId == deletedEntry.entryId })
        assertEquals(2, updated.entries.size)
    }

    @Test
    fun newerPerEntryRenameWinsOverStaleDeviceSnapshot() {
        val base = snapshot()
        val entryId = base.entries.first().entryId
        val renamed = TelegramCloudCatalogMutations.renameFile(
            base, entryId, "renamed-on-device-one.jpg", base.updatedAtEpochMillis + 10L
        )
        val staleDeviceTwo = base.copy(
            revision = 6L,
            updatedAtEpochMillis = base.updatedAtEpochMillis + 30L
        )

        val merged = TelegramCloudCatalogMutations.mergeConcurrentSnapshots(
            listOf(staleDeviceTwo, renamed)
        )!!

        assertEquals(
            "renamed-on-device-one.jpg",
            merged.entries.single { it.entryId == entryId }.displayName
        )
    }

    @Test
    fun retryUploadReplacesLogicalEntryInsteadOfCreatingDuplicate() {
        val base = snapshot()
        val original = base.entries.first()
        val replacement = original.copy(
            opaqueFileName = "eeeeeeee-eeee-eeee-eeee-eeeeeeeeeeee.hsv",
            messageId = 999L,
            remoteFileId = "new-remote-reference",
            uploadedAtEpochMillis = base.updatedAtEpochMillis + 20L
        )
        val updated = TelegramCloudCatalogMutations.upsertUploadedEntry(
            base, replacement, base.updatedAtEpochMillis + 20L
        )
        assertEquals(base.entries.size, updated.entries.size)
        val logical = updated.entries.single { it.entryId == original.entryId }
        assertEquals(replacement.opaqueFileName, logical.opaqueFileName)
        assertEquals(replacement.messageId, logical.messageId)
        assertEquals(replacement.remoteFileId, logical.remoteFileId)
        assertEquals(original.displayName, logical.displayName)
        assertEquals(original.folderPath, logical.folderPath)
    }

    @Test
    fun uploadRetryCannotResurrectTombstonedCatalogueEntry() {
        val base = snapshot()
        val original = base.entries.first()
        val deleted = TelegramCloudCatalogMutations.removeDeletedFile(
            base, original.entryId, base.updatedAtEpochMillis + 10L
        )
        val replacement = original.copy(
            opaqueFileName = "ffffffff-ffff-ffff-ffff-ffffffffffff.hsv",
            messageId = 1001L,
            remoteFileId = "new-after-delete"
        )
        assertThrows(IllegalArgumentException::class.java) {
            TelegramCloudCatalogMutations.upsertUploadedEntry(
                deleted, replacement, deleted.updatedAtEpochMillis + 1L
            )
        }
    }

    @Test
    fun rejectsUnknownEntryAndUnsafeNames() {
        val original = snapshot()
        assertThrows(IllegalArgumentException::class.java) {
            TelegramCloudCatalogMutations.renameFile(
                original, "missing-entry", "new.jpg", original.updatedAtEpochMillis + 1L
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            TelegramCloudCatalogMutations.renameFile(
                original, original.entries.first().entryId, "../unsafe.jpg",
                original.updatedAtEpochMillis + 1L
            )
        }
    }

    @Test
    fun rejectsStaleCatalogMutationTimestamp() {
        val original = snapshot()
        assertThrows(IllegalArgumentException::class.java) {
            TelegramCloudCatalogMutations.removeDeletedFile(
                original, original.entries.first().entryId, original.updatedAtEpochMillis
            )
        }
    }
}
