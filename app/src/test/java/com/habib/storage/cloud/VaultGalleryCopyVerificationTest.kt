package com.habib.storage.cloud

import java.io.ByteArrayOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VaultGalleryCopyVerificationTest {
    @Test
    fun pendingMediaStoreSizeZeroDoesNotBlockCountVerifiedCopyOrMovePath() {
        val plaintext = "authenticated gallery bytes".toByteArray()
        val galleryBytes = ByteArrayOutputStream()
        var published = false
        var sizeWasReadAfterPublish = false
        var deleted = false

        val written = VaultGalleryCopyVerification.copyAndPublish(
            expectedSizeBytes = plaintext.size.toLong(),
            openDestination = { galleryBytes },
            decrypt = { output -> output.write(plaintext) },
            publish = { published = true },
            publishedSizeBytes = {
                sizeWasReadAfterPublish = published
                0L // MediaStore may report zero until its index catches up.
            },
            deleteGalleryCopy = { deleted = true }
        )

        assertEquals(plaintext.size.toLong(), written)
        assertArrayEquals(plaintext, galleryBytes.toByteArray())
        assertTrue(published)
        assertTrue(sizeWasReadAfterPublish)
        assertFalse(deleted)
    }

    @Test
    fun fewerDecryptedBytesFailBeforePublishAndDeleteGalleryCopy() {
        val expectedPlaintext = "complete authenticated content".toByteArray()
        val galleryBytes = ByteArrayOutputStream()
        val vaultOriginal = expectedPlaintext.copyOf()
        var published = false
        var deleted = false

        try {
            VaultGalleryCopyVerification.copyAndPublish(
                expectedSizeBytes = expectedPlaintext.size.toLong(),
                openDestination = { galleryBytes },
                decrypt = { output -> output.write(expectedPlaintext, 0, expectedPlaintext.size - 1) },
                publish = { published = true },
                publishedSizeBytes = { null },
                deleteGalleryCopy = { deleted = true }
            )
            throw AssertionError("A short decrypted output must fail verification.")
        } catch (expected: IllegalStateException) {
            assertTrue(expected.message.orEmpty().contains("size could not be verified"))
        }

        assertFalse(published)
        assertTrue(deleted)
        assertArrayEquals("The Vault original must remain untouched.".toByteArray(), vaultOriginal)
    }

    @Test
    fun positivePublishedSizeMismatchDeletesGalleryCopyAndKeepsVaultOriginal() {
        val plaintext = "verified plaintext".toByteArray()
        val galleryBytes = ByteArrayOutputStream()
        val vaultOriginal = plaintext.copyOf()
        var published = false
        var deleted = false

        try {
            VaultGalleryCopyVerification.copyAndPublish(
                expectedSizeBytes = plaintext.size.toLong(),
                openDestination = { galleryBytes },
                decrypt = { output -> output.write(plaintext) },
                publish = { published = true },
                publishedSizeBytes = { plaintext.size.toLong() + 1L },
                deleteGalleryCopy = { deleted = true }
            )
            throw AssertionError("A positive post-publish SIZE mismatch must fail.")
        } catch (expected: IllegalStateException) {
            assertTrue(expected.message.orEmpty().contains("size could not be verified"))
        }

        assertTrue(published)
        assertTrue(deleted)
        assertArrayEquals("The Vault original must remain untouched.".toByteArray(), vaultOriginal)
    }
}
