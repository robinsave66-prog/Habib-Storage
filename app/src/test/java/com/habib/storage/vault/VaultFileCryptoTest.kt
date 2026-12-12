package com.habib.storage.vault

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

class VaultFileCryptoTest {
    @Test
    fun supportsEmptyAndExactChunkBoundaryFilesAndRejectsTruncationOrTrailingBytes() {
        val crypto = VaultFileCrypto()
        val password = "a sufficiently long vault passphrase".toCharArray()
        val emptyEncrypted = ByteArrayOutputStream()
        crypto.encrypt(ByteArrayInputStream(byteArrayOf()), emptyEncrypted, password)
        val emptyCiphertext = emptyEncrypted.toByteArray()
        val emptyPlaintext = ByteArrayOutputStream()
        crypto.decrypt(
            ByteArrayInputStream(emptyCiphertext), emptyPlaintext,
            "a sufficiently long vault passphrase".toCharArray()
        )
        assertArrayEquals(byteArrayOf(), emptyPlaintext.toByteArray())

        val exact = ByteArray(1024 * 1024) { (it * 7).toByte() }
        val exactEncrypted = ByteArrayOutputStream()
        crypto.encrypt(
            ByteArrayInputStream(exact), exactEncrypted,
            "a sufficiently long vault passphrase".toCharArray()
        )
        val exactCiphertext = exactEncrypted.toByteArray()
        val exactPlaintext = ByteArrayOutputStream()
        crypto.decrypt(
            ByteArrayInputStream(exactCiphertext), exactPlaintext,
            "a sufficiently long vault passphrase".toCharArray()
        )
        assertArrayEquals(exact, exactPlaintext.toByteArray())

        assertThrows(Exception::class.java) {
            crypto.decrypt(
                ByteArrayInputStream(exactCiphertext.copyOf(exactCiphertext.size - 5)),
                ByteArrayOutputStream(),
                "a sufficiently long vault passphrase".toCharArray()
            )
        }
        assertThrows(Exception::class.java) {
            crypto.decrypt(
                ByteArrayInputStream(exactCiphertext + byteArrayOf(1)),
                ByteArrayOutputStream(),
                "a sufficiently long vault passphrase".toCharArray()
            )
        }
        exact.fill(0)
        exactCiphertext.fill(0)
        emptyCiphertext.fill(0)
    }

    @Test
    fun streamsMultipleChunksAndRejectsWrongPasswordOrTampering() {
        val crypto = VaultFileCrypto()
        val original = ByteArray(1024 * 1024 + 37) { index -> (index * 31).toByte() }
        val encryptedOutput = ByteArrayOutputStream()

        crypto.encrypt(
            ByteArrayInputStream(original),
            encryptedOutput,
            "correct horse battery staple".toCharArray()
        )
        val encrypted = encryptedOutput.toByteArray()

        val decryptedOutput = ByteArrayOutputStream()
        crypto.decrypt(
            ByteArrayInputStream(encrypted),
            decryptedOutput,
            "correct horse battery staple".toCharArray()
        )
        assertArrayEquals(original, decryptedOutput.toByteArray())

        assertThrows(Exception::class.java) {
            crypto.decrypt(
                ByteArrayInputStream(encrypted),
                ByteArrayOutputStream(),
                "incorrect horse battery staple".toCharArray()
            )
        }

        // Header is 116 bytes; alter the first chunk's authenticated ciphertext.
        val corrupted = encrypted.copyOf()
        corrupted[125] = (corrupted[121].toInt() xor 0x40).toByte()
        assertThrows(Exception::class.java) {
            crypto.decrypt(
                ByteArrayInputStream(corrupted),
                ByteArrayOutputStream(),
                "correct horse battery staple".toCharArray()
            )
        }

        original.fill(0)
        encrypted.fill(0)
        corrupted.fill(0)
    }
}
