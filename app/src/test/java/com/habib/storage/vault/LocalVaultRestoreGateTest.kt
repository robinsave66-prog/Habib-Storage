package com.habib.storage.vault

import androidx.test.core.app.ApplicationProvider
import android.app.Application
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class LocalVaultRestoreGateTest {
    @Test
    fun oneRestoreGateBlocksConcurrentBackupAndAnotherRestoreUntilReleased() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        app.getSharedPreferences("local_vault_restore_gate", 0).edit().clear().commit()

        assertTrue(LocalVaultRestoreGate.begin(app))
        assertTrue(LocalVaultRestoreGate.isActive(app))
        assertFalse(LocalVaultRestoreGate.begin(app))
        assertFalse(LocalVaultRestoreGate.tryAcquireBackup(app))

        LocalVaultRestoreGate.end(app)
        assertFalse(LocalVaultRestoreGate.isActive(app))
        assertTrue(LocalVaultRestoreGate.tryAcquireBackup(app))
        LocalVaultRestoreGate.releaseBackup()
        assertTrue(LocalVaultRestoreGate.begin(app))
        LocalVaultRestoreGate.end(app)
    }
}
