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
