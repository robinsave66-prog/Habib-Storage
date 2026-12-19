package com.habib.storage.security

import androidx.test.core.app.ApplicationProvider
import android.content.Context
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AppLockRepositoryTest {
    private lateinit var repository: AppLockRepository
    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("habib_storage_app_lock", Context.MODE_PRIVATE)
            .edit().clear().commit()
        repository = AppLockRepository(context)
    }

    @Test
    fun changePasswordKeepsRecoveryAndDoesNotChangeVaultCredentials() {
        val recovery = repository.setup("old-app-pass".toCharArray(), "old-app-pass".toCharArray())
        assertTrue(repository.verify("old-app-pass".toCharArray()))

        repository.changePassword(
            "old-app-pass".toCharArray(),
            "new-app-pass".toCharArray(),
            "new-app-pass".toCharArray()
        )

        assertFalse(repository.verify("old-app-pass".toCharArray()))
        assertTrue(repository.verify("new-app-pass".toCharArray()))
        val nextRecovery = repository.recover(
            recovery.toCharArray(),
            "recovered-pass".toCharArray(),
            "recovered-pass".toCharArray()
        )
        assertFalse(repository.verify("new-app-pass".toCharArray()))
        assertTrue(repository.verify("recovered-pass".toCharArray()))
        assertNotEquals(recovery, nextRecovery)
    }

    @Test
    fun disableRequiresCurrentPasswordAndClearsBiometricPreference() {
        repository.setup("app-pass-123".toCharArray(), "app-pass-123".toCharArray())
        repository.setBiometricEnabled(true)

        assertThrows(SecurityException::class.java) {
            repository.disable("wrong-pass".toCharArray())
        }
        assertTrue(repository.isConfigured())
        assertTrue(repository.isBiometricEnabled())

        repository.disable("app-pass-123".toCharArray())
        assertFalse(repository.isConfigured())
        assertFalse(repository.isBiometricEnabled())
        assertTrue(repository.isDisabledByUser())
    }

    @Test
    fun repeatedWrongPasswordsTriggerTemporaryLockout() {
        repository.setup("secure-pass-123".toCharArray(), "secure-pass-123".toCharArray())
        repeat(5) { assertFalse(repository.verify("incorrect-pass".toCharArray())) }
        assertTrue(repository.isTemporarilyLockedOut())
        assertTrue(repository.remainingLockoutMillis() in 1L..30_000L)
        // Correct credentials are not evaluated until the lockout expires.
        assertFalse(repository.verify("secure-pass-123".toCharArray()))
    }

    @Test
    fun setupAfterIntentionalDisableReEnablesAppLock() {
        repository.setup("first-pass".toCharArray(), "first-pass".toCharArray())
        repository.disable("first-pass".toCharArray())
        repository.setup("second-pass".toCharArray(), "second-pass".toCharArray())

        assertTrue(repository.isConfigured())
        assertFalse(repository.isDisabledByUser())
        assertTrue(repository.verify("second-pass".toCharArray()))
    }

    @Test
    fun lockoutEscalatesToFifteenMinutesAndRemainsCapped() {
        repository.setup("secure-pass-123".toCharArray(), "secure-pass-123".toCharArray())
        val expectedDurations = listOf(
            30_000L,
            60_000L,
            120_000L,
            240_000L,
            480_000L,
            900_000L
        )

        expectedDurations.forEach { expectedDuration ->
            repeat(5) {
                assertFalse(repository.verify("incorrect-pass".toCharArray()))
            }
            assertTrue(
                "Expected lockout near $expectedDuration ms, got ${repository.remainingLockoutMillis()} ms",
                repository.remainingLockoutMillis() in (expectedDuration - 1_000L)..expectedDuration
            )
            ShadowSystemClock.advanceBy(Duration.ofMillis(expectedDuration + 1_000L))
        }

        // Further lockouts stay at the configured 15-minute ceiling.
        repeat(5) {
            assertFalse(repository.verify("incorrect-pass".toCharArray()))
        }
        assertTrue(repository.remainingLockoutMillis() in 899_000L..900_000L)
    }
}
