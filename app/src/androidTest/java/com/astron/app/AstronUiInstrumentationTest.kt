package com.astron.app

import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsToggleable
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AstronUiInstrumentationTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    private fun ensureHomeVisible() {
        composeRule.waitUntil(timeoutMillis = 12_000) {
            composeRule.onAllNodesWithText("SEND").fetchSemanticsNodes().isNotEmpty()
        }
    }

    @Test
    fun testHomeSendReceiveWebDropAndLightDropNavigationFlows() {
        ensureHomeVisible()

        // 1. Send opens directly without forced 7-permission blocking gate
        composeRule.onNodeWithText("SEND").performClick()
        composeRule.waitUntil(timeoutMillis = 3_000) {
            composeRule.onAllNodesWithText("Select Files & Apps").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText("Built-in File Explorer").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Back").performClick()
        ensureHomeVisible()

        // 2. Receive screen opens cleanly and keeps QR + IP pill visible
        composeRule.onNodeWithText("RECEIVE").performClick()
        composeRule.waitUntil(timeoutMillis = 3_000) {
            composeRule.onAllNodesWithText("Receive Files").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithContentDescription("Pairing QR Code").assertIsDisplayed()
        composeRule.onNodeWithText("No Wi-Fi? Switch to Direct Hotspot").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Back").performClick()
        ensureHomeVisible()

        // 3. Web Drop displays Access Token pill & Close CTA cleanly
        composeRule.onNodeWithText("Web Drop").performScrollTo().performClick()
        composeRule.waitUntil(timeoutMillis = 3_000) {
            composeRule.onAllNodesWithText("Close Web Drop").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText("Access Token: ").assertIsDisplayed()
        composeRule.onNodeWithText("Close Web Drop").performClick()
        ensureHomeVisible()

        // 4. Light Drop switches smoothly between Transmit and Receive
        composeRule.onNodeWithText("Light Drop").performScrollTo().performClick()
        composeRule.waitUntil(timeoutMillis = 3_000) {
            composeRule.onAllNodesWithText("Transmit (Screen)").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText("Receive (Camera)").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Back").performClick()
        ensureHomeVisible()
    }

    @Test
    fun testSettingsAccessibilitySwitchesRelayConfigAndFileExplorerApps() {
        ensureHomeVisible()

        // 1. Open Settings & verify unified Role.Switch rows + Dark Mode round-trip
        composeRule.onNodeWithContentDescription("Settings").performClick()
        composeRule.waitUntil(timeoutMillis = 3_000) {
            composeRule.onAllNodesWithText("Dark Theme").fetchSemanticsNodes().isNotEmpty()
        }

        val switchMatcher = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Switch)
        val darkThemeNode = composeRule.onNodeWithText("Dark Theme", useUnmergedTree = false)
        darkThemeNode.performScrollTo()
            .assertIsDisplayed()
            .assertIsToggleable()
            .assert(switchMatcher)

        val startedOn = darkThemeNode.fetchSemanticsNode()
            .config[SemanticsProperties.ToggleableState] == ToggleableState.On

        darkThemeNode.performClick()
        composeRule.waitForIdle()
        if (startedOn) darkThemeNode.assertIsOff() else darkThemeNode.assertIsOn()

        // Restore initial theme state cleanly
        darkThemeNode.performClick()
        composeRule.waitForIdle()
        if (startedOn) darkThemeNode.assertIsOn() else darkThemeNode.assertIsOff()

        // Verify Remote Relay configuration card
        composeRule.onNodeWithText("Custom Relay Server").performScrollTo().assertIsDisplayed()

        composeRule.onNodeWithContentDescription("Back").performClick()
        ensureHomeVisible()

        // 2. Open File Explorer and check Apps category populates without QUERY_ALL_PACKAGES
        composeRule.onNodeWithContentDescription("Built-in File Explorer").performClick()
        composeRule.waitUntil(timeoutMillis = 3_000) {
            composeRule.onAllNodesWithText("Select Files").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.waitUntil(timeoutMillis = 3_000) {
            composeRule.onAllNodesWithText("Photos").fetchSemanticsNodes().isNotEmpty()
        }
        if (composeRule.onAllNodesWithText("Apps").fetchSemanticsNodes().isEmpty()) {
            composeRule.onNodeWithText("Videos").performTouchInput { swipeLeft() }
            composeRule.waitForIdle()
        }
        composeRule.onNodeWithText("Apps").performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodesWithText("Indexing cosmic files...").fetchSemanticsNodes().isEmpty()
        }
        composeRule.onNodeWithContentDescription("Back").performClick()
        ensureHomeVisible()
    }
}
