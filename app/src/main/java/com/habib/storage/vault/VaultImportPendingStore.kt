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
    val vaultKind: VaultKind = VaultKind.ORIGINAL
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
            if (payload.getString("operationToken") != expectedOperationToken) return null
            VaultImportPendingOperation(
                operationToken = expectedOperationToken,
                startedAtElapsedRealtime = payload.getLong("startedAt"),
                screenOffGeneration = payload.getInt("screenOffGeneration"),
                targetFolder = payload.getString("targetFolder"),
                source = payload.getString("source"),
                pickerToken = payload.optString("pickerToken").takeIf { it.isNotBlank() && it != "null" },
                // Unknown/corrupt kind fails closed instead of silently
                // attributing the import (and its notice) to Original.
                vaultKind = VaultKind.valueOf(payload.getString("vaultKind"))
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
        return read(token)
    }

    fun clear(expectedOperationToken: String): Boolean = synchronized(LOCK) {
        // Token-matched clear also removes a corrupt record with that token.
        val encoded = preferences.getString(KEY_PENDING, null)
            ?: return@synchronized false
        val currentToken = runCatching {
            JSONObject(encoded).optString("operationToken")
        }.getOrNull()
        if (currentToken != expectedOperationToken) {
            false
        } else {
            preferences.edit().remove(KEY_PENDING).commit()
        }
    }

    fun hasCorruptRecord(): Boolean =
        preferences.getString(KEY_PENDING, null) != null && readAny() == null

    fun clearCorruptRecord(): Boolean = synchronized(LOCK) {
        if (!hasCorruptRecord()) false
        else preferences.edit().remove(KEY_PENDING).commit()
    }

    companion object {
        private const val KEY_PENDING = "pending_import"
        private val SOURCES = setOf("gallery", "documents")
        // Process-wide: instances are created per call site.
        private val LOCK = Any()
    }
}
