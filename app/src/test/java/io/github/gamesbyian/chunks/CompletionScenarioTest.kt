package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import io.github.gamesbyian.chunks.LocalCompletionWatches.Rule
import org.junit.Rule as TestRule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xxhdpi")
class CompletionScenarioTest {
    @get:TestRule val ui = createComposeRule()

    @Test fun unknownBatteryBoundaryAndClosingSimulation() {
        ui.setContent {
            ChunksTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    CompletionScenario(Rule("Test", requireWifi = true, minimumBatteryPercent = 50), true)
                }
            }
        }
        fun press(label: String) = ui.onNodeWithText(label).performScrollTo().performClick()
        fun result(text: String) = ui.onNodeWithText(text, substring = true).assertExists()
        press("Try different device conditions")
        result("Conditions are unknown")
        press("Wi-Fi · yes")
        val battery = ui.onNodeWithText("Simulated battery percent")
        battery.performTextReplacement("49")
        result("would block the rule")
        battery.performTextReplacement("50")
        result("would allow the rule")
        press("Wi-Fi · no")
        result("would block the rule")
        press("Close simulation")
        press("Try different device conditions")
        result("Conditions are unknown")
    }
}
