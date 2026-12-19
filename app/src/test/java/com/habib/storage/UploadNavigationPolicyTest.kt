package com.habib.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UploadNavigationPolicyTest {
    @Test
    fun navigationWarningIsRequestedOnlyWhileUploadIsInProgress() {
        assertTrue(UploadNavigationPolicy.shouldShowNavigationWarning(true))
        assertFalse(UploadNavigationPolicy.shouldShowNavigationWarning(false))
    }

    @Test
    fun leaveConfirmationIsRequestedOnlyWhileUploadIsRunning() {
        assertTrue(UploadNavigationPolicy.shouldShowLeaveConfirmation(true))
        assertFalse(UploadNavigationPolicy.shouldShowLeaveConfirmation(false))
    }

    @Test
    fun keepsUnfinishedFilesInTheirOriginalOrderAfterPartialUpload() {
        val selected = listOf("photo.jpg", "video.mp4", "notes.pdf")
        val remaining = UploadNavigationPolicy.remainingItemsAfterSuccessfulUploads(selected) {
            it == "photo.jpg"
        }
        assertEquals(listOf("video.mp4", "notes.pdf"), remaining)
    }

    @Test
    fun keepsEverySelectedFileWhenNothingWasSuccessfullyUploaded() {
        val selected = listOf("photo.jpg", "video.mp4")
        assertEquals(
            selected,
            UploadNavigationPolicy.remainingItemsAfterSuccessfulUploads(selected) { false }
        )
    }

    @Test
    fun clearsQueueWhenEverySelectedFileWasSuccessfullyUploaded() {
        val selected = listOf("photo.jpg", "video.mp4")
        assertTrue(
            UploadNavigationPolicy.remainingItemsAfterSuccessfulUploads(selected) { true }.isEmpty()
        )
    }
}
