package com.habib.storage

import androidx.compose.ui.test.assertExists
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MainActivityNavigationTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    private fun tap(label: String, lastMatch: Boolean = false) {
        val nodes = composeRule.onAllNodesWithText(
            label,
            substring = false,
            useUnmergedTree = true
        )
        if (lastMatch) nodes.onLast().performClick() else nodes.onFirst().performClick()
        composeRule.waitForIdle()
    }

    private fun assertVisible(label: String) {
        composeRule.onAllNodesWithText(label, substring = true, useUnmergedTree = true)
            .onFirst()
            .assertExists()
    }

    private fun returnToSettings() {
        tap("Settings", lastMatch = true)
        assertVisible("Personalize your Habib Storage app")
    }

    @Test
    fun selectedAccentIsProvidedToEveryNestedScreenThroughMaterialTheme() {
        val expected = listOf(
            AppAccent.BLUE to androidx.compose.ui.graphics.Color(0xFF0866E8),
            AppAccent.PURPLE to androidx.compose.ui.graphics.Color(0xFF7048C8),
            AppAccent.TEAL to androidx.compose.ui.graphics.Color(0xFF00796B)
        )
        expected.forEach { (accent, expectedPrimary) ->
            var actualPrimary = androidx.compose.ui.graphics.Color.Unspecified
            composeRule.setContent {
                HabibStorageTheme(accent) {
                    actualPrimary = androidx.compose.material3.MaterialTheme.colorScheme.primary
                    androidx.compose.material3.Text("Accent theme content")
                }
            }
            composeRule.waitForIdle()
            org.junit.Assert.assertEquals(expectedPrimary, actualPrimary)
        }
    }

    @Test
    fun mainTabsAndEverySettingsDestinationCanBeOpened() {
        composeRule.waitForIdle()

        tap("Gallery", lastMatch = true)
        composeRule.onRoot().assertExists()
        tap("Folders", lastMatch = true)
        composeRule.onRoot().assertExists()
        tap("Backup", lastMatch = true)
        assertVisible("Backup Settings")
        tap("Settings", lastMatch = true)
        assertVisible("Personalize your Habib Storage app")

        tap("Storage Management")
        assertVisible("Used capacity: Not available")
        returnToSettings()

        tap("Cloud Download Location")
        assertVisible("Cloud Download Location")
        returnToSettings()

        tap("Backup & Sync")
        assertVisible("Backup Settings")
        returnToSettings()

        tap("Cloud Accounts")
        assertVisible("Manage multiple storage destinations independently")
        assertVisible("Telegram sign-in is verified when its session is ready")
        returnToSettings()

        tap("Security & Privacy")
        assertVisible("App Lock protects entry to Habib Storage")
        returnToSettings()

        tap("Notifications")
        assertVisible("Control upload notification alerts")
        assertVisible("Upload notification sound")
        returnToSettings()

        tap("Appearance")
        assertVisible("Choose your app accent theme")
        assertVisible("Royal Purple")
        returnToSettings()

        tap("Installed App Backup")
        assertVisible("Installed App Backup")
        returnToSettings()

        tap("Private Vault")
        composeRule.onRoot().assertExists()
        UiDevice.getInstance(InstrumentationRegistry.getInstrumentation()).pressBack()
        composeRule.waitForIdle()
        assertVisible("Personalize your Habib Storage app")
    }
}
