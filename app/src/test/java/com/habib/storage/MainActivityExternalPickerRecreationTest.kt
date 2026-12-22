package com.habib.storage

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.WorkManager
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MainActivityExternalPickerRecreationTest {

    @Test
    fun outstandingPickerLauncherIdentityAndCallbackSurviveActivityRecreation() {
        // The production manifest intentionally disables WorkManager's startup initializer.
        // Initialize it explicitly before MainActivity observes running work.
        runCatching {
            WorkManager.initialize(
                ApplicationProvider.getApplicationContext<Context>(),
                Configuration.Builder().build()
            )
        }
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val originalActivity = controller.get()
            val pickerKind = "private-vault-files"
            val launchToken = originalActivity.beginExternalPicker(pickerKind)

            assertNotNull(launchToken)
            assertTrue(originalActivity.isExternalPickerTokenCurrent(pickerKind, launchToken))
            assertFalse(originalActivity.isExternalPickerTokenCurrent(pickerKind, "stale-token"))

            controller.recreate()

            val recreatedActivity = controller.get()
            assertTrue(recreatedActivity.isExternalPickerInProgress)
            assertTrue(recreatedActivity.isExternalPickerTokenCurrent(pickerKind, launchToken))
            assertFalse(recreatedActivity.isExternalPickerTokenCurrent(pickerKind, "stale-token"))

            // A stale callback must not consume the persisted launch identity.
            assertTrue(recreatedActivity.finishExternalPicker(pickerKind, "stale-token"))
            assertTrue(recreatedActivity.isExternalPickerTokenCurrent(pickerKind, launchToken))

            // A matching callback is accepted without reporting the picker as expired.
            assertFalse(recreatedActivity.finishExternalPicker(pickerKind, launchToken))
            assertFalse(recreatedActivity.isExternalPickerInProgress)
            assertFalse(recreatedActivity.isExternalPickerTokenCurrent(pickerKind, launchToken))
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun everyProductionPickerKindCanLaunchAndFinishWithItsOwnToken() {
        runCatching {
            WorkManager.initialize(
                ApplicationProvider.getApplicationContext<Context>(),
                Configuration.Builder().build()
            )
        }
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val activity = controller.get()
            VaultSessionSecurityPolicy.externalPickerKinds.forEach { pickerKind ->
                val token = activity.beginExternalPicker(pickerKind)
                assertTrue(activity.isExternalPickerTokenCurrent(pickerKind, token))
                // A stale/tokenless callback is rejected and consumes nothing.
                assertTrue(activity.finishExternalPicker(pickerKind, "stale-token"))
                assertTrue(activity.finishExternalPicker(pickerKind, null))
                assertTrue(activity.isExternalPickerTokenCurrent(pickerKind, token))
                // No second picker may take the slot before this callback.
                try {
                    activity.beginExternalPicker("device-folder-browser")
                    fail("A second picker must not replace the outstanding $pickerKind")
                } catch (expected: IllegalStateException) {
                    // Expected: the outstanding picker still owns the slot.
                }
                assertTrue(activity.isExternalPickerTokenCurrent(pickerKind, token))
                assertFalse(activity.finishExternalPicker(pickerKind, token))
                assertFalse(activity.isExternalPickerTokenCurrent(pickerKind, token))
            }
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun pickerOutstandingAcrossProcessDeathIsExpiredAndSlotIsReclaimable() {
        runCatching {
            WorkManager.initialize(
                ApplicationProvider.getApplicationContext<Context>(),
                Configuration.Builder().build()
            )
        }
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val pickerKind = "device-gallery-folder"
            val launchToken = controller.get().beginExternalPicker(pickerKind)
            assertTrue(controller.get().isExternalPickerTokenCurrent(pickerKind, launchToken))

            // Simulate the process dying with the picker outstanding: the new
            // process never saw this session, and a screen-off in the gap was
            // never observed, so the restored selection must be expired.
            resetExternalPickerProcessKnowledgeForTest()
            controller.recreate()
            // A further recreation (rotation) before any callback must not
            // turn the reclaimable expired session into a permanently
            // stuck slot.
            controller.recreate()

            val recreatedActivity = controller.get()
            // The lost callback never arrives, so the expired restored slot
            // can be reclaimed for a new picker.
            val nextToken = recreatedActivity.beginExternalPicker(pickerKind)
            assertTrue(recreatedActivity.isExternalPickerTokenCurrent(pickerKind, nextToken))
            // The old callback, if it ever arrives, is stale and cannot
            // consume the replacement token.
            assertTrue(recreatedActivity.finishExternalPicker(pickerKind, launchToken))
            assertTrue(recreatedActivity.isExternalPickerTokenCurrent(pickerKind, nextToken))
            assertFalse(recreatedActivity.finishExternalPicker(pickerKind, nextToken))
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun wrongSharedPreferenceTypeCancelsOnlyPickerSessionAndActivityStillStarts() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.getSharedPreferences("external_picker_session_v2", Context.MODE_PRIVATE)
            .edit()
            .putString("started_at", "wrong-type")
            .putString("token", "stale-token")
            .putString("kind", "private-vault-files")
            .putString("launcher_id", "private-vault-files")
            .commit()

        runCatching {
            WorkManager.initialize(
                context,
                Configuration.Builder().build()
            )
        }
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val activity = controller.get()
            assertFalse(activity.isExternalPickerInProgress)
            assertFalse(activity.isExternalPickerTokenCurrent("private-vault-files", "stale-token"))
        } finally {
            controller.pause().stop().destroy()
        }
    }
}
