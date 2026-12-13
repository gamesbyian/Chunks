package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.engine.LocalSessionStatistics
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h640dp")
class SessionStatisticsPanelTest {
    @get:Rule val rule = createComposeRule()

    @Test fun sampleOnlyOnRequestAndDiscardOldValuesIfEngineChanges() {
        val owner = java.util.concurrent.atomic.AtomicReference(LocalSessionStatistics())
        val calls = java.util.concurrent.atomic.AtomicInteger()
        rule.setContent {
            ChunksTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    SessionStatisticsPanel(owner::get) {
                        if (calls.incrementAndGet() == 2) owner.set(LocalSessionStatistics())
                        LocalSessionStatistics.report(mapOf("net.recv_payload_bytes" to 42L))
                    }
                }
            }
        }
        val read = rule.onNodeWithText("Read engine statistics")
        read.assertHeightIsAtLeast(48.dp)
        org.junit.Assert.assertEquals(0, calls.get())
        read.performClick()
        rule.waitUntil(5_000) { rule.onAllNodesWithText("Copy engine statistics").fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText("Received payload bytes · 42").performScrollTo().assertExists()
        rule.onNodeWithText("Refresh engine statistics").performScrollTo().performClick()
        rule.waitUntil(5_000) {
            rule.onAllNodesWithText("No current sample. Check that the engine is running and refresh.")
                .fetchSemanticsNodes().isNotEmpty()
        }
        rule.onNodeWithText("Received payload bytes · 42").assertDoesNotExist()
        rule.onNodeWithText("Copy engine statistics").assertDoesNotExist()
    }

    @Test fun intervalHasSeparateCopyAndDropsOnHide() {
        val source = LocalSessionStatistics()
        rule.setContent {
            ChunksTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    SessionStatisticsPanel({ source }, measure = { listOf("Received payload bytes · 17 B/s") })
                }
            }
        }
        rule.onNodeWithText("Measure rates and peer errors").performScrollTo().assertHeightIsAtLeast(48.dp).performClick()
        rule.waitUntil(5_000) { rule.onAllNodesWithText("Copy rates and peer errors").fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText("Received payload bytes · 17 B/s").performScrollTo().assertExists()
        rule.onNodeWithText("Copy engine statistics").assertDoesNotExist()
        rule.onNodeWithText("Hide engine statistics").performScrollTo().performClick()
        rule.onNodeWithText("Received payload bytes · 17 B/s").assertDoesNotExist()
        rule.onNodeWithText("Copy rates and peer errors").assertDoesNotExist()
    }
}
