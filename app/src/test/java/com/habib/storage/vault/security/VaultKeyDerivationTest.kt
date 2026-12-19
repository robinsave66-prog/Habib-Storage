package com.habib.storage.vault.security

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VaultKeyDerivationTest {
    private val derivation = VaultKeyDerivation()

    @Test
    fun samePassphraseAndSaltDeriveSameKeyForRecovery() {
        val header = VaultKdfHeader(1, ByteArray(16) { (it + 1).toByte() })
        val first = derivation.deriveKey("correct horse battery staple".toCharArray(), header)
        val second = derivation.deriveKey("correct horse battery staple".toCharArray(), header)

        assertArrayEquals(first, second)
        assertEqualsKeyLength(first)
        first.fill(0)
        second.fill(0)
    }

    @Test
    fun differentPassphraseOrSaltDerivesDifferentKey() {
        val header = VaultKdfHeader(1, ByteArray(16) { (it + 1).toByte() })
        val otherSalt = VaultKdfHeader(1, ByteArray(16) { (it + 2).toByte() })
        val key = derivation.deriveKey("correct horse battery staple".toCharArray(), header)
        val wrongPasswordKey = derivation.deriveKey("incorrect horse battery staple".toCharArray(), header)
        val otherSaltKey = derivation.deriveKey("correct horse battery staple".toCharArray(), otherSalt)

        assertFalse(key.contentEquals(wrongPasswordKey))
        assertFalse(key.contentEquals(otherSaltKey))
        key.fill(0)
        wrongPasswordKey.fill(0)
        otherSaltKey.fill(0)
    }

    @Test
    fun newHeadersUseFreshRandomSalts() {
        val first = derivation.createHeader()
        val second = derivation.createHeader()

        assertNotEquals(first.salt.toList(), second.salt.toList())
        assertTrue(first.salt.size == VaultKdfHeader.SALT_LENGTH_BYTES)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsPassphraseShorterThanSixCharacters() {
        derivation.deriveKey("12345".toCharArray(), derivation.createHeader())
    }

    @Test
    fun acceptsSixCharacterPassphrase() {
        val key = derivation.deriveKey("123456".toCharArray(), derivation.createHeader())
        assertEqualsKeyLength(key)
        key.fill(0)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsUnsupportedHeaderVersion() {
        VaultKdfHeader(99, ByteArray(16))
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsMalformedSalt() {
        VaultKdfHeader(1, ByteArray(8))
    }

    private fun assertEqualsKeyLength(key: ByteArray) {
        assertTrue(key.size == VaultKeyDerivation.KEY_LENGTH_BYTES)
    }
}
