package com.habib.storage.cloud

import java.io.OutputStream

/**
 * Verifies an Android 10+ Gallery export before and after publishing it.
 *
 * The plaintext byte count is authoritative while MediaStore rows are pending;
 * a post-publish SIZE value is only an additional check when the OEM reports
 * a positive value.
 */
internal object VaultGalleryCopyVerification {
    private const val SIZE_MISMATCH =
        "The Gallery copy size could not be verified; the Vault original was kept."

    fun copyAndPublish(
        expectedSizeBytes: Long,
        openDestination: () -> OutputStream,
        decrypt: (OutputStream) -> Unit,
        publish: () -> Unit,
        publishedSizeBytes: () -> Long?,
        deleteGalleryCopy: () -> Unit
    ): Long {
        try {
            require(expectedSizeBytes >= 0L) { "The Vault catalogue contains an invalid original size." }
            val writtenBytes = openDestination().use { destination ->
                val counting = CountingOutputStream(destination)
                decrypt(counting)
                counting.flush()
                counting.bytesWritten
            }
            check(writtenBytes == expectedSizeBytes) { SIZE_MISMATCH }

            // Do not query MediaStore while IS_PENDING is still set. Some OEMs
            // expose SIZE as zero/null until after the row has been published.
            publish()

            val publishedSize = publishedSizeBytes()
            if (publishedSize != null && publishedSize > 0L && publishedSize != expectedSizeBytes) {
                throw IllegalStateException(SIZE_MISMATCH)
            }
            return writtenBytes
        } catch (failure: Exception) {
            runCatching { deleteGalleryCopy() }
            throw failure
        }
    }

    private class CountingOutputStream(
        private val destination: OutputStream
    ) : OutputStream() {
        var bytesWritten: Long = 0L
            private set

        override fun write(value: Int) {
            destination.write(value)
            bytesWritten += 1L
        }

        override fun write(buffer: ByteArray, offset: Int, length: Int) {
            destination.write(buffer, offset, length)
            bytesWritten += length.toLong()
        }

        override fun flush() {
            destination.flush()
        }
    }
}
