package io.github.gamesbyian.chunks

import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LocalAnonymousModeOptionsTest {
    @get:Rule val rule = createComposeRule()

    private class FakePort(var saved: Boolean, var engine: Boolean?, val accept: Boolean = true) : LocalAnonymousModePort {
        val calls = ArrayList<Boolean>()
        override fun saved() = saved
        override fun engine() = engine
        override fun choose(enabled: Boolean): Boolean {
            calls += enabled
            if (accept) { saved = enabled; if (engine != null) engine = enabled }
            return accept
        }
    }

    private fun waitText(text: String) = rule.waitUntil(5_000) {
        rule.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()
    }

    @Test fun offByDefaultExplainsItsLimitsAndTurnsOnOnlyWithEngineReadback() {
        val port = FakePort(saved = false, engine = false)
        rule.setContent { LocalAnonymousModeOptions(portFactory = { port }) }
        waitText("Saved: off. The running engine reports it off.")
        rule.onNodeWithText("it is not anonymity", substring = true).assertExists()
        rule.onNodeWithText("still tell from its peer ID", substring = true).assertExists()
        rule.onNodeWithText("private torrents still receive the normal user agent", substring = true).assertExists()
        rule.onNodeWithTag("$ANONYMOUS_MODE_TAG.toggle").assertHeightIsAtLeast(48.dp).assertIsOff().performClick()
        waitText("Saved: on. The running engine reports it on.")
        rule.onNodeWithTag("$ANONYMOUS_MODE_TAG.toggle").assertIsOn()
        assertEquals(listOf(true), port.calls)
    }

    @Test fun aRefusedChangeKeepsTheSavedChoiceAndSaysSo() {
        val port = FakePort(saved = false, engine = false, accept = false)
        rule.setContent { LocalAnonymousModeOptions(portFactory = { port }) }
        waitText("Saved: off.")
        rule.onNodeWithTag("$ANONYMOUS_MODE_TAG.toggle").performClick()
        waitText("The engine did not confirm the change, so the saved choice was kept (off).")
        rule.onNodeWithTag("$ANONYMOUS_MODE_TAG.toggle").assertIsOff()
    }

    @Test fun withoutARunningEngineItIsSavedForTheNextStart() {
        val port = FakePort(saved = true, engine = null)
        rule.setContent { LocalAnonymousModeOptions(portFactory = { port }) }
        waitText("Saved: on. The engine is not running; it applies when the engine starts.")
    }
}
