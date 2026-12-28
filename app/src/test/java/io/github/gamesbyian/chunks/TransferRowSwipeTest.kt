package io.github.gamesbyian.chunks

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeRight
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w320dp-h640dp-mdpi")
class TransferRowSwipeTest {
    @get:Rule val rule = createComposeRule()
    private val opened = mutableStateOf<String?>(null)
    private val reviews = mutableListOf<Pair<String, TransferRowReview>>()
    private var taps = 0

    private fun rows(count: Int = 2) = rule.setContent {
        LazyColumn(Modifier.testTag("list"), rememberLazyListState()) {
            items(count) { index ->
                TransferRowSwipe("row$index", "Job $index", opened, onReview = { reviews += "row$index" to it }) {
                    Text("Body $index", Modifier.fillMaxWidth().height(120.dp).testTag("body$index").clickable { taps++ })
                }
            }
        }
    }

    @Test fun fullSwipeOnlyRevealsAndOneRowStaysOpen() {
        rows()
        rule.onNodeWithText("Remove").assertDoesNotExist()
        rule.onNodeWithTag("body0").performTouchInput { swipeLeft() }
        rule.waitForIdle()
        assertEquals("row0", opened.value)
        assertTrue(reviews.isEmpty())
        assertEquals(0, taps)
        rule.onNodeWithTag("body1").performTouchInput { swipeLeft() }
        rule.waitForIdle()
        assertEquals("row1", opened.value)
        for (action in listOf("Move", "Remove", "Share")) rule.onNodeWithText(action).assertIsDisplayed()
        rule.onNodeWithText("Remove").performClick()
        assertEquals(listOf("row1" to TransferRowReview.REMOVE), reviews)
        assertNull(opened.value)
    }

    /** Beside a short card, at any text size: every action keeps a full touch target and part of the card stays in sight. */
    @Test fun everyActionStaysLargeEnoughAndLeavesTheCardInSight() {
        val scale = mutableStateOf(1f)
        rule.setContent {
            val density = androidx.compose.ui.platform.LocalDensity.current.density
            androidx.compose.runtime.CompositionLocalProvider(androidx.compose.ui.platform.LocalDensity provides
                androidx.compose.ui.unit.Density(density, scale.value)) {
                TransferRowSwipe("row", "Job", opened, onReview = {}) {
                    Text("Body", Modifier.fillMaxWidth().height(110.dp).testTag("body"))
                }
            }
        }
        rule.runOnIdle { opened.value = "row" }
        for (text in listOf(1f, 1.15f, 1.3f, 1.5f, 1.6f, 2f)) {
            rule.runOnIdle { scale.value = text }
            rule.waitForIdle()
            for (action in listOf("Move", "Remove", "Share")) {
                val size = rule.onNodeWithText(action).assertIsDisplayed().fetchSemanticsNode().size
                assertTrue("$action at $text: $size", size.height >= 48 && size.width >= 48)
            }
            assertTrue("card at $text", rule.onNodeWithTag("body").fetchSemanticsNode().boundsInRoot.right >= 24f)
        }
    }

    @Test fun swipeBackTapElsewhereAndVerticalScrollDoNotAct() {
        rows(20)
        rule.onNodeWithTag("body0").performTouchInput { swipeLeft() }
        rule.waitForIdle()
        // The revealed row extends past the left edge, so start inside its visible part.
        rule.onNodeWithTag("body0").performTouchInput { swipeRight(startX = right - 60f, endX = right + 120f) }
        rule.waitForIdle()
        assertNull(opened.value)
        rule.onNodeWithTag("body0").performTouchInput { swipeLeft() }
        rule.waitForIdle()
        rule.onNodeWithTag("body1").performClick()
        rule.waitForIdle()
        assertNull(opened.value)
        assertEquals(1, taps)
        rule.onNodeWithTag("list").performTouchInput { swipeUp() }
        rule.waitForIdle()
        assertNull(opened.value)
        rule.onNodeWithTag("body0").assertDoesNotExist()
        assertTrue(reviews.isEmpty())
    }

    @Test fun requestOpensOnlyTheExactClientsReviewOnceItIsReady() {
        val hash = "ab".repeat(20)
        val key = UnifiedTransferKey.of(EnvironmentId("client-a"), hash)
        val ready = mutableStateOf(false)
        val events = mutableListOf<String>()
        rule.setContent {
            Column {
                listOf("client-a", "client-b").forEach { client ->
                    OutlinedButton({}, rowReviewTarget(client, hash, TransferRowReview.REMOVE, ready.value) { events += client }) {
                        Text(client)
                    }
                }
                Text("move", rowReviewTarget("client-a", hash, TransferRowReview.MOVE, ready.value) { events += "move" })
            }
        }
        rule.runOnIdle { TransferRowReviewRequest.open(key, TransferRowReview.REMOVE) }
        rule.waitForIdle()
        assertTrue(events.isEmpty())
        rule.runOnIdle { ready.value = true }
        rule.waitForIdle()
        assertEquals(listOf("client-a"), events)
        assertNull(TransferRowReviewRequest.pending)
    }

    @Test fun unavailableReviewIsExplainedAndDropped() {
        val key = UnifiedTransferKey.of(EnvironmentId("saved"), "cd".repeat(20))
        TransferRowReviewRequest.open(key, TransferRowReview.MOVE)
        rule.setContent { TransferRowReviewNotice(key) }
        rule.mainClock.advanceTimeBy(7_000)
        rule.waitForIdle()
        rule.onNodeWithText("Move isn't available", substring = true).assertExists()
        assertNull(TransferRowReviewRequest.pending)
    }
}
