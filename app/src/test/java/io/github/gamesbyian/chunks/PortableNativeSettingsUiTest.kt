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
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PortableNativeSettingsUiTest {
    @get:Rule val rule = createComposeRule()

    @Test fun reviewableSavedValueOnlyOpensDraftAfterExplicitTap() {
        val client = PortableNativeSettings.Client.BIGLYBT
        val owner = Any()
        var draft: NativeSettingsDraft? = null
        rule.setContent { ChunksTheme {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                PortableNativeSettingsControls(client, owner,
                    mapOf("speed-limit-down" to 20L, "speed-limit-up" to 40L),
                    reviewable = { key, value -> key == "speed-limit-down" && value == 50L },
                    onReview = { draft = it }) { true }
            }
        } }
        rule.onNodeWithText("Transfer native settings").performClick()
        rule.onNode(hasText("Saved native settings text") and hasSetTextAction()).performScrollTo()
            .performTextReplacement(PortableNativeSettings.export(client,
                mapOf("speed-limit-down" to 50L, "speed-limit-up" to 80L)))
        rule.onNodeWithText("Compare native settings").performScrollTo().performClick()
        assertNull(draft)
        rule.onNodeWithText("Review saved Reported upload limit", substring = true).assertDoesNotExist()
        rule.onNodeWithText("Review saved Download speed limit: 50 KiB/s").performScrollTo().performClick()
        assertEquals("speed-limit-down", draft?.key)
        assertEquals(50L, requireNotNull(draft).value)
    }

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
