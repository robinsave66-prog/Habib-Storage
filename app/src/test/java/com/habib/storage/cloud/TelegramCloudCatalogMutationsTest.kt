package com.habib.storage.cloud

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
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
