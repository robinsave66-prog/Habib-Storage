package com.habib.storage.cloud

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GallerySourceProofPolicyTest {
    @Test
    fun removingOriginalClearsProofSoReusedMediaStoreLocationMustBeImportedAgain() {
        val uri = "content://media/external/images/media/42"
        val oldProofs = mapOf(GallerySourceProofPolicy.proofKey(uri) to "vault-file-id|encrypted-object-id")

        assertTrue(GallerySourceProofPolicy.hasProof(oldProofs, uri))

        val afterRemoval = GallerySourceProofPolicy.afterSourceRemoved(oldProofs, uri)

        assertFalse(GallerySourceProofPolicy.hasProof(afterRemoval, uri))
    }

    @Test
    fun unrelatedGalleryProofsRemainAvailableWhenOneOriginalIsRemoved() {
        val removedUri = "content://media/external/images/media/42"
        val otherUri = "content://media/external/images/media/43"
        val proofs = mapOf(
            GallerySourceProofPolicy.proofKey(removedUri) to "file-a|object-a",
            GallerySourceProofPolicy.proofKey(otherUri) to "file-b|object-b"
        )

        val remaining = GallerySourceProofPolicy.afterSourceRemoved(proofs, removedUri)

        assertFalse(GallerySourceProofPolicy.hasProof(remaining, removedUri))
        assertTrue(GallerySourceProofPolicy.hasProof(remaining, otherUri))
    }
}
