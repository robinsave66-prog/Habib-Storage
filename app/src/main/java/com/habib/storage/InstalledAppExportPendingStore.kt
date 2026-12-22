package com.habib.storage

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

internal data class InstalledAppExportPendingOperation(
    val token: String,
    val startedAtElapsedRealtime: Long,
    val screenOffGeneration: Int,
    val selectedPackages: Set<String>,
    // awaiting_callback -> executing (destination chosen, archive being
    // written). Cleared only after the verified outcome is reported.
    val phase: String = PHASE_AWAITING_CALLBACK,
    val destinationUri: String? = null
) {
    companion object {
        const val PHASE_AWAITING_CALLBACK = "awaiting_callback"
        const val PHASE_EXECUTING = "executing"
    }
}

/** Tokens executing in THIS process; reconciliation must not touch them. */
internal object InstalledExportActiveTokens {
    private val active = java.util.Collections.synchronizedSet(mutableSetOf<String>())
    fun mark(token: String) { active.add(token) }
    fun unmark(token: String) { active.remove(token) }
    fun isActive(token: String): Boolean = token in active
}

internal class InstalledAppExportPendingStore(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences(
        "installed_app_export_pending_v1",
        Context.MODE_PRIVATE
    )

    fun readSelection(): Set<String> = runCatching {
        val array = preferences.getString(KEY_SELECTION, null)?.let(::JSONArray) ?: JSONArray()
        buildSet { for (index in 0 until array.length()) add(array.getString(index)) }
    }.getOrDefault(emptySet())

    fun saveSelection(packages: Set<String>) {
        val encoded = JSONArray().apply { packages.sorted().forEach(::put) }.toString()
        check(preferences.edit().putString(KEY_SELECTION, encoded).commit()) {
            "Could not preserve the selected installed apps."
        }
    }

    fun savePending(operation: InstalledAppExportPendingOperation): Unit =
        synchronized(LOCK) {
            require(operation.token.isNotBlank())
            require(operation.startedAtElapsedRealtime > 0L)
            require(operation.selectedPackages.isNotEmpty())
            val encoded = JSONObject().apply {
                put("token", operation.token)
                put("startedAt", operation.startedAtElapsedRealtime)
                put("screenOffGeneration", operation.screenOffGeneration)
                put("selectedPackages", JSONArray().apply {
                    operation.selectedPackages.sorted().forEach(::put)
                })
                put("phase", operation.phase)
                put("destinationUri", operation.destinationUri ?: JSONObject.NULL)
            }.toString()
            // Backstop: only an empty slot or the same token (the
            // markExecuting phase update) may be written; a different or
            // corrupt record is never silently overwritten.
            val existing = readAnyPending()
            check(
                (existing == null && !hasCorruptRecord()) ||
                    existing?.token == operation.token
            ) {
                "A previous installed-app export is still pending and was not overwritten."
            }
            check(preferences.edit().putString(KEY_PENDING, encoded).commit()) {
                "Could not preserve the pending installed-app export."
            }
        }

    fun readPending(expectedToken: String?): InstalledAppExportPendingOperation? {
        if (expectedToken.isNullOrBlank()) return null
        val encoded = preferences.getString(KEY_PENDING, null) ?: return null
        return runCatching {
            val payload = JSONObject(encoded)
            if (payload.getString("token") != expectedToken) return null
            val packages = payload.getJSONArray("selectedPackages")
            InstalledAppExportPendingOperation(
                token = expectedToken,
                startedAtElapsedRealtime = payload.getLong("startedAt"),
                screenOffGeneration = payload.getInt("screenOffGeneration"),
                selectedPackages = buildSet {
                    for (index in 0 until packages.length()) add(packages.getString(index))
                },
                phase = payload.optString("phase").takeIf {
                    it in setOf(
                        InstalledAppExportPendingOperation.PHASE_AWAITING_CALLBACK,
                        InstalledAppExportPendingOperation.PHASE_EXECUTING
                    )
                } ?: return null,
                destinationUri = payload.optString("destinationUri")
                    .takeIf { it.isNotBlank() && it != "null" }
            ).takeIf { it.startedAtElapsedRealtime > 0L && it.selectedPackages.isNotEmpty() }
        }.getOrNull()
    }

    /** Any persisted pending export, for orphan reconciliation on entry. */
    fun readAnyPending(): InstalledAppExportPendingOperation? {
        val encoded = preferences.getString(KEY_PENDING, null) ?: return null
        val token = runCatching { JSONObject(encoded).optString("token") }.getOrNull()
        return readPending(token)
    }

    fun markExecuting(expectedToken: String, destinationUri: String): Boolean =
        synchronized(LOCK) {
            val current = readPending(expectedToken)
                ?: return@synchronized false
            runCatching {
                // Same token, so the savePending backstop allows it.
                // synchronized(LOCK) is reentrant on this thread.
                savePending(current.copy(
                    phase = InstalledAppExportPendingOperation.PHASE_EXECUTING,
                    destinationUri = destinationUri
                ))
                true
            }.getOrDefault(false)
        }

    fun clearPending(expectedToken: String): Boolean = synchronized(LOCK) {
        // Token-matched clear also removes a corrupt record with that token.
        val current = preferences.getString(KEY_PENDING, null)
            ?: return@synchronized false
        val currentToken = runCatching { JSONObject(current).optString("token") }.getOrNull()
        if (currentToken != expectedToken) {
            false
        } else {
            preferences.edit().remove(KEY_PENDING).commit()
        }
    }

    fun hasCorruptRecord(): Boolean =
        preferences.getString(KEY_PENDING, null) != null && readAnyPending() == null

    fun clearCorruptRecord(): Boolean = synchronized(LOCK) {
        if (!hasCorruptRecord()) {
            false
        } else {
            preferences.edit().remove(KEY_PENDING).commit()
        }
    }

    companion object {
        private const val KEY_SELECTION = "selected_packages"
        private const val KEY_PENDING = "pending_export"
        // Process-wide: store instances are created per call site.
        private val LOCK = Any()
    }
}
