package com.habib.storage

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class CompactExpandableMessageTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun expandShowsFullMessageWithoutAcknowledgingAndOnlyDismissInvokesCallback() {
        val fullMessage = "A very long Vault notice with details that must remain available in full after expanding the compact two-line banner."
        var dismissCount = 0

        composeRule.setContent {
            CompactExpandableMessage(
                text = fullMessage,
                color = Color.White,
                maxLines = 2,
                onDismiss = { dismissCount++ }
            )
        }

        composeRule.onNodeWithText("Expand").performClick()
        composeRule.onNodeWithText("Full message").assertIsDisplayed()
        composeRule.onAllNodesWithText(fullMessage).assertCountEquals(2)
        assertEquals(0, dismissCount)

        composeRule.onNodeWithText("Close").performClick()
        assertEquals(0, dismissCount)

        composeRule.onNodeWithContentDescription("Dismiss").performClick()
        assertEquals(1, dismissCount)
    }
}
