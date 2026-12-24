package com.habib.storage.vault

import android.content.Context
import org.json.JSONObject

internal data class VaultImportPendingOperation(
    val operationToken: String,
    val startedAtElapsedRealtime: Long,
    val screenOffGeneration: Int,
    val targetFolder: String,
    val source: String,
    val pickerToken: String? = null,
    val vaultKind: VaultKind = VaultKind.ORIGINAL,
    // False for legacy records written before vaultKind existed:
    // their notice must go to the generic key, never a guessed Vault.
    val vaultKindKnown: Boolean = true,
    // Vault unlock generation at launch: an expired callback must never
    // lock a newer unlock session than the one that launched the picker.
    val unlockGenerationAtStart: Int = 0
)

internal class VaultImportPendingStore(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences(
        "vault_import_pending_operation_v1",
        Context.MODE_PRIVATE
    )

    fun save(operation: VaultImportPendingOperation): Unit = synchronized(LOCK) {
        require(operation.operationToken.isNotBlank())
        require(operation.startedAtElapsedRealtime > 0L)
        require(operation.screenOffGeneration >= 0)
        require(operation.targetFolder.isNotBlank())
        require(operation.source in SOURCES)
        val encoded = JSONObject().apply {
            put("operationToken", operation.operationToken)
            put("startedAt", operation.startedAtElapsedRealtime)
            put("screenOffGeneration", operation.screenOffGeneration)
            put("targetFolder", operation.targetFolder)
            put("source", operation.source)
            put("pickerToken", operation.pickerToken ?: JSONObject.NULL)
            put("vaultKind", operation.vaultKind.name)
            put("vaultKindKnown", operation.vaultKindKnown)
            put("unlockGenerationAtStart", operation.unlockGenerationAtStart)
        }.toString()
        // Backstop: only an empty slot or the same operation token
        // (picker-token / Gallery->documents continuity) may be written;
        // a different or corrupt record is never silently overwritten.
        val existing = readAny()
        check(
            (existing == null && !hasCorruptRecord()) ||
                existing?.operationToken == operation.operationToken
        ) {
            "A previous Vault import is still pending and was not overwritten."
        }
        check(preferences.edit().putString(KEY_PENDING, encoded).commit()) {
            "Could not preserve the pending Vault import destination and deadline."
        }
    }

    fun read(expectedOperationToken: String?): VaultImportPendingOperation? {
        if (expectedOperationToken.isNullOrBlank()) return null
        val encoded = preferences.getString(KEY_PENDING, null) ?: return null
        return runCatching {
            val payload = JSONObject(encoded)
            val storedToken = payload.optString("operationToken")
            if (storedToken != expectedOperationToken &&
                !(storedToken.isBlank() && expectedOperationToken == LEGACY_TOKEN)
            ) return null
            VaultImportPendingOperation(
                operationToken = expectedOperationToken,
                startedAtElapsedRealtime = payload.getLong("startedAt"),
                screenOffGeneration = payload.getInt("screenOffGeneration"),
                targetFolder = payload.getString("targetFolder"),
                source = payload.getString("source"),
                pickerToken = payload.optString("pickerToken").takeIf { it.isNotBlank() && it != "null" },
                // Unknown/corrupt kind fails closed instead of silently
                // attributing the import (and its notice) to Original.
                vaultKind = if (payload.has("vaultKind") && !payload.isNull("vaultKind")) {
                    VaultKind.valueOf(payload.getString("vaultKind"))
                } else {
                    VaultKind.ORIGINAL
                },
                vaultKindKnown = payload.has("vaultKind") &&
                    !payload.isNull("vaultKind") &&
                    payload.optBoolean("vaultKindKnown", true),
                unlockGenerationAtStart = payload.optInt("unlockGenerationAtStart", 0)
            ).takeIf {
                it.startedAtElapsedRealtime > 0L &&
                    it.screenOffGeneration >= 0 &&
                    it.targetFolder.isNotBlank() &&
                    it.source in SOURCES
            }
        }.getOrNull()
    }

    fun updatePickerToken(expectedOperationToken: String, pickerToken: String?): Boolean =
        synchronized(LOCK) {
            val current = read(expectedOperationToken)
                ?: return@synchronized false
            runCatching {
                save(current.copy(pickerToken = pickerToken))
                true
            }.getOrDefault(false)
        }

    /** Any persisted pending import, for orphan reconciliation on entry. */
    fun readAny(): VaultImportPendingOperation? {
        val encoded = preferences.getString(KEY_PENDING, null) ?: return null
        val token = runCatching { JSONObject(encoded).optString("operationToken") }.getOrNull()
            ?.takeIf { it.isNotBlank() } ?: LEGACY_TOKEN
        return read(token)
    }

    fun clear(expectedOperationToken: String): Boolean = synchronized(LOCK) {
        // Token-matched clear also removes a corrupt record with that token.
        val encoded = preferences.getString(KEY_PENDING, null)
            ?: return@synchronized false
        val currentToken = runCatching {
            JSONObject(encoded).optString("operationToken")
        }.getOrNull()
        if (currentToken != expectedOperationToken &&
            !(currentToken.isNullOrBlank() && expectedOperationToken == LEGACY_TOKEN)
        ) {
            false
        } else {
            preferences.edit().remove(KEY_PENDING).commit()
        }
    }

    fun tryClaimReconcile(operationToken: String): Boolean =
        com.habib.storage.PendingReconcileClaims.tryClaim("vault-import", operationToken)

    fun releaseReconcileClaim(operationToken: String) =
        com.habib.storage.PendingReconcileClaims.release("vault-import", operationToken)

    fun hasCorruptRecord(): Boolean =
        preferences.getString(KEY_PENDING, null) != null && readAny() == null

    fun clearCorruptRecord(): Boolean = synchronized(LOCK) {
        if (!hasCorruptRecord()) false
        else preferences.edit().remove(KEY_PENDING).commit()
    }

    companion object {
        private const val KEY_PENDING = "pending_import"
        internal const val LEGACY_TOKEN = "legacy-vault-import"
        private val SOURCES = setOf("gallery", "documents")
        // Process-wide: instances are created per call site.
        private val LOCK = Any()
    }
}
