package com.habib.storage

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

internal data class InstalledAppExportPendingOperation(
    val token: String,
    val startedAtElapsedRealtime: Long,
    val screenOffGeneration: Int,
    val selectedPackages: Set<String>
)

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

    fun savePending(operation: InstalledAppExportPendingOperation) {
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
        }.toString()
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
                }
            ).takeIf { it.startedAtElapsedRealtime > 0L && it.selectedPackages.isNotEmpty() }
        }.getOrNull()
    }

    @Synchronized
    fun clearPending(expectedToken: String): Boolean {
        if (readPending(expectedToken) == null) return false
        val current = preferences.getString(KEY_PENDING, null) ?: return false
        val currentToken = runCatching { JSONObject(current).optString("token") }.getOrNull()
        if (currentToken != expectedToken) return false
        return preferences.edit().remove(KEY_PENDING).commit()
    }

    companion object {
        private const val KEY_SELECTION = "selected_packages"
        private const val KEY_PENDING = "pending_export"
    }
}
