package com.habib.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TelegramCloudGalleryPreviewSupportTest {
    @Test
    fun supportedImageExtensionIsAcceptedBeforeDownload() {
        assertNull(telegramCloudPreviewUnsupportedReason("holiday.JPG", "application/octet-stream"))
    }

    @Test
    fun supportedImageMimeTypeIsAcceptedWithoutExtension() {
        assertNull(telegramCloudPreviewUnsupportedReason("holiday", "image/jpeg"))
    }

    @Test
    fun supportedPdfIsAcceptedByExtension() {
        assertNull(telegramCloudPreviewUnsupportedReason("report.pdf", "application/octet-stream"))
    }

    @Test
    fun unsupportedFileTypeExplainsThatItWasNotDownloaded() {
        val reason = telegramCloudPreviewUnsupportedReason("archive.zip", "application/zip")
        assertEquals(
            "This file type (application/zip) cannot be previewed inside Habib Storage. It was not downloaded. Use Save to Phone to open it with another app.",
            reason
        )
    }
}
