package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.EnvironmentViewScope
import io.github.gamesbyian.chunks.model.UnifiedSortDirection
import io.github.gamesbyian.chunks.model.UnifiedTransferFilter
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.model.UnifiedTransferQuery
import io.github.gamesbyian.chunks.rpc.RemoteTransfer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The one-time way from a verified Add to its card, in the real Transfers screen with synthetic lists. Nothing is sent. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xxhdpi")
class AddRevealTest {
    @get:Rule val rule = createComposeRule()
    private val context get() = ApplicationProvider.getApplicationContext<android.content.Context>()
    private val wood = "https://wood.example/RPC2\u0000reader"
    private val oak = "https://oak.example/RPC2\u0000reader"
    private fun id(scope: String): EnvironmentId = EnvironmentSnapshots.serverIdOfAliasScope(scope)!!
    private fun hash(n: Int) = "%040x".format(n + 1)
    private fun row(n: Int, name: String = "Transfer %02d".format(n)) = RemoteTransfer(hash(n), name, 1000L + n, 500, false, "/d", 0, 0)
    private val reveal = AddReveal()
    private val search = mutableStateOf("")
    private var rows by mutableStateOf((0 until 30).map { row(it) })
    private var size by mutableStateOf(412 to 860)
    private var text by mutableStateOf(1f)
    private var theme by mutableStateOf(AppTheme.DARK)
    private var reads = 0
    private var reviewed: EnvironmentId? = null

    @Before fun motion() = scale(1f)
    @After fun restore() { scale(1f); ChunksColors.palette = ChunksDarkPalette; CombinedViewPreferences(context).save(UnifiedTransferQuery()) }
    private fun scale(value: Float) { android.provider.Settings.Global.putFloat(context.contentResolver,
        android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, value) }

