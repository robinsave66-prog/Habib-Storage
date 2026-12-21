package com.habib.storage.vault

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.FileInputStream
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
                    password.fill('\u0000')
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

    @Test
    fun legacyCatalogueIdentityIsMigratedAndRemainsStableAcrossLoads() {
        val directory = Files.createTempDirectory("habib-catalog-identity-migration").toFile()
        try {
            val file = File(directory, "catalog-v5.enc")
            val plaintext = encodeLegacyCatalogue(version = 5)
            try {
                FileOutputStream(file).use { output ->
                    VaultFileCrypto().encrypt(ByteArrayInputStream(plaintext), output, "legacy identity migration password".toCharArray())
                }
            } finally {
                plaintext.fill(0)
            }

            val store = EncryptedVaultCatalogStore(file)
            val first = store.load("legacy identity migration password".toCharArray())
            val second = store.load("legacy identity migration password".toCharArray())

            assertEquals(first.vaultId, second.vaultId)
            val decrypted = WipingByteArrayOutputStream()
            try {
                FileInputStream(file).use { input ->
                    VaultFileCrypto().decrypt(input, decrypted, "legacy identity migration password".toCharArray())
                }
                val migratedBytes = decrypted.copyBytes()
                try {
                    assertFalse(VaultCatalogCodec.needsIdentityMigration(migratedBytes))
                } finally {
                    migratedBytes.fill(0)
                }
            } finally {
                decrypted.wipe()
            }
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun restoresRequiredFoldersForFormatFourCataloguesWithoutDroppingCustomFoldersOrFiles() {
        val directory = Files.createTempDirectory("habib-catalog-v4-partial-folders").toFile()
        try {
            val file = File(directory, "catalog-v4-partial.enc")
            val password = "legacy partial folders compatibility password".toCharArray()
            val customFolders = listOf("Trips", "Trips/Family")
            val plaintext = encodeLegacyCatalogue(
                version = 4,
                folders = customFolders,
                encryptedFolder = "Trips/Family"
            )
            try {
                FileOutputStream(file).use { output ->
                    VaultFileCrypto().encrypt(ByteArrayInputStream(plaintext), output, password)
                }
            } finally {
                plaintext.fill(0)
                password.fill('\u0000')
            }

            val restored = EncryptedVaultCatalogStore(file)
                .load("legacy partial folders compatibility password".toCharArray())

            assertEquals("legacy-id", restored.files.single().fileId)
            assertEquals("Trips/Family", restored.files.single().encryptedFolder)
            assertEquals(customFolders + VaultCatalog.DEFAULT_FOLDERS, restored.folders)
        } finally {
            directory.deleteRecursively()
        }
    }

    private fun encodeLegacyCatalogue(
        version: Int,
        folders: List<String> = VaultCatalog.DEFAULT_FOLDERS,
        encryptedFolder: String? = null
    ): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { output ->
            output.writeInt(0x48424331) // HBC1
            output.writeInt(version)
            output.writeInt(1)
            output.writeString("legacy-id")
            output.writeString("legacy-encrypted-name")
            output.writeNullableString(encryptedFolder)
            output.writeNullableString(null)
            output.writeLong(123L)
            output.writeLong(10L)
            output.writeLong(20L)
            output.writeBoolean(false) // no content fingerprint
            output.writeInt(0) // no remote destinations
            if (version >= 2) output.writeBoolean(false) // no automatic enrollment generation
            if (version >= 3) output.writeBoolean(false) // no local encrypted object ID
            if (version >= 4) {
                output.writeInt(folders.size)
                folders.forEach { folder -> output.writeString(folder) }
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
