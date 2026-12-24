package com.habib.storage

/** Pure navigation and queue-retention decisions shared by Upload Manager screens. */
internal object UploadNavigationPolicy {
    fun shouldShowNavigationWarning(uploadInProgress: Boolean): Boolean = uploadInProgress

    fun shouldShowLeaveConfirmation(uploading: Boolean): Boolean = uploading

    fun <T> remainingItemsAfterSuccessfulUploads(
        selectedItems: List<T>,
        wasSuccessfullyUploaded: (T) -> Boolean
    ): List<T> = selectedItems.filterNot(wasSuccessfullyUploaded)
}
