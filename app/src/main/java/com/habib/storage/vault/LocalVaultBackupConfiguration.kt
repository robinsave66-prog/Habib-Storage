package com.habib.storage.vault

import android.content.Context
import android.net.Uri
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.nio.charset.StandardCharsets
import java.nio.CharBuffer
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Device-local setup for the Original Vault incremental backup.
 *
 * The selected SAF tree and the encrypted worker credential live in app-private
 * preferences. The recovery code is generated once per backup set and is also
 * protected by Android Keystore on this device; the backup itself contains the
 * independently encrypted recovery envelope needed after Data Clear.
 */
internal class LocalVaultBackupConfiguration(context: Context) {
    data class Credentials(val vaultPassphrase: CharArray, val recoveryCode: CharArray)
    data class Setup(val treeUri: Uri, val credentials: Credentials)

    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)

    @Synchronized
    fun configure(treeUri: Uri, vaultPassphrase: CharArray): String {
        require(LocalVaultBackupLocationPolicy.isPhoneLocalTree(treeUri)) {
            "Choose a folder in this phone's local Internal storage or SD card. Cloud providers are not supported."
        }
        require(vaultPassphrase.size in 6..128) { "Vault password is invalid." }
        if (isConfigured() && treeUri() == treeUri) {
            val existing = credentials()
                ?: throw IllegalStateException("Existing local backup credentials are unavailable. Choose a new phone-local folder.")
            val samePassword = existing.vaultPassphrase.contentEquals(vaultPassphrase)
            val existingCode = existing.recoveryCode.concatToString()
            existing.vaultPassphrase.fill('\u0000')
            existing.recoveryCode.fill('\u0000')
            vaultPassphrase.fill('\u0000')
            require(samePassword) {
                "This folder already contains a backup set for a different Vault password. Choose a new phone-local folder."
            }
            return existingCode
        }
        val hasExistingBackup = try {
            LocalVaultIncrementalBackupStore(app).hasExistingBackupContent(treeUri)
        } catch (failure: Exception) {
            vaultPassphrase.fill('\u0000')
            throw failure
        }
        if (!LocalVaultBackupFolderReusePolicy.canStartFreshSetup(hasExistingBackup)) {
            vaultPassphrase.fill('\u0000')
            throw IllegalStateException(
                "This folder already contains a Local Vault backup. A new Vault cannot use the same folder because it could hide the previous recovery set. Restore the existing backup first or choose a different folder. Existing backup files were not changed."
            )
        }
        val recoveryCode = createRecoveryCode()
        val encodedPassword = StandardCharsets.UTF_8.encode(CharBuffer.wrap(vaultPassphrase))
        val passBytes = ByteArray(encodedPassword.remaining()).also { encodedPassword.get(it) }
        val codeBytes = recoveryCode.toByteArray(StandardCharsets.US_ASCII)
        try {
            val encryptedPass = encrypt(passBytes)
            val encryptedCode = encrypt(codeBytes)
            check(prefs.edit()
                .putString(KEY_TREE, treeUri.toString())
                .putString(KEY_PASSWORD, encryptedPass)
                .putString(KEY_RECOVERY, encryptedCode)
                .putBoolean(KEY_ENABLED, true)
                .putBoolean(KEY_FORCE_RECOVERY_REFRESH, true)
                .commit()) { "Could not save local backup settings." }
            return recoveryCode
        } finally {
            passBytes.fill(0)
            if (encodedPassword.hasArray()) encodedPassword.array().fill(0)
            codeBytes.fill(0)
            vaultPassphrase.fill('\u0000')
        }
    }

    @Synchronized
    fun configureWithRecoveryCode(treeUri: Uri, vaultPassphrase: CharArray, recoveryCode: CharArray) {
        require(LocalVaultBackupLocationPolicy.isPhoneLocalTree(treeUri)) {
            "Choose a folder in this phone's local Internal storage or SD card. Cloud providers are not supported."
        }
        require(vaultPassphrase.size in 6..128 && recoveryCode.size == 32 &&
            recoveryCode.all { it in "0123456789abcdefABCDEF" }) {
            "Vault recovery credentials are invalid."
        }
        val vaultId: String
        try {
            vaultId = EncryptedVaultCatalogStore(
                java.io.File(app.noBackupFilesDir, "private_vault/catalog.enc"), VaultFileCrypto(), true
            ).load(vaultPassphrase.copyOf()).vaultId
            LocalVaultIncrementalBackupStore(app).claimBackupSetOwner(treeUri, vaultId, recoveryCode.copyOf())
        } catch (failure: Exception) {
            vaultPassphrase.fill('\u0000')
            recoveryCode.fill('\u0000')
            throw failure
        }
        val encodedPassword = StandardCharsets.UTF_8.encode(CharBuffer.wrap(vaultPassphrase))
        val passBytes = ByteArray(encodedPassword.remaining()).also { encodedPassword.get(it) }
        val codeBytes = ByteArray(recoveryCode.size) { recoveryCode[it].code.toByte() }
        try {
            check(prefs.edit()
                .putString(KEY_TREE, treeUri.toString())
                .putString(KEY_PASSWORD, encrypt(passBytes))
                .putString(KEY_RECOVERY, encrypt(codeBytes))
                .putBoolean(KEY_ENABLED, true)
                .putBoolean(KEY_FORCE_RECOVERY_REFRESH, false)
                .commit()) { "Could not save local backup settings." }
        } finally {
            passBytes.fill(0)
            if (encodedPassword.hasArray()) encodedPassword.array().fill(0)
            codeBytes.fill(0)
            vaultPassphrase.fill('\u0000')
            recoveryCode.fill('\u0000')
        }
    }

    /**
     * Re-establishes worker credentials only after a Vault restore has been verified.
     * This intentionally replaces stale device-local credentials without touching the
     * selected backup folder or any existing backup files.
     */
    @Synchronized
    fun configureAfterRestore(
        treeUri: Uri,
        vaultPassphrase: CharArray,
        restoredFromSelectedBackupFolder: Boolean = false
    ): String {
        require(LocalVaultBackupLocationPolicy.isPhoneLocalTree(treeUri)) {
            "Choose a folder in this phone's local Internal storage or SD card. Cloud providers are not supported."
        }
        require(vaultPassphrase.size in 6..128) { "Vault password is invalid." }
        val hasExistingBackup = try {
            LocalVaultIncrementalBackupStore(app).hasExistingBackupContent(treeUri)
        } catch (failure: Exception) {
            vaultPassphrase.fill('\u0000')
            throw failure
        }
        if (!LocalVaultBackupFolderReusePolicy.canReconnectAfterRestore(
                hasExistingBackupContent = hasExistingBackup,
                restoredFromThatFolder = restoredFromSelectedBackupFolder
            )) {
            vaultPassphrase.fill('\u0000')
            throw IllegalStateException(
                "This folder already contains a previous Vault backup. It cannot be reconnected to a restored or different Vault because the next backup could mix two Vaults and hide the old recovery path. Existing backup files were not changed. Cancel and restore the old backup from this folder, or choose a new empty folder."
            )
        }
        val recoveryCode = createRecoveryCode()
        if (restoredFromSelectedBackupFolder) {
            try {
                val vaultId = EncryptedVaultCatalogStore(
                    java.io.File(app.noBackupFilesDir, "private_vault/catalog.enc"), VaultFileCrypto(), true
                ).load(vaultPassphrase.copyOf()).vaultId
                LocalVaultIncrementalBackupStore(app).claimBackupSetOwner(treeUri, vaultId, recoveryCode.toCharArray())
            } catch (failure: Exception) {
                recoveryCode.fill(0.toChar())
                vaultPassphrase.fill(0.toChar())
                throw failure
            }
        }
        val encodedPassword = StandardCharsets.UTF_8.encode(CharBuffer.wrap(vaultPassphrase))
        val passBytes = ByteArray(encodedPassword.remaining()).also { encodedPassword.get(it) }
        val codeBytes = recoveryCode.toByteArray(StandardCharsets.US_ASCII)
        try {
            check(prefs.edit()
                .putString(KEY_TREE, treeUri.toString())
                .putString(KEY_PASSWORD, encrypt(passBytes))
                .putString(KEY_RECOVERY, encrypt(codeBytes))
                .putBoolean(KEY_ENABLED, true)
                .putBoolean(KEY_FORCE_RECOVERY_REFRESH, true)
                .commit()) { "Could not reconnect local backup credentials." }
            return recoveryCode
        } finally {
            passBytes.fill(0)
            if (encodedPassword.hasArray()) encodedPassword.array().fill(0)
            codeBytes.fill(0)
            vaultPassphrase.fill('\u0000')
        }
    }

    /**
     * Refreshes the device-protected worker password after a successful Original Vault
     * password rotation, without changing the selected local folder or Recovery Code.
     * The caller must invoke this only after the Vault migration has committed.
     */
    @Synchronized
    fun updateVaultPasswordAfterRotation(newPassphrase: CharArray) {
        if (!isConfigured()) {
            newPassphrase.fill('\u0000')
            return
        }
        require(newPassphrase.size in 6..128) { "Vault password is invalid." }
        val existing = credentials()
            ?: throw IllegalStateException("Local backup credentials are unavailable after password rotation.")
        val code = existing.recoveryCode
        existing.vaultPassphrase.fill('\u0000')
        val encoded = StandardCharsets.UTF_8.encode(CharBuffer.wrap(newPassphrase))
        val passBytes = ByteArray(encoded.remaining()).also { encoded.get(it) }
        try {
            val encryptedPass = encrypt(passBytes)
            check(prefs.edit().putString(KEY_PASSWORD, encryptedPass).commit()) {
                "Vault password changed, but the local backup credential could not be refreshed. Reconfigure local backup before relying on it."
            }
        } finally {
            passBytes.fill(0)
            if (encoded.hasArray()) encoded.array().fill(0)
            newPassphrase.fill('\u0000')
            code.fill('\u0000')
        }
    }

    @Synchronized
    fun credentials(): Credentials? {
        if (!prefs.getBoolean(KEY_ENABLED, false)) return null
        val pass = prefs.getString(KEY_PASSWORD, null) ?: return null
        val recovery = prefs.getString(KEY_RECOVERY, null) ?: return null
        val passBytes = decrypt(pass)
        var recoveryBytes: ByteArray? = null
        var password: CharArray? = null
        var code: CharArray? = null
        try {
            val decodedRecoveryBytes = decrypt(recovery)
            recoveryBytes = decodedRecoveryBytes
            val passChars = StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(passBytes))
            val decodedPassword = CharArray(passChars.remaining()).also { passChars.get(it) }
            password = decodedPassword
            if (passChars.hasArray()) passChars.array().fill('\u0000')
            val decodedCode = CharArray(decodedRecoveryBytes.size) { decodedRecoveryBytes[it].toInt().toChar() }
            code = decodedCode
            require(decodedPassword.size in 6..128 && decodedCode.size == 32) {
                "Local backup credentials are invalid."
            }
            val credentials = Credentials(decodedPassword, decodedCode)
            password = null
            code = null
            return credentials
        } finally {
            passBytes.fill(0)
            recoveryBytes?.fill(0)
            password?.fill('\u0000')
            code?.fill('\u0000')
        }
    }

    @Synchronized
    fun setup(): Setup? {
        val uri = treeUri() ?: return null
        val storedCredentials = credentials() ?: return null
        return Setup(uri, storedCredentials)
    }

    fun treeUri(): Uri? = prefs.getString(KEY_TREE, null)?.let(Uri::parse)

    fun isConfigured(): Boolean =
        prefs.getBoolean(KEY_ENABLED, false) && treeUri() != null

    /** True after a fresh setup until a generation containing its new recovery envelope is committed. */
    fun requiresRecoveryRefresh(): Boolean =
        prefs.getBoolean(KEY_FORCE_RECOVERY_REFRESH, false)

    @Synchronized
    fun markRecoveryRefreshComplete() {
        check(prefs.edit().putBoolean(KEY_FORCE_RECOVERY_REFRESH, false).commit()) {
            "Could not finalize local backup recovery credentials."
        }
    }

    @Synchronized
    fun clear() {
        check(prefs.edit().clear().commit()) { "Could not clear local backup settings." }
    }

    private fun encrypt(plain: ByteArray): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val encrypted = cipher.doFinal(plain)
        val combined = cipher.iv + encrypted
        return try { Base64.encodeToString(combined, Base64.NO_WRAP) }
        finally { combined.fill(0); encrypted.fill(0) }
    }

    private fun decrypt(encoded: String): ByteArray {
        val combined = Base64.decode(encoded, Base64.NO_WRAP)
        try {
            require(combined.size > IV_BYTES + 16) { "Local backup credential is corrupted." }
            val iv = combined.copyOfRange(0, IV_BYTES)
            val encrypted = combined.copyOfRange(IV_BYTES, combined.size)
            try {
                val cipher = Cipher.getInstance(TRANSFORMATION)
                cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(128, iv))
                return cipher.doFinal(encrypted)
            } finally {
                iv.fill(0)
                encrypted.fill(0)
            }
        } finally {
            combined.fill(0)
        }
    }

    private fun getOrCreateKey(): SecretKey {
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (keyStore.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true)
                .build()
        )
        return generator.generateKey()
    }

    private fun createRecoveryCode(): String {
        val bytes = ByteArray(16).also(SecureRandom()::nextBytes)
        return try { bytes.joinToString("") { "%02x".format(it.toInt() and 0xff) } }
        finally { bytes.fill(0) }
    }

    private companion object {
        const val PREFERENCES = "local_vault_incremental_backup_v1"
        const val KEY_TREE = "tree_uri"
        const val KEY_PASSWORD = "encrypted_vault_password"
        const val KEY_RECOVERY = "encrypted_recovery_code"
        const val KEY_ENABLED = "enabled"
        const val KEY_FORCE_RECOVERY_REFRESH = "force_recovery_refresh"
        const val KEY_ALIAS = "habib_storage_local_vault_backup_key_v1"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val IV_BYTES = 12
        const val EXTERNAL_STORAGE_DOCUMENTS_AUTHORITY = "com.android.externalstorage.documents"
    }
}


/** Strict allow-list for phone-local SAF tree URIs; cloud document providers are rejected. */
internal object LocalVaultBackupLocationPolicy {
    fun isPhoneLocalTree(uri: Uri): Boolean =
        uri.scheme == "content" &&
            uri.authority == "com.android.externalstorage.documents" &&
            uri.path?.contains("/tree/") == true
}

/** A fresh Vault setup must never claim a folder that already contains a recovery set. */
internal object LocalVaultBackupFolderReusePolicy {
    fun canStartFreshSetup(hasExistingBackupContent: Boolean): Boolean =
        !hasExistingBackupContent

    /** An occupied folder is reusable only when that exact backup folder was just restored. */
    fun canReconnectAfterRestore(
        hasExistingBackupContent: Boolean,
        restoredFromThatFolder: Boolean = false
    ): Boolean = restoredFromThatFolder || !hasExistingBackupContent
}
