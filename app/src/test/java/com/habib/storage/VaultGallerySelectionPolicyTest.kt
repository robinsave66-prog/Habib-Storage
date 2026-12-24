package com.habib.storage

import org.junit.Assert.assertEquals
import org.junit.Test

class VaultGallerySelectionPolicyTest {
    private data class GalleryItem(
        val key: String,
        val album: String,
        val uri: String
    )

    @Test
    fun keepsVaultImportSelectionWhenNavigatingBetweenAlbums() {
        val selected = setOf("camera-2", "downloads-1")

        assertEquals(
            selected,
            VaultGallerySelectionPolicy.selectionAfterAlbumNavigation(
                selected,
                preserveForVaultImport = true
            )
        )
        assertEquals(
            emptySet<String>(),
            VaultGallerySelectionPolicy.selectionAfterAlbumNavigation(
                selected,
                preserveForVaultImport = false
            )
        )
    }

    @Test
    fun combinesSelectionsFromDifferentAlbumsIntoOneVaultImportBatch() {
        val media = listOf(
            GalleryItem("camera-1", "Camera", "content://media/camera-1"),
            GalleryItem("camera-2", "Camera", "content://media/camera-2"),
            GalleryItem("downloads-1", "Downloads", "content://media/downloads-1")
        )

        val selected = VaultGallerySelectionPolicy.selectByKey(
            items = media,
            selectedKeys = setOf("camera-2", "downloads-1")
        ) { it.key }

        assertEquals(listOf("Camera", "Downloads"), selected.map { it.album })
        assertEquals(
            listOf("content://media/camera-2", "content://media/downloads-1"),
            selected.map { it.uri }
        )
    }
}
