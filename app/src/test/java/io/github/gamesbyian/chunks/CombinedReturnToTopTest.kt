package io.github.gamesbyian.chunks

import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.unit.Density
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.model.UnifiedTransferQuery
import io.github.gamesbyian.chunks.rpc.RemoteTransfer
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Combined Transfers must offer the same quick return-to-top as the owning lists. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w320dp-h700dp-mdpi")
class CombinedReturnToTopTest {
    @get:Rule val rule = createComposeRule()

    @Test fun deepScrollOffersAccessibleReturnToTopAtTwoHundredPercentText() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        CombinedViewPreferences(context).save(UnifiedTransferQuery())
        val transfers = (1..35).map { i ->
            RemoteTransfer(i.toString(16).padStart(40, '0'), "Transfer $i",
                1024L, 0L, false, "/fixture")
        }
        rule.setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f, 2f)) {
                ChunksTheme {
                    Surface(color = ChunksColors.Background) {
                        CombinedTransfersScreen(
                            server = CombinedServerSource(
                                aliasScope = "https://fixture.example/RPC2\u0000demo",
                                transfers = transfers, stale = false, fullView = true,
                                observedAtEpochMillis = 1L
                            ),
                            savedProfiles = emptyList(),
                            onOpenLocal = {}, onOpenServer = {}, onBack = {}
                        )
                    }
                }
            }
        }

        rule.onNodeWithContentDescription("Back to top").assertDoesNotExist()
        // #2353: scroll only once the list reports the row being scrolled to. The saved view loads off the test
        // clock, so the item set can still be settling; a count that never arrives fails with what was seen.
        var rows: Int? = null
        try {
            rule.waitUntil(10_000) {
                rows = rule.onAllNodes(hasScrollToIndexAction()).fetchSemanticsNodes().singleOrNull()?.config
                    ?.getOrElseNullable(SemanticsProperties.CollectionInfo) { null }?.rowCount
                (rows ?: 0) > 25
            }
        } catch (timeout: androidx.compose.ui.test.ComposeTimeoutException) {
            throw AssertionError("The transfer list never reported row 25; last row count: $rows", timeout)
        }
        // It stays for two seconds after the list stops, then leaves by itself.
        fun shown() = rule.onAllNodesWithContentDescription("Back to top").fetchSemanticsNodes().isNotEmpty()
        fun fling() {
            rule.onNode(hasScrollToIndexAction()).performTouchInput { swipeUp(durationMillis = 200) }
            rule.mainClock.advanceTimeBy(300)
        }
        rule.onNode(hasScrollToIndexAction()).performScrollToIndex(20)
        rule.waitForIdle()
        rule.mainClock.autoAdvance = false
        fling()
        assertTrue("while the list moves", shown())
        rule.mainClock.advanceTimeBy(15_000)
        assertTrue("two seconds after it stopped", !shown())
        fling()
        rule.onNodeWithContentDescription("Back to top").performClick()
        rule.mainClock.autoAdvance = true
        rule.waitUntil(10_000) {
            rule.onAllNodesWithContentDescription("Back to top").fetchSemanticsNodes().isEmpty()
        }
        rule.onNodeWithContentDescription("Back to top").assertDoesNotExist()
    }
}
