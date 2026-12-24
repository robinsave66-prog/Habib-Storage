package com.habib.storage

import android.net.Uri
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class TelegramUploadPickerPolicyTest {
    @Test
    fun galleryAdditionDoesNotAddExistingOrRepeatedUris() {
        val existing = listOf(Uri.parse("content://media/existing"))
        val incoming = listOf(
            Uri.parse("content://media/new"),
            Uri.parse("content://media/existing"),
            Uri.parse("content://media/new")
        )

        assertEquals(
            listOf(Uri.parse("content://media/new")),
            newTelegramUploadUris(existing, incoming)
        )
    }

    @Test
    fun galleryBackOrCancelWithNoUrisLeavesCurrentSelectionUnchanged() {
        val existing = listOf(
            Uri.parse("content://media/one"),
            Uri.parse("content://media/two")
        )

        val afterCancel = existing + newTelegramUploadUris(existing, emptyList())

        assertEquals(existing, afterCancel)
    }

    @Test
    fun browseOtherFilesKeepsTheExistingExternalPickerKindAndMimeContract() {
        assertEquals("telegram-upload-files", TELEGRAM_UPLOAD_EXTERNAL_PICKER_KIND)
        assertArrayEquals(arrayOf("*/*"), telegramUploadExternalPickerMimeTypes())
    }
}
