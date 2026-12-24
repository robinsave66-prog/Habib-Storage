package com.habib.storage.cloud

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VaultBackupNetworkPolicyTest {

    @Test
    fun allowsWifiWhenWifiIsEnabled() {
        val settings = BackupSettings(wifiEnabled = true, mobileDataEnabled = false)
        assertTrue(VaultBackupNetworkPolicy.isAllowed(settings, wifiAvailable = true, mobileDataAvailable = false))
    }

    @Test
    fun blocksMobileDataWhenOnlyWifiIsEnabled() {
        val settings = BackupSettings(wifiEnabled = true, mobileDataEnabled = false)
        assertFalse(VaultBackupNetworkPolicy.isAllowed(settings, wifiAvailable = false, mobileDataAvailable = true))
    }

    @Test
    fun allowsMobileDataWhenMobileDataIsEnabled() {
        val settings = BackupSettings(wifiEnabled = false, mobileDataEnabled = true)
        assertTrue(VaultBackupNetworkPolicy.isAllowed(settings, wifiAvailable = false, mobileDataAvailable = true))
    }

    @Test
    fun blocksWifiWhenOnlyMobileDataIsEnabled() {
        val settings = BackupSettings(wifiEnabled = false, mobileDataEnabled = true)
        assertFalse(VaultBackupNetworkPolicy.isAllowed(settings, wifiAvailable = true, mobileDataAvailable = false))
    }

    @Test
    fun allowsEitherNetworkWhenBothAreEnabled() {
        val settings = BackupSettings(wifiEnabled = true, mobileDataEnabled = true)
        assertTrue(VaultBackupNetworkPolicy.isAllowed(settings, wifiAvailable = true, mobileDataAvailable = false))
        assertTrue(VaultBackupNetworkPolicy.isAllowed(settings, wifiAvailable = false, mobileDataAvailable = true))
    }

    @Test
    fun blocksAllNetworksWhenBothAreDisabled() {
        val settings = BackupSettings(wifiEnabled = false, mobileDataEnabled = false)
        assertFalse(VaultBackupNetworkPolicy.isAllowed(settings, wifiAvailable = true, mobileDataAvailable = false))
        assertFalse(VaultBackupNetworkPolicy.isAllowed(settings, wifiAvailable = false, mobileDataAvailable = true))
    }
}
