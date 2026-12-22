package com.habib.storage

import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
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

            // The callback belonging to the restored launcher is accepted exactly once.
            assertTrue(recreatedActivity.finishExternalPicker(pickerKind, launchToken))
            assertFalse(recreatedActivity.isExternalPickerInProgress)
            assertFalse(recreatedActivity.isExternalPickerTokenCurrent(pickerKind, launchToken))
        } finally {
            controller.pause().stop().destroy()
        }
    }
}
