package com.habib.storage.vault

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files

/** Locks the on-disk catalogue compatibility contract before its persistence backend changes. */
class VaultCatalogLegacyCompatibilityTest {
    @Test
    fun readsEveryPreviouslySupportedCatalogueFormatVersion() {
        val directory = Files.createTempDirectory("habib-catalog-legacy").toFile()
        try {
            for (version in 1..5) {
                val file = File(directory, "catalog-v$version.enc")
                val password = "legacy catalogue compatibility password".toCharArray()
                val plaintext = encodeLegacyCatalogue(version)
                try {
                    FileOutputStream(file).use { output ->
                        VaultFileCrypto().encrypt(ByteArrayInputStream(plaintext), output, password)
                    }
                } finally {
                    plaintext.fill(0)
                    password.fill('\\u0000')
                }

                val restored = EncryptedVaultCatalogStore(file)
                    .load("legacy catalogue compatibility password".toCharArray())

                assertEquals("legacy-id", restored.files.single().fileId)
                assertEquals("legacy-encrypted-name", restored.files.single().encryptedName)
                assertEquals(123L, restored.files.single().createdAtEpochMillis)
                assertEquals(10L, restored.files.single().originalSizeBytes)
                assertEquals(20L, restored.files.single().encryptedObjectSizeBytes)
                assertEquals(VaultCatalog.DEFAULT_FOLDERS, restored.folders)
                assertTrue(restored.uploadsAllowed)
                assertEquals(null, restored.files.single().automaticEnrollmentGenerationAtAdd)
                assertEquals(null, restored.files.single().localEncryptedObjectId)
            }
        } finally {
            directory.deleteRecursively()
        }
    }

    private fun encodeLegacyCatalogue(version: Int): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { output ->
            output.writeInt(0x48424331) // HBC1
            output.writeInt(version)
            output.writeInt(1)
            output.writeString("legacy-id")
            output.writeString("legacy-encrypted-name")
            output.writeNullableString(null)
            output.writeNullableString(null)
            output.writeLong(123L)
            output.writeLong(10L)
            output.writeLong(20L)
            output.writeBoolean(false) // no content fingerprint
            output.writeInt(0) // no remote destinations
            if (version >= 2) output.writeBoolean(false) // no automatic enrollment generation
            if (version >= 3) output.writeBoolean(false) // no local encrypted object ID
            if (version >= 4) {
                output.writeInt(VaultCatalog.DEFAULT_FOLDERS.size)
                VaultCatalog.DEFAULT_FOLDERS.forEach { folder -> output.writeString(folder) }
            }
            if (version >= 5) output.writeBoolean(true)
        }
        return bytes.toByteArray()
    }

    private fun DataOutputStream.writeString(value: String) {
        val encoded = value.toByteArray(Charsets.UTF_8)
        writeInt(encoded.size)
        write(encoded)
    }

    private fun DataOutputStream.writeNullableString(value: String?) {
        writeBoolean(value != null)
        if (value != null) writeString(value)
    }
}
