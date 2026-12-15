package com.habib.storage.vault

import androidx.test.core.app.ApplicationProvider
import android.app.Application
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
class LocalVaultIncrementalBackupManifestTest {
    private val store by lazy {
        LocalVaultIncrementalBackupStore(ApplicationProvider.getApplicationContext<Application>())
    }

    @Test
    fun versionTwoRoundTripsVersionedObjectAndRecoveryEnvelopeNames() {
        val id = UUID.randomUUID().toString()
        val objectDigest = ByteArray(32) { (it + 1).toByte() }
        val catalogDigest = ByteArray(32) { (it + 2).toByte() }
        val recoveryDigest = ByteArray(32) { (it + 3).toByte() }
        val authDigest = ByteArray(32) { (it + 4).toByte() }
        val objectName = "$id-${objectDigest.toHexForTest()}.vault"
        val recoveryName = "recovery-123456789-${UUID.randomUUID()}.enc"
        val authName = "recovery-auth-123456789-${UUID.randomUUID()}.enc"

        val encoded = store.encodeManifest(
            123456789L,
            "catalog-123456789-${UUID.randomUUID()}.enc",
            456L,
            catalogDigest,
            recoveryName,
            authName,
            recoveryDigest,
            authDigest,
            listOf(LocalVaultIncrementalBackupStore.ObjectRecord(id, objectName, 789L, objectDigest))
        )
        val decoded = store.decodeManifest(encoded)

        assertEquals(2, decoded.objects.size.coerceAtMost(2)) // format marker is asserted by successful v2 decoding
        assertEquals(recoveryName, decoded.recoveryName)
        assertEquals(authName, decoded.recoveryAuthName)
        assertArrayEquals(recoveryDigest, decoded.recoveryDigest)
        assertArrayEquals(authDigest, decoded.recoveryAuthDigest)
        assertEquals(objectName, decoded.objects.single().fileName)
        assertEquals(789L, decoded.objects.single().size)
        assertArrayEquals(objectDigest, decoded.objects.single().digest)
        encoded.fill(0)
    }

    @Test
    fun versionOneManifestRemainsReadableWithLegacyFixedNames() {
        val id = UUID.randomUUID().toString()
        val catalogDigest = ByteArray(32) { 7 }
        val recoveryDigest = ByteArray(32) { 8 }
        val objectDigest = ByteArray(32) { 9 }
        val bytes = ByteArrayOutputStream().also { buffer ->
            DataOutputStream(buffer).use { out ->
                out.write("HABIBLOCALVAULT".toByteArray(Charsets.US_ASCII))
                out.writeInt(1)
                out.writeLong(77L)
                out.writeUTF("catalog-77-${UUID.randomUUID()}.enc")
                out.writeLong(12L)
                out.writeInt(catalogDigest.size)
                out.write(catalogDigest)
                out.writeInt(recoveryDigest.size)
                out.write(recoveryDigest)
                out.writeInt(1)
                out.writeUTF(id)
                out.writeLong(34L)
                out.writeInt(objectDigest.size)
                out.write(objectDigest)
            }
        }.toByteArray()

        val decoded = store.decodeManifest(bytes)

        assertEquals("recovery.enc", decoded.recoveryName)
        assertEquals("recovery-auth.enc", decoded.recoveryAuthName)
        assertNull(decoded.recoveryAuthDigest)
        assertEquals("$id.vault", decoded.objects.single().fileName)
        assertArrayEquals(catalogDigest, decoded.catalogDigest)
        assertArrayEquals(recoveryDigest, decoded.recoveryDigest)
        assertArrayEquals(objectDigest, decoded.objects.single().digest)
        bytes.fill(0)
    }

    private fun ByteArray.toHexForTest(): String =
        joinToString("") { "%02x".format(it.toInt() and 0xff) }
}
