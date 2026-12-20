package com.habib.storage

import android.Manifest
import androidx.compose.ui.test.assertExists
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import androidx.test.rule.GrantPermissionRule
import org.junit.rules.RuleChain
import org.junit.rules.TestRule
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MainActivityNavigationTest {
    private val composeRule = createAndroidComposeRule<MainActivity>()

    @get:Rule
    val testRule: TestRule = RuleChain
        .outerRule(
            GrantPermissionRule.grant(
                Manifest.permission.READ_MEDIA_IMAGES,
                Manifest.permission.READ_MEDIA_VIDEO,
                Manifest.permission.READ_MEDIA_AUDIO,
                Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED,
                Manifest.permission.POST_NOTIFICATIONS
            )
        )
        .around(composeRule)

    private fun tap(label: String, lastMatch: Boolean = false) {
        val nodes = composeRule.onAllNodesWithText(
            label,
            substring = false,
            useUnmergedTree = false
        )
        if (lastMatch) nodes.onLast().performClick() else nodes.onFirst().performClick()
        composeRule.waitForIdle()
    }

    private fun unlockAppForTest() {
        val needsSetup = composeRule.onAllNodesWithText("Set Up App Lock")
            .fetchSemanticsNodes()
            .isNotEmpty()
        if (needsSetup) {
            composeRule.onAllNodesWithText("Create password", substring = false, useUnmergedTree = false)
                .onFirst()
                .performTextInput("StorageTest!23")
            composeRule.onAllNodesWithText("Confirm password", substring = false, useUnmergedTree = false)
                .onFirst()
                .performTextInput("StorageTest!23")
            tap("Create App Lock")
            composeRule.waitUntil(60_000L) {
                composeRule.onAllNodesWithText(
                    "I've saved the recovery code — Continue",
                    substring = false,
                    useUnmergedTree = false
                ).fetchSemanticsNodes().isNotEmpty()
            }
            tap("I've saved the recovery code — Continue")
        }
        composeRule.waitForIdle()
    }

    private fun assertVisible(label: String) {
        composeRule.onAllNodesWithText(label, substring = true, useUnmergedTree = false)
            .onFirst()
            .assertExists()
    }

    private fun returnToSettings() {
        tap("Settings", lastMatch = true)
        assertVisible("Personalize your Habib Storage app")
    }

    @Test
    fun selectedAccentIsProvidedToNestedScreenContentThroughMaterialTheme() {
        var actualPrimary = androidx.compose.ui.graphics.Color.Unspecified
        composeRule.setContent {
            HabibStorageTheme(AppAccent.PURPLE) {
                actualPrimary = androidx.compose.material3.MaterialTheme.colorScheme.primary
                androidx.compose.material3.Text("Accent theme content")
            }
        }
        composeRule.waitForIdle()
        org.junit.Assert.assertEquals(
            androidx.compose.ui.graphics.Color(0xFF7048C8),
            actualPrimary
        )
    }

    @Test
    fun uploadManagerScreenCanOpenWithoutSelectedFiles() {
        composeRule.setContent {
            HabibStorageTheme(AppAccent.TEAL) {
                TelegramCloudUploadScreen(
                    onInitialFilesConsumed = {},
                    onPendingFilesChanged = {},
                    onUploadStateChanged = {},
                    onBack = {}
                )
            }
        }
        composeRule.waitForIdle()
        assertVisible("Upload Manager")
        assertVisible("No files selected yet.")
    }

    @Test
    fun cloudGalleryScreenCanOpenWithoutConnectedAccounts() {
        composeRule.setContent {
            HabibStorageTheme(AppAccent.PURPLE) {
                TelegramCloudGalleryScreen()
            }
        }
        composeRule.waitForIdle()
        assertVisible("No connected Telegram accounts")
    }

    @Test
    fun mainTabsAndEverySettingsDestinationCanBeOpened() {
        composeRule.waitForIdle()
        unlockAppForTest()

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
