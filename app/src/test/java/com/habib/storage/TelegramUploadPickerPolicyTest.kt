package com.habib.storage

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class TelegramUploadPickerPolicyTest {
    @Test
    fun galleryAdditionDoesNotAddExistingOrRepeatedUris() {
        val existing = listOf("content://media/existing")
        val incoming = listOf(
            "content://media/new",
            "content://media/existing",
            "content://media/new"
        )

        assertEquals(
            listOf("content://media/new"),
            newTelegramUploadUris(existing, incoming)
        )
    }

    @Test
    fun galleryBackOrCancelWithNoUrisLeavesCurrentSelectionUnchanged() {
        val existing = listOf("content://media/one", "content://media/two")

        val afterCancel = existing + newTelegramUploadUris(existing, emptyList())

        assertEquals(existing, afterCancel)
    }

    @Test
    fun browseOtherFilesKeepsTheExistingExternalPickerKindAndMimeContract() {
        assertEquals("telegram-upload-files", TELEGRAM_UPLOAD_EXTERNAL_PICKER_KIND)
        assertArrayEquals(arrayOf("*/*"), telegramUploadExternalPickerMimeTypes())
    }
}