    private fun show(query: UnifiedTransferQuery = UnifiedTransferQuery(), others: List<CombinedSavedProfile> = emptyList()) {
        CombinedViewPreferences(context).save(query)
        rule.setContent {
            ChunksTheme(theme) {
                CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, text)) {
                    Box(Modifier.requiredSize(size.first.dp, size.second.dp)) { Surface(color = ChunksColors.Background) {
                        CombinedTransfersScreen(
                            server = CombinedServerSource(wood, rows, stale = false, fullView = true,
                                observedAtEpochMillis = System.currentTimeMillis(), refresh = { reads++ }),
                            savedProfiles = others, onOpenLocal = {}, onOpenServer = {}, onBack = {},
                            showNavigationFooter = false, searchState = search, initialAddSearch = search.value,
                            onReviewAdd = { reviewed = it }, addReveal = reveal)
                    } }
                }
            }
        }
        rule.waitUntil(10_000) { there(ChunksSemantics.TRANSFERS_SEARCH) &&
            rule.onAllNodes(hasText("Finding transfers", substring = true)).fetchSemanticsNodes().isEmpty() }
        rule.waitForIdle()
        rule.mainClock.autoAdvance = false
    }

    private fun added(n: Int, scope: String = wood) {
        rule.runOnUiThread { reveal.pointAt(AddReveal.Added(UnifiedTransferKey.of(id(scope), hash(n)))) }
    }
    private fun there(tag: String) = rule.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().isNotEmpty()
    /** Steps the clock frame by frame, so that every short-lived state is seen. */
    private fun until(what: String, ms: Long = 20_000, done: () -> Boolean) {
        val end = rule.mainClock.currentTime + ms
        while (rule.mainClock.currentTime < end) { if (done()) return; rule.mainClock.advanceTimeBy(32); Thread.sleep(1) }
        throw AssertionError("$what did not happen")
    }
    private fun pulses(tag: String = "just-added"): Pair<Int, Long> {
        // Counted on the drawn strength: a rise, then a fall back to nothing.
        val start = rule.mainClock.currentTime
        until("the end", 5_000) { !there(tag) }
        return 0 to rule.mainClock.currentTime - start
    }
    private fun top(tag: String) = rule.onNodeWithTag(tag, useUnmergedTree = true).getBoundsInRoot().top - rule.onNodeWithTag(ChunksSemantics.TRANSFERS_SCREEN).getBoundsInRoot().top

    @Test fun theNewCardComesToTheTopInItsOwnPlaceAndPulsesOnce() {
        show()
        added(15)
        until("the card is pointed at") { there("just-added") }
        rule.mainClock.advanceTimeBy(300)
        rule.onRoot().captureRoboImage("build/chunks-visual/add-reveal-card.png")
        assertTrue("${top("just-added")}", top("just-added") in (-1).dp..12.dp)
        rule.onNode(hasTestTag("just-added") , true).assertExists()
        rule.onNodeWithText("Transfer added to", substring = true).assertExists()
        val (_, lasted) = pulses()
        assertTrue("three pulses of 0.5 to 0.7 s, $lasted", lasted in 1_100L..1_900L)
        // A refresh and a new composition of the row show nothing again.
        rule.runOnUiThread { rows = rows.map { it.copy() } + row(40) }
        rule.mainClock.advanceTimeBy(3_000)
        assertFalse(there("just-added"))
        assertNull(reveal.target)
        until("the words go") { rule.onAllNodes(hasText("Transfer added to", substring = true)).fetchSemanticsNodes().isEmpty() }
    }

    @Test fun aCardNearTheEndComesToTheTopTooAndTheRoomGoesWithoutAJump() {
        show(UnifiedTransferQuery(direction = UnifiedSortDirection.DESCENDING))
        added(0)
        until("the card is pointed at") { there("just-added") }
        rule.mainClock.advanceTimeBy(100)
        assertTrue("${top("just-added")}", top("just-added") in (-1).dp..12.dp)
        pulses()
        rule.onNode(hasScrollToIndexAction()).performTouchInput { swipeUp() }
        rule.mainClock.advanceTimeBy(1_000)
    }

    @Test fun groupingAndOneOfTwoClientsWithTheSameName() {
        val same = row(7, "Same name")
        rows = rows.filter { it.hash != hash(7) } + same
        val twin = CombinedSavedProfile(id(oak).value, "Oak", oak, listOnly = { listOf(row(7, "Same name")) })
        show(UnifiedTransferQuery(groupByEnvironment = true), listOf(twin))
        rule.mainClock.autoAdvance = true
        rule.waitForIdle()
        rule.mainClock.autoAdvance = false
        added(7, oak)
        until("the card is pointed at") { there("just-added") }
        assertEquals("only one card", 1, rule.onAllNodes(hasTestTag("just-added")).fetchSemanticsNodes().size)
        rule.onNodeWithText("Transfer added to", substring = true).assertExists()
        assertTrue(rule.onNodeWithText("Transfer added to", substring = true).fetchSemanticsNode().config.toString().contains("Oak"))
    }

    @Test fun aLateListIsWaitedForAndReadAgain() {
        rows = rows.filter { it.hash != hash(12) }
        show()
        added(12)
        // Stepped, so that the write above reaches composition before the effect's own clock is judged.
        until("the list is read again") { reads >= 2 }
        assertFalse("not taken for a filter", there("filter-tooltip"))
        rule.runOnUiThread { rows = (0 until 30).map { row(it) } }
        until("the card is pointed at") { there("just-added") }
    }

    @Test fun aListThatNeverShowsItIsSaidSo() {
        rows = rows.filter { it.hash != hash(12) }
        show()
        added(12)
        until("says so") { rule.onAllNodes(hasText("doesn't show it yet", substring = true)).fetchSemanticsNodes().isNotEmpty() }
        assertFalse(there("filter-tooltip"))
        assertFalse(there("just-added"))
    }

    private fun hidden(words: String, name: String) {
        added(5)
        until("the tooltip") { there("filter-tooltip") }
        rule.mainClock.advanceTimeBy(300)
        rule.onRoot().captureRoboImage("build/chunks-visual/add-reveal-$name.png")
        rule.onNode(hasText(words), true).assertExists()
        val button = rule.onNodeWithTag(ChunksSemantics.TRANSFERS_FILTER_SORT).getBoundsInRoot()
        val tip = rule.onNodeWithTag("filter-tooltip").getBoundsInRoot()
        assertTrue("directly beneath: $tip $button", (tip.top - button.bottom).value in 0f..8f)
        assertTrue("$tip under $button", tip.left <= button.left + button.height / 2 && tip.right >= button.left + button.height / 2)
        val screen = rule.onNodeWithTag(ChunksSemantics.TRANSFERS_SCREEN).getBoundsInRoot()
        assertTrue(tip.left >= screen.left && tip.right <= screen.right)
        assertFalse("nothing in the list is pointed at", there("just-added") && rule.onAllNodes(hasTestTag("just-added")).fetchSemanticsNodes().size > 1)
    }

    @Test fun aFilterIsKeptAndPointedAtBriefly() {
        show(UnifiedTransferQuery(filter = UnifiedTransferFilter.STARTED))
        hidden("Change filters to see your added transfer", "filter")
        val start = rule.mainClock.currentTime
        until("it goes by itself", 4_000) { !there("filter-tooltip") }
        assertTrue(rule.mainClock.currentTime - start in 1_000L..2_400L)
        assertEquals(UnifiedTransferFilter.STARTED, CombinedViewPreferences(context).load().filter)
    }

    @Test fun aSearchIsNamed() {
        search.value = "nothing like it"
        show()
        hidden("Clear the search to see your added transfer", "search")
        assertEquals("nothing like it", search.value)
    }

    @Test fun anotherClientIsNamed() {
        show(UnifiedTransferQuery(scope = EnvironmentViewScope.Only(setOf(EnvironmentSnapshots.LOCAL))))
        added(5)
        until("the tooltip") { there("filter-tooltip") }
        rule.onNode(hasText("Show ", substring = true) and hasText("to see your added transfer", substring = true), true).assertExists()
    }

    @Test fun narrowAndVeryLargeTextStaysInside() {
        size = 320 to 700; text = 2f; theme = AppTheme.LIGHT
        show(UnifiedTransferQuery(filter = UnifiedTransferFilter.STARTED))
        hidden("Change filters to see your added transfer", "filter-large")
    }

    @Test fun theFilterButtonStillOpensItsWindowUnderTheTooltip() {
        show(UnifiedTransferQuery(filter = UnifiedTransferFilter.STARTED))
        added(5)
        until("the tooltip") { there("filter-tooltip") }
        rule.onNodeWithTag(ChunksSemantics.TRANSFERS_FILTER_SORT).performClick()
        until("the tooltip goes", 1_000) { !there("filter-tooltip") }
    }

    @Test fun withoutMotionTheOutlineStandsStill() {
        scale(0f)
        show()
        added(15)
        until("the card is pointed at") { there("just-added") }
        rule.onNodeWithText("Transfer added to", substring = true).assertExists()
        val (_, lasted) = pulses()
        assertTrue("$lasted", lasted in 1_500L..2_100L)
    }

    @Test fun reviewOpensTheAddOfThatClient() {
        show()
        added(3)
        until("the words") { rule.onAllNodes(hasText("Review")).fetchSemanticsNodes().isNotEmpty() }
        rule.mainClock.advanceTimeBy(500)
        rule.onNodeWithText("Review").performClick()
        rule.mainClock.advanceTimeBy(100)
        assertEquals(id(wood), reviewed)
    }

    @Test fun leavingTransfersDropsIt() {
        reveal.pointAt(AddReveal.Added(UnifiedTransferKey.of(id(wood), hash(1))))
        reveal.shown(inAdd = false, inTransfers = false)
        assertNull(reveal.target); assertNull(reveal.confirmation)
    }
}
