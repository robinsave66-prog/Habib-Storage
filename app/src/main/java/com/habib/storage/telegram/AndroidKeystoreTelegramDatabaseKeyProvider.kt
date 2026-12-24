package com.habib.storage.telegram

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Stores one random TDLib database key per Telegram account.
 * The wrapping key is non-exportable in Android Keystore; only authenticated
 * ciphertext is persisted in app-private storage. Missing key material fails closed.
 */
class AndroidKeystoreTelegramDatabaseKeyProvider(
    context: Context,
    private val secureRandom: SecureRandom = SecureRandom()
) : TelegramDatabaseKeyProvider {

    private val appContext = context.applicationContext

    override fun getOrCreateKey(accountId: String): ByteArray {
        validateAccountId(accountId)
        return synchronized(lockFor(accountId)) {
            val keyFile = wrappedKeyFile(accountId)
            val atomicFile = AtomicFile(keyFile)
            val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            val alias = keyAlias(accountId)

            if (keyFile.exists()) {
                val wrappingKey = keyStore.getKey(alias, null) as? SecretKey
                    ?: throw IllegalStateException(
                        "Telegram encryption key for this account is unavailable in Android Keystore."
                    )
                return@synchronized decryptWrappedKey(atomicFile.readFully(), wrappingKey, accountId)
            }

            check(!hasExistingDatabase(accountId)) {
                "Telegram database exists but its encrypted key record is missing; refusing to replace the key."
            }

            val wrappingKey = (keyStore.getKey(alias, null) as? SecretKey)
                ?: generateWrappingKey(alias)
            val databaseKey = ByteArray(DATABASE_KEY_LENGTH).also(secureRandom::nextBytes)
            try {
                val wrapped = encryptDatabaseKey(databaseKey, wrappingKey, accountId)
                try {
                    atomicWrite(atomicFile, wrapped)
                } finally {
                    wrapped.fill(0)
                }
                databaseKey.copyOf()
            } finally {
                databaseKey.fill(0)
            }
        }
    }

    fun removeKey(accountId: String): Boolean {
        validateAccountId(accountId)
        return synchronized(lockFor(accountId)) {
            val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            val alias = keyAlias(accountId)
            if (keyStore.containsAlias(alias)) keyStore.deleteEntry(alias)
            val file = wrappedKeyFile(accountId)
            !file.exists() || file.delete()
        }
    }

    private fun generateWrappingKey(alias: String): SecretKey {
        val generator = KeyGenerator.getInstance("AES", ANDROID_KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(
                alias,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setKeySize(256)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true)
                .build()
        )
        return generator.generateKey()
    }

    private fun encryptDatabaseKey(
        databaseKey: ByteArray,
        wrappingKey: SecretKey,
        accountId: String
    ): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, wrappingKey)
        val aad = associatedData(accountId)
        val ciphertext = try {
            cipher.updateAAD(aad)
            cipher.doFinal(databaseKey)
        } finally {
            aad.fill(0)
        }
        val nonce = cipher.iv
        require(nonce.size == GCM_NONCE_LENGTH) { "Unexpected Android Keystore nonce length." }
        return try {
            ByteArrayOutputStream().use { bytes ->
                DataOutputStream(bytes).use { output ->
                    output.writeInt(FILE_VERSION)
                    output.writeInt(nonce.size)
                    output.write(nonce)
                    output.writeInt(ciphertext.size)
                    output.write(ciphertext)
                }
                bytes.toByteArray()
            }
        } finally {
            nonce.fill(0)
            ciphertext.fill(0)
        }
    }

    private fun decryptWrappedKey(
        record: ByteArray,
        wrappingKey: SecretKey,
        accountId: String
    ): ByteArray {
        try {
            DataInputStream(ByteArrayInputStream(record)).use { input ->
                require(input.readInt() == FILE_VERSION) { "Unsupported Telegram key record version." }
                val nonceLength = input.readInt()
                require(nonceLength == GCM_NONCE_LENGTH) { "Invalid Telegram key record nonce." }
                val nonce = ByteArray(nonceLength).also(input::readFully)
                val ciphertextLength = input.readInt()
                require(ciphertextLength == DATABASE_KEY_LENGTH + GCM_TAG_LENGTH) {
                    "Invalid Telegram encrypted key length."
                }
                val ciphertext = ByteArray(ciphertextLength).also(input::readFully)
                try {
                    require(input.read() == -1) { "Unexpected data in Telegram key record." }
                    val cipher = Cipher.getInstance(TRANSFORMATION)
                    cipher.init(Cipher.DECRYPT_MODE, wrappingKey, GCMParameterSpec(GCM_TAG_LENGTH * 8, nonce))
                    val aad = associatedData(accountId)
                    try {
                        cipher.updateAAD(aad)
                        return cipher.doFinal(ciphertext).also {
                            require(it.size == DATABASE_KEY_LENGTH) {
                                it.fill(0)
                                "Invalid Telegram database key length."
                            }
                        }
                    } finally {
                        aad.fill(0)
                    }
                } finally {
                    nonce.fill(0)
                    ciphertext.fill(0)
                }
            }
        } finally {
            record.fill(0)
        }
    }

    private fun atomicWrite(file: AtomicFile, contents: ByteArray) {
        val output = file.startWrite()
        try {
            output.write(contents)
            output.flush()
            output.fd.sync()
            file.finishWrite(output)
        } catch (error: Exception) {
            file.failWrite(output)
            throw error
        }
    }

    private fun wrappedKeyFile(accountId: String): File {
        val directory = File(appContext.filesDir, KEY_DIRECTORY).canonicalFile
        val root = appContext.filesDir.canonicalFile
        require(directory.path.startsWith(root.path + File.separator)) {
            "Telegram key directory escaped app-private storage."
        }
        check(directory.mkdirs() || directory.isDirectory) {
            "Could not create Telegram key storage directory."
        }
        return File(directory, "$accountId.bin")
    }

    private fun hasExistingDatabase(accountId: String): Boolean {
        val database = File(appContext.filesDir, "telegram/$accountId/database").canonicalFile
        val rootPrefix = appContext.filesDir.canonicalPath + File.separator
        require(database.path.startsWith(rootPrefix)) { "Invalid Telegram database path." }
        return database.exists() && database.listFiles()?.isNotEmpty() == true
    }

    private fun associatedData(accountId: String): ByteArray =
        "$KEY_CONTEXT:$accountId".toByteArray(Charsets.UTF_8)

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val KEY_DIRECTORY = "telegram-key-material"
        private const val FILE_VERSION = 1
        private const val DATABASE_KEY_LENGTH = 32
        private const val GCM_NONCE_LENGTH = 12
        private const val GCM_TAG_LENGTH = 16
        private const val KEY_CONTEXT = "HabibStorage/TelegramDatabaseKey/v1"

        private val accountLocks = HashMap<String, Any>()

        internal fun validateAccountId(accountId: String) {
            require(accountId.matches(
                Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")
            )) { "Telegram database key requires a valid cloud account UUID." }
        }

        internal fun keyAlias(accountId: String): String {
            validateAccountId(accountId)
            return "habib_storage_tg_db_${accountId.replace("-", "").lowercase()}_v1"
        }

        private fun lockFor(accountId: String): Any = synchronized(accountLocks) {
            accountLocks.getOrPut(accountId) { Any() }
        }
    }
}
