package com.habib.storage.cloud

import android.content.Context
import android.net.Uri

/** A user-approved SAF folder used only for explicit plaintext downloads/exports. */
data class CloudDownloadLocation(
    val treeUri: Uri,
    val displayName: String
)

/**
 * Persists the selected folder URI, never a raw filesystem path.
 * The app must also hold a persisted SAF write grant before exporting to it.
 */
class CloudDownloadLocationRepository(context: Context) {
    private val appContext = context.applicationContext
    private val preferences = appContext.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)

    @Synchronized
    fun getLocation(): CloudDownloadLocation? {
        val rawUri = preferences.getString(KEY_TREE_URI, null) ?: return null
        val uri = runCatching { Uri.parse(rawUri) }.getOrNull() ?: return null
        if (uri.scheme != "content" || !DocumentsTree.isTreeUri(uri)) return null
        val label = preferences.getString(KEY_DISPLAY_NAME, null)
            ?.takeIf(String::isNotBlank) ?: "Selected folder"
        return CloudDownloadLocation(uri, label)
    }

    @Synchronized
    fun saveLocation(treeUri: Uri, displayName: String) {
        require(treeUri.scheme == "content" && DocumentsTree.isTreeUri(treeUri)) {
            "Choose a valid Android folder."
        }
        require(displayName.isNotBlank()) { "Folder name cannot be empty." }
        check(
            preferences.edit()
                .putString(KEY_TREE_URI, treeUri.toString())
                .putString(KEY_DISPLAY_NAME, displayName.trim())
                .commit()
        ) { "Could not save the Cloud Download Location." }
    }

    @Synchronized
    fun clearLocation() {
        check(preferences.edit().remove(KEY_TREE_URI).remove(KEY_DISPLAY_NAME).commit()) {
            "Could not clear the Cloud Download Location."
        }
    }

    companion object {
        private const val PREFERENCES_NAME = "cloud_download_location"
        private const val KEY_TREE_URI = "tree_uri_v1"
        private const val KEY_DISPLAY_NAME = "display_name_v1"
    }
}

/** Small URI helper kept separate so invalid/non-tree content URIs are rejected consistently. */
internal object DocumentsTree {
    fun isTreeUri(uri: Uri): Boolean =
        uri.scheme == "content" && uri.pathSegments.any { it == "tree" }
}
