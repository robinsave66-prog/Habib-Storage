package com.habib.storage.cloud

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities

/** Enforces the user's Wi-Fi and mobile-data choices before any Vault upload starts. */
internal object VaultBackupNetworkPolicy {

    fun isAllowed(
        settings: BackupSettings,
        wifiAvailable: Boolean,
        mobileDataAvailable: Boolean
    ): Boolean = when {
        !settings.wifiEnabled && !settings.mobileDataEnabled -> false
        wifiAvailable && settings.wifiEnabled -> true
        mobileDataAvailable && settings.mobileDataEnabled -> true
        else -> false
    }

    fun isAllowed(context: Context, settings: BackupSettings): Boolean {
        if (!settings.wifiEnabled && !settings.mobileDataEnabled) return false
        val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return false
        val network = manager.activeNetwork ?: return false
        val capabilities = manager.getNetworkCapabilities(network) ?: return false
        if (!capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) return false

        return isAllowed(
            settings = settings,
            wifiAvailable = capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI),
            mobileDataAvailable = capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
        )
    }
}
