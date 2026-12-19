package com.habib.storage

import androidx.compose.ui.test.assertExists
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onRoot
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MainActivityScreenshotTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    @Test
    fun appEntryRendersAndCapturesDeviceScreenshot() {
        composeRule.waitForIdle()
        composeRule.onRoot().assertExists()

        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val device = UiDevice.getInstance(instrumentation)
        assertTrue("Emulator must report a usable display width", device.displayWidth > 0)
        assertTrue("Emulator must report a usable display height", device.displayHeight > 0)

        val targetContext = instrumentation.targetContext
        val screenshot = File(targetContext.getExternalFilesDir(null), "habib-storage-entry.png")
        assertTrue("The app entry screen screenshot should be captured", device.takeScreenshot(screenshot))
        assertTrue("The captured screenshot should not be empty", screenshot.isFile && screenshot.length() > 1_000L)
    }
}
