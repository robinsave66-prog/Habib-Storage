package com.habib.storage

import android.content.Context
import android.content.SharedPreferences

enum class AppAccent {
    BLUE, PURPLE, TEAL
}

/**
 * Stores non-secret UI and notification preferences. Telegram plan selection is
 * user-declared because Telegram premium status is not currently exposed by the
 * app's account abstraction; it is never represented as provider-verified.
 */
object HomeTitlePolicy {
    const val DEFAULT_TITLE = "Habib Storage"
    private val allowedCharacters = Regex("^[A-Za-z0-9 .,'-]+$")

    fun validationError(value: String): String? {
        val normalized = value.trim()
        return when {
            normalized.isEmpty() -> "Home title cannot be empty."
            normalized.length > 24 -> "Home title must be 24 characters or fewer."
            !allowedCharacters.matches(normalized) -> "Use English letters, numbers, spaces, and these symbols only: . - '"
            else -> null
        }
    }
}

class AppUserPreferences(context: Context) {
    private val preferences: SharedPreferences = context.applicationContext
        .getSharedPreferences("habib_storage_user_preferences_v1", Context.MODE_PRIVATE)

    fun getHomeTitle(): String {
        val stored = preferences.getString(KEY_HOME_TITLE, null)?.trim().orEmpty()
        return stored.takeIf { HomeTitlePolicy.validationError(it) == null } ?: DEFAULT_HOME_TITLE
    }

    fun setHomeTitle(title: String) {
        val normalized = title.trim()
        require(HomeTitlePolicy.validationError(normalized) == null) {
            HomeTitlePolicy.validationError(normalized) ?: "Invalid Home title."
        }
        check(preferences.edit().putString(KEY_HOME_TITLE, normalized).commit()) {
            "Could not save the Home title."
        }
    }

    fun resetHomeTitle() {
        check(preferences.edit().remove(KEY_HOME_TITLE).commit()) {
            "Could not reset the Home title."
        }
    }

    fun getAccent(): AppAccent = runCatching {
        AppAccent.valueOf(preferences.getString(KEY_ACCENT, AppAccent.BLUE.name) ?: AppAccent.BLUE.name)
    }.getOrDefault(AppAccent.BLUE)

    fun setAccent(accent: AppAccent) {
        check(preferences.edit().putString(KEY_ACCENT, accent.name).commit()) {
            "Could not save the appearance preference."
        }
    }

    fun hasHomeHeaderImage(): Boolean =
        preferences.getBoolean(KEY_HOME_HEADER_IMAGE_PRESENT, false)

    fun getHomeHeaderImageVersion(): Int =
        preferences.getInt(KEY_HOME_HEADER_IMAGE_VERSION, 0)

    fun setHomeHeaderImagePresent(present: Boolean): Int {
        val nextVersion = (getHomeHeaderImageVersion() + 1).coerceAtLeast(1)
        check(preferences.edit()
            .putBoolean(KEY_HOME_HEADER_IMAGE_PRESENT, present)
            .putInt(KEY_HOME_HEADER_IMAGE_VERSION, nextVersion)
            .commit()) { "Could not save the Home header image preference." }
        return nextVersion
    }

    fun areUploadNotificationAlertsEnabled(): Boolean =
        preferences.getBoolean(KEY_UPLOAD_NOTIFICATION_ALERTS, true)

    fun setUploadNotificationAlertsEnabled(enabled: Boolean) {
        check(preferences.edit().putBoolean(KEY_UPLOAD_NOTIFICATION_ALERTS, enabled).commit()) {
            "Could not save the notification preference."
        }
    }

    fun isTelegramPremiumDeclared(accountId: String): Boolean {
        require(accountId.isNotBlank())
        return preferences.getBoolean(premiumKey(accountId), false)
    }

    fun setTelegramPremiumDeclared(accountId: String, premium: Boolean) {
        require(accountId.isNotBlank())
        check(preferences.edit().putBoolean(premiumKey(accountId), premium).commit()) {
            "Could not save the Telegram account plan preference."
        }
    }

    private fun premiumKey(accountId: String): String =
        "telegram_premium_declared_" + accountId.replace("-", "")

    companion object {
        const val DEFAULT_HOME_TITLE = HomeTitlePolicy.DEFAULT_TITLE
        private const val KEY_HOME_TITLE = "home_title_v1"
        private const val KEY_ACCENT = "accent_v1"
        private const val KEY_UPLOAD_NOTIFICATION_ALERTS = "upload_notification_alerts_v1"
        private const val KEY_HOME_HEADER_IMAGE_PRESENT = "home_header_image_present_v1"
        private const val KEY_HOME_HEADER_IMAGE_VERSION = "home_header_image_version_v1"
    }
}

/** Telegram per-file upload ceilings, not a total cloud-storage quota. */
object TelegramFileLimitPolicy {
    const val STANDARD_MAX_BYTES: Long = 2L * 1024L * 1024L * 1024L
    const val PREMIUM_MAX_BYTES: Long = 4L * 1024L * 1024L * 1024L

    fun maximumBytes(premiumDeclaredByUser: Boolean): Long =
        if (premiumDeclaredByUser) PREMIUM_MAX_BYTES else STANDARD_MAX_BYTES

    fun validate(sizeBytes: Long, premiumDeclaredByUser: Boolean): String? {
        if (sizeBytes <= 0L) return "Empty files cannot be uploaded."
        val limit = maximumBytes(premiumDeclaredByUser)
        if (sizeBytes <= limit) return null
        val label = if (premiumDeclaredByUser) "4 GB Premium" else "2 GB standard"
        return "This file exceeds the selected Telegram per-file limit ($label). " +
            "Choose the correct plan for this account or select a smaller file."
    }
}
