package com.habib.storage.cloud

import android.content.Context

/**
 * User-selected backup execution preferences. This stores configuration only;
 * it does not start or schedule any backup transfer.
 */
data class BackupSettings(
    val mode: String = MODE_MANUAL_AND_AUTOMATIC,
    val wifiEnabled: Boolean = true,
    val chargingRequired: Boolean = false,
    val mobileDataEnabled: Boolean = true,
    /** Changes only when automatic backup is newly enabled after being disabled. */
    val automaticEnrollmentGeneration: Long = 1L
) {
    init {
        require(mode in SUPPORTED_MODES) { "Unsupported backup mode: $mode" }
        require(automaticEnrollmentGeneration >= 1L)
    }

    val automaticBackupEnabled: Boolean
        get() = mode != MODE_MANUAL_ONLY

    companion object {
        const val MODE_MANUAL_ONLY = "Manual Backup Only"
        const val MODE_AUTOMATIC_ONLY = "Automatic Backup Only"
        const val MODE_MANUAL_AND_AUTOMATIC = "Manual + Automatic Backup"

        val SUPPORTED_MODES = setOf(
            MODE_MANUAL_ONLY,
            MODE_AUTOMATIC_ONLY,
            MODE_MANUAL_AND_AUTOMATIC
        )
    }
}

/** Persists backup mode and network/power conditions independently of destinations. */
class BackupSettingsRepository(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences(
        PREFERENCES_NAME,
        Context.MODE_PRIVATE
    )

    @Synchronized
    fun getSettings(): BackupSettings {
        val mode = preferences.getString(KEY_MODE, BackupSettings.MODE_MANUAL_AND_AUTOMATIC)
            ?: BackupSettings.MODE_MANUAL_AND_AUTOMATIC
        return BackupSettings(
            mode = if (mode in BackupSettings.SUPPORTED_MODES) mode
                else BackupSettings.MODE_MANUAL_AND_AUTOMATIC,
            wifiEnabled = preferences.getBoolean(KEY_WIFI, true),
            chargingRequired = preferences.getBoolean(KEY_CHARGING, false),
            mobileDataEnabled = preferences.getBoolean(KEY_MOBILE_DATA, true),
            automaticEnrollmentGeneration = preferences.getLong(KEY_AUTO_GENERATION, 1L).coerceAtLeast(1L)
        )
    }

    @Synchronized
    fun saveSettings(settings: BackupSettings) {
        val previous = getSettings()
        val nextGeneration = if (!previous.automaticBackupEnabled && settings.automaticBackupEnabled) {
            Math.addExact(previous.automaticEnrollmentGeneration, 1L)
        } else {
            previous.automaticEnrollmentGeneration
        }
        check(
            preferences.edit()
                .putString(KEY_MODE, settings.mode)
                .putBoolean(KEY_WIFI, settings.wifiEnabled)
                .putBoolean(KEY_CHARGING, settings.chargingRequired)
                .putBoolean(KEY_MOBILE_DATA, settings.mobileDataEnabled)
                .putLong(KEY_AUTO_GENERATION, nextGeneration)
                .commit()
        ) { "Could not persist backup settings." }
    }

    private companion object {
        const val PREFERENCES_NAME = "backup_execution_settings"
        const val KEY_MODE = "mode_v1"
        const val KEY_WIFI = "wifi_enabled_v1"
        const val KEY_CHARGING = "charging_required_v1"
        const val KEY_MOBILE_DATA = "mobile_data_enabled_v1"
        const val KEY_AUTO_GENERATION = "automatic_enrollment_generation_v1"
    }
}
