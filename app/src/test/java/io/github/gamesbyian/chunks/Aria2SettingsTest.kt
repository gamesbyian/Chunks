package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import io.github.gamesbyian.chunks.rpc.Aria2GlobalLimits
import io.github.gamesbyian.chunks.rpc.Aria2Limit
import io.github.gamesbyian.chunks.rpc.Aria2WaitingQueue
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class Aria2SettingsTest {
    @get:Rule val rule = createComposeRule()
    private val sent = mutableListOf<Pair<Aria2Limit, Long>>()

    private fun open(active: Int) {
        val values = JSONObject().put("max-concurrent-downloads", "5")
            .put("max-overall-download-limit", "0").put("max-overall-upload-limit", "65537")
        val limits = Aria2GlobalLimits.from(Any(), values, Aria2WaitingQueue(active, 0, emptyList()))
        rule.setContent {
            ChunksTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Aria2LimitForm("Studio", limits) { field, target -> sent += field to target }
                }
            }
        }
    }

    private fun click(label: String) = rule.onNodeWithText(label).performScrollTo().performClick()

    @Test fun blockerNavigationUsesOriginalPagesAndWraps() {
        val reasons = List(18) { if (it == 0 || it == 17) listOf("Waiting") else emptyList() }
        val pages = mutableListOf<Int>()
        rule.setContent { ChunksTheme { Column(Modifier.verticalScroll(rememberScrollState())) { QueueBlockers(reasons) { pages.add(it) } } } }
        click("Show position 1 in queue")
        click("Next blocking job")
        click("Show position 18 in queue")
        click("Next blocking job")
        click("Show position 1 in queue")
        assertEquals(listOf(0, 2, 0), pages)
        assertTrue(sent.isEmpty())
    }

    @Test fun concurrencyIsIdleOnlyAndRequiresReviewEvenForOneSlot() {
        open(0)
        click("Change Concurrent downloads")
        val input = rule.onNode(hasSetTextAction())
        input.performTextReplacement("0")
        rule.onNodeWithText("Review aria2 limit").assertIsNotEnabled()
        input.performTextReplacement("1")
        click("Review aria2 limit")
        rule.onNodeWithText("Concurrent downloads on Studio · 5 → 1").assertExists()
        click("Cancel")
        assertTrue(sent.isEmpty())
    }

    @Test fun rateZeroMeansUnlimitedAndDoesNotOfferAnActiveQueueChange() {
        open(1)
        rule.onNodeWithText("Change Concurrent downloads").assertIsNotEnabled()
        click("Change Overall upload")
        rule.onNode(hasSetTextAction()).performTextReplacement("0")
        click("Review aria2 limit")
        rule.onNodeWithText("Overall upload on Studio · 65537 bytes/s → Unlimited").assertExists()
        assertTrue(sent.isEmpty())
        click("Apply aria2 limit")
        assertEquals(listOf(Aria2Limit.UPLOAD to 0L), sent)
    }
}
