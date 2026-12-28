package io.github.gamesbyian.chunks

import androidx.compose.material3.Surface
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.model.UnifiedTransferQuery
import io.github.gamesbyian.chunks.model.UnifiedSortKey
import io.github.gamesbyian.chunks.model.UnifiedTransferFilter
import io.github.gamesbyian.chunks.model.EnvironmentHue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Synthetic UI acceptance only: no rTorrent, native service or physical handset. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w320dp-h700dp-mdpi")
class CombinedTransfersLargeTextTest {
    @get:Rule val rule = createComposeRule()

    private fun clickFilters() {
        rule.onNode(hasScrollToIndexAction()).performScrollToNode(
            hasTestTag(ChunksSemantics.TRANSFERS_FILTER_SORT))
        rule.onNodeWithTag(ChunksSemantics.TRANSFERS_FILTER_SORT).performScrollTo().performClick()
    }
    private fun clickBatch() {
        rule.onNode(hasScrollToIndexAction()).performScrollToNode(
            hasTestTag(ChunksSemantics.TRANSFERS_BATCH_TOOLS))
        rule.onNodeWithTag(ChunksSemantics.TRANSFERS_BATCH_TOOLS).performScrollTo().performClick()
    }

    private fun clickMoreTools() {
        rule.onNode(hasScrollToIndexAction()).performScrollToNode(hasTestTag("transfers-more-tools"))
        rule.onNodeWithTag("transfers-more-tools").performClick()
    }

    private fun show(openLocal: IntArray, back: IntArray) {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        // Explicit local-only scope is a real filtered view, so the full
        // catalog controls remain reachable even with zero native jobs.
        // Only genuinely unfiltered, unconfigured installs show Welcome.
        CombinedViewPreferences(context).save(UnifiedTransferQuery(
            scope = io.github.gamesbyian.chunks.model.EnvironmentViewScope.Only(
                setOf(io.github.gamesbyian.chunks.model.EnvironmentSnapshots.LOCAL))))
        rule.setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f, 2f)) {
                ChunksTheme {
                    Surface(color = ChunksColors.Background) {
                        CombinedTransfersScreen(
                            server = null, savedProfiles = emptyList(),
                            onOpenLocal = { openLocal[0]++ },
                            onOpenServer = null,
                            onBack = { back[0]++ })
                    }
                }
            }
        }
        // Preference IO is deliberately off-main. Never scroll an unmounted
        // filtered control while the genuine Welcome is still being replaced.
        rule.waitUntil(10_000) {
            rule.onAllNodes(hasTestTag(ChunksSemantics.TRANSFERS_FILTER_SORT)).fetchSemanticsNodes().isNotEmpty()
        }
    }

    @Test fun narrow200PercentControlsRemainScrollReachableWithNoEngineStarted() {
        val opened = intArrayOf(0)
        val backed = intArrayOf(0)
        show(opened, backed)
        clickFilters()
        TransferViewActions.tab(rule, TransferViewTab.SORT)
        rule.onNodeWithText("Sort by").assertExists()
        TransferViewActions.close(rule)

        // One tap selects at once and the next one leaves again.
        clickBatch()
        val select = rule.onNodeWithTag(ChunksSemantics.TRANSFERS_BATCH_TOOLS)
        val selectionBounds = select.getUnclippedBoundsInRoot()
        assertTrue("Selection button is at least 48dp tall", selectionBounds.bottom - selectionBounds.top >= 48.dp)
        assertEquals("On, 0 selected", select.fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.StateDescription])
        clickBatch()
        assertEquals("Off", select.fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.StateDescription])

        clickMoreTools()
        val open = rule.onNodeWithText("Device transfer controls")
        val openBounds = open.getUnclippedBoundsInRoot()
        assertTrue("Device recovery entry keeps a 48dp touch target", openBounds.bottom - openBounds.top >= 48.dp)
        open.performClick()
        assertEquals(1, opened[0])
        assertEquals(0, backed[0])
        assertNull("Read-only combined view must never start the native engine", LocalEngineHolder.current())
    }

    @Test
    @Config(sdk = [35], qualifiers = "w412dp-h892dp-mdpi")
    fun at200PercentGroupToggleAndEnvironmentColoursRemainReachable() {
        val opened = intArrayOf(0)
        val backed = intArrayOf(0)
        show(opened, backed)
        clickFilters()
        TransferViewActions.tab(rule, TransferViewTab.SORT)
        val grouping = rule.onNodeWithText("By client").performScrollTo()
        val bounds = grouping.getUnclippedBoundsInRoot()
        assertTrue("Group toggle retains its minimum touch target", bounds.bottom - bounds.top >= 48.dp)

        // The old chooser must not remain below the transfer inventory.
        rule.onNodeWithText("Client colours…").assertDoesNotExist()
        TransferViewActions.close(rule)
        clickMoreTools()
        val recovery = rule.onNodeWithText("Device transfer controls")
        val recoveryBounds = recovery.getUnclippedBoundsInRoot()
        assertTrue("Advanced device recovery entry remains 48dp tall",
            recoveryBounds.bottom - recoveryBounds.top >= 48.dp)
        assertEquals(0, opened[0])
        assertEquals(0, backed[0])
        assertNull(LocalEngineHolder.current())
    }
    @Test fun at320And200PercentFilterAndLastSortOptionNeedNoHorizontalGesture() {
        val opened = intArrayOf(0)
        val backed = intArrayOf(0)
        show(opened, backed)
        // The current-value summary opens all chips on demand, without
        // horizontal scrolling or losing the saved environment selection.
        clickFilters()
        TransferViewActions.choose(rule, "Tracker error")
        TransferViewActions.apply(rule)
        assertEquals(UnifiedTransferFilter.TRACKER_ERROR,
            CombinedViewPreferences(ApplicationProvider.getApplicationContext<android.content.Context>()).load().filter)
        TransferViewActions.open(rule, TransferViewTab.SORT)
        TransferViewActions.choose(rule, "Availability")
        TransferViewActions.apply(rule)
        assertEquals(UnifiedSortKey.AVAILABILITY,
            CombinedViewPreferences(ApplicationProvider.getApplicationContext<android.content.Context>()).load().sortKey)
        assertEquals(0, opened[0])
        assertEquals(0, backed[0])
        assertNull(LocalEngineHolder.current())
    }

    @Test
    @Config(sdk = [35], qualifiers = "w412dp-h892dp-mdpi")
    fun at412And200PercentLastPaletteChoiceIsVerticallyReachableAnd48dp() {
        val local = io.github.gamesbyian.chunks.model.EnvironmentSnapshots.LOCAL
        rule.setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f, 2f)) {
                ChunksTheme {
                    Surface(color = ChunksColors.Background) {
                        Column(Modifier.verticalScroll(rememberScrollState())) {
                            EnvironmentColourPreference(local, "Local")
                        }
                    }
                }
            }
        }
        rule.onNodeWithContentDescription("Choose colour for Local").performClick()
        val lastColour = "Local colour " + EnvironmentHue.entries.last().label
        rule.onNodeWithContentDescription(lastColour).performScrollTo()
        val swatch = rule.onNodeWithContentDescription(lastColour)
        val bounds = swatch.getUnclippedBoundsInRoot()
        assertTrue("Every palette choice retains a 48dp target",
            bounds.bottom - bounds.top >= 48.dp)
        swatch.performClick()
        rule.waitUntil(5_000) {
            EnvironmentColourStore(ApplicationProvider.getApplicationContext())
                .load().hueOf(local) == EnvironmentHue.entries.last()
        }
        assertNull(LocalEngineHolder.current())

    }

}
