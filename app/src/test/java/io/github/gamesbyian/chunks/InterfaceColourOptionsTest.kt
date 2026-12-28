package io.github.gamesbyian.chunks

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import io.github.gamesbyian.chunks.model.EnvironmentHue
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w390dp-h1300dp-xhdpi")
class InterfaceColourOptionsTest {
    @get:Rule val rule = createComposeRule()
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private var opened = 0
    private val theme = mutableStateOf(AppTheme.DARK)

    @After fun themeColoursAgain() { runBlocking { ColourChoices.choose(context, ColourChoices.State()) } }

    private fun show() = rule.setContent {
        ChunksTheme(theme.value) {
            androidx.compose.material3.Surface(color = ChunksColors.Background, contentColor = ChunksColors.Text) {
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)) { InterfaceColourOptions { opened++ } } }
        }
    }
    private fun tap(tag: String) = rule.onNodeWithTag(tag).performScrollTo().performClick()
    private fun choose(name: String) = rule.onNodeWithContentDescription(name).performScrollTo().performClick()
    private fun settled(state: ColourChoices.State) {
        rule.waitUntil(5_000) { ColourChoices.state == state }
        rule.waitForIdle()
    }
    private fun capture(name: String) = rule.onRoot().captureRoboImage("build/chunks-visual/colours-$name.png")

    @Test fun aColourAppliesAtOnceAndEachGroupResetsAlone() {
        show()
        capture("dark")
        tap("colours.group.STATUS")
        tap("colours.role.STATUS_PAUSED")
        choose("Status badges, Stopped colour Pink")
        settled(ColourChoices.State(mapOf(ColourRole.STATUS_PAUSED to EnvironmentHue.PINK)))
        rule.onNodeWithContentDescription("Example transfers in these colours").assertExists()
        capture("status-open")
        tap("colours.group.ACCENT")
        tap("colours.role.ACCENT")
        choose("Interface accent, Selected tabs, fields and tools colour Green")
        settled(ColourChoices.State(mapOf(ColourRole.STATUS_PAUSED to EnvironmentHue.PINK, ColourRole.ACCENT to EnvironmentHue.GREEN)))
        capture("accent-green")
        tap("colours.reset.ACCENT")
        settled(ColourChoices.State(mapOf(ColourRole.STATUS_PAUSED to EnvironmentHue.PINK)))
        tap("colours.reset")
        settled(ColourChoices.State())
        rule.onNodeWithTag("colours.reset").assertDoesNotExist()
        theme.value = AppTheme.LIGHT
        rule.waitForIdle()
        capture("light")
    }

    @Test fun ratioColoursCanBeTurnedOffAndClientsAreOpenedInTheirOwnSettings() {
        show()
        tap("colours.group.RATIO")
        capture("ratio-open")
        tap("colours.ratio")
        settled(ColourChoices.State(ratio = false))
        assertFalse(ColourChoices.state.ratio)
        rule.onNodeWithTag("colours.role.RATIO_BELOW").assertDoesNotExist()
        capture("ratio-off")
        rule.onNodeWithText("Client colours can be changed in each client's settings.").performScrollTo().assertIsDisplayed()
        tap("colours.clients")
        assertEquals(1, opened)
        assertTrue("the ratio choice was saved", context.getSharedPreferences("app-appearance", 0).contains("ratio-colours"))
    }

    @Test @Config(qualifiers = "w320dp-h2200dp-xhdpi", fontScale = 2f) fun itReadsAtTwiceTheTextSize() {
        show()
        tap("colours.group.RATES")
        capture("large")
    }
}
