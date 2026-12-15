package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PortableNativeSettingsUiTest {
    @get:Rule val rule = createComposeRule()

    @Test fun comparesSnapshotAndDropsPreviewWhenAuthorityIsRevoked() {
        val client = PortableNativeSettings.Client.ARIA2
        val authorized = mutableStateOf(true)
        val owner = Any()
        rule.setContent { ChunksTheme {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                PortableNativeSettingsControls(client, owner, mapOf("retry-wait" to 10L)) { authorized.value }
            }
        } }
        rule.onNodeWithText("Transfer native settings").performClick()
        rule.onNodeWithText("Copy native settings snapshot").performScrollTo().assertExists()
        rule.onNode(hasText("Saved native settings text") and hasSetTextAction())
            .performScrollTo().performTextReplacement(PortableNativeSettings.export(client, mapOf("retry-wait" to 20L)))
        rule.onNodeWithText("Compare native settings").performScrollTo().performClick()
        rule.onNodeWithText("Comparison only. No settings have been applied.").assertExists()
        rule.onNodeWithText("Current: 10 seconds · Saved: 20 seconds · Different", substring = true).assertExists()
        rule.runOnIdle { authorized.value = false }
        rule.onNodeWithText("Comparison only. No settings have been applied.").assertDoesNotExist()
        rule.runOnIdle { authorized.value = true }
        rule.onNodeWithText("Transfer native settings").assertExists()
    }
}
