package com.habib.storage.vault

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

class VaultFileCryptoTest {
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
        corrupted[121] = (corrupted[121].toInt() xor 0x40).toByte()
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
