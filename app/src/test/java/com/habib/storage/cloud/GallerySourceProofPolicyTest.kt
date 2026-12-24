package com.habib.storage.cloud

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GallerySourceProofPolicyTest {
    @Test
    fun removingOriginalClearsProofSoReusedMediaStoreLocationMustBeImportedAgain() {
        val uri = "content://media/external/images/media/42"
        val oldProofs = mapOf(GallerySourceProofPolicy.proofKey(uri) to "vault-file-id|encrypted-object-id|0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef")

        assertTrue(GallerySourceProofPolicy.hasProof(oldProofs, uri))

        val afterRemoval = GallerySourceProofPolicy.afterSourceRemoved(oldProofs, uri)

        assertFalse(GallerySourceProofPolicy.hasProof(afterRemoval, uri))
    }

    @Test
    fun unrelatedGalleryProofsRemainAvailableWhenOneOriginalIsRemoved() {
        val removedUri = "content://media/external/images/media/42"
        val otherUri = "content://media/external/images/media/43"
        val proofs = mapOf(
            GallerySourceProofPolicy.proofKey(removedUri) to "file-a|object-a|0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
            GallerySourceProofPolicy.proofKey(otherUri) to "file-b|object-b|abcdef0123456789abcdef0123456789abcdef0123456789abcdef0123456789"
        )

        val remaining = GallerySourceProofPolicy.afterSourceRemoved(proofs, removedUri)

        assertFalse(GallerySourceProofPolicy.hasProof(remaining, removedUri))
        assertTrue(GallerySourceProofPolicy.hasProof(remaining, otherUri))
    } 
    @Test
    fun legacyUriOnlyProofCannotAuthorizeADeletionAfterMediaStoreReusesItsId() {
        val uri = "content://media/external/images/media/42"
        val legacyProof = mapOf(
            GallerySourceProofPolicy.proofKey(uri) to "old-vault-file|old-encrypted-object"
        )

        assertFalse(GallerySourceProofPolicy.hasProof(legacyProof, uri))
    }

    @Test
    fun proofRequiresAWellFormedDeviceBoundContentFingerprint() {
        val uri = "content://media/external/images/media/42"
        val missingFingerprint = mapOf(
            GallerySourceProofPolicy.proofKey(uri) to "vault-file|encrypted-object|"
        )
        val malformedFingerprint = mapOf(
            GallerySourceProofPolicy.proofKey(uri) to "vault-file|encrypted-object|not-a-fingerprint"
        )

        assertFalse(GallerySourceProofPolicy.hasProof(missingFingerprint, uri))
        assertFalse(GallerySourceProofPolicy.hasProof(malformedFingerprint, uri))
    }

    @Test
    fun changedGalleryBytesDoNotMatchTheImportedFileFingerprint() {
        val imported = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
        val replacement = "abcdef0123456789abcdef0123456789abcdef0123456789abcdef0123456789"

        assertTrue(GallerySourceProofPolicy.matchesFingerprint(imported, imported))
        assertFalse(GallerySourceProofPolicy.matchesFingerprint(imported, replacement))
    }

    @Test
    fun malformedFingerprintsNeverAuthorizeADeletion() {
        assertFalse(GallerySourceProofPolicy.matchesFingerprint("old", "old"))
    }

}
