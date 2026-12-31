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
import androidx.compose.ui.test.click
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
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

    /** Remove turns into its two outcomes in the room of the three actions. The card neither moves nor starts anything. */
    @Test fun removeAsksInPlaceWithTwoEqualChoicesAndTheCardStaysWhereItIs() {
        val scale = mutableStateOf(1f)
        val row = io.github.gamesbyian.chunks.model.UnifiedTransferObservation(
            key = UnifiedTransferKey.of(EnvironmentId("client-a"), "ab".repeat(20)), displayName = "Job", originalName = "Job",
            sizeBytes = 1, progressPpm = 0, started = false, downloadBytesPerSecond = 0, uploadBytesPerSecond = 0, peers = 0, hasError = false)
        val said = mutableListOf<String>(); val started = mutableListOf<Boolean>()
        rule.setContent {
            val asking = androidx.compose.runtime.remember { mutableStateOf<String?>(null) }
            val density = androidx.compose.ui.platform.LocalDensity.current.density
            androidx.compose.runtime.CompositionLocalProvider(androidx.compose.ui.platform.LocalDensity provides
                androidx.compose.ui.unit.Density(density, scale.value)) {
                val host = RemovalHost(asking, { null }, { null }, { _, _, files -> started += files }, explain = { said += it })
                TransferRowSwipe("row", "Job", opened, removal = SwipeRemoval(host, row), onReview = { reviews += "row" to it }) {
                    Text("Body", Modifier.fillMaxWidth().height(152.dp).testTag("body").clickable { taps++ })
                }
            }
        }
        for (text in listOf(1f, 1.3f, 2f)) {
            rule.runOnIdle { scale.value = text; opened.value = "row" }
            rule.waitForIdle()
            val before = rule.onNodeWithTag("body").fetchSemanticsNode().boundsInRoot
            rule.onNodeWithText("Remove").performClick()
            rule.waitForIdle()
            assertEquals("at $text", before, rule.onNodeWithTag("body").fetchSemanticsNode().boundsInRoot)
            val keep = rule.onNodeWithTag(ChunksSemantics.TRANSFER_REMOVE_KEEP).assertIsDisplayed().fetchSemanticsNode().size
            val data = rule.onNodeWithTag(ChunksSemantics.TRANSFER_REMOVE_DATA).assertIsDisplayed().fetchSemanticsNode().size
            assertTrue("equal at $text, but for a rounded pixel: $keep $data", keep.height == data.height && kotlin.math.abs(keep.width - data.width) <= 1)
            assertTrue("$keep", keep.height >= 48 && keep.width >= 48)
            // Without its client the choice says what is missing instead of doing nothing.
            rule.onNodeWithTag(ChunksSemantics.TRANSFER_REMOVE_DATA).performClick()
            assertTrue(said.removeAt(0).startsWith("Connect to this transfer's client"))
            rule.onNodeWithContentDescription("Cancel removing Job").performClick()
            rule.waitForIdle()
            rule.onNodeWithText("Move").assertIsDisplayed()
        }
        assertTrue(started.isEmpty() && reviews.isEmpty())
        assertEquals(0, taps)
        // A tap on the moved card closes the actions and is not passed on.
        rule.runOnIdle { scale.value = 1f }
        rule.onNodeWithTag("body").performTouchInput { click(androidx.compose.ui.geometry.Offset(right - 20f, 20f)) }
        rule.waitForIdle()
        assertNull(opened.value)
        assertEquals(0, taps)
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
