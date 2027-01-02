package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isOff
import androidx.compose.ui.test.isOn
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import io.github.gamesbyian.chunks.media.MediaTypeGroup
import io.github.gamesbyian.chunks.model.EnvironmentAvailability
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.EnvironmentTransferSnapshot
import io.github.gamesbyian.chunks.model.EnvironmentViewScope
import io.github.gamesbyian.chunks.model.TransferRowDensity
import io.github.gamesbyian.chunks.model.TransferRowField
import io.github.gamesbyian.chunks.model.TransferSortOrdering
import io.github.gamesbyian.chunks.model.UnifiedSortDirection
import io.github.gamesbyian.chunks.model.UnifiedSortKey
import io.github.gamesbyian.chunks.model.UnifiedTransferFilter
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import io.github.gamesbyian.chunks.model.UnifiedTransferQuery
import io.github.gamesbyian.chunks.rpc.RemoteTransfer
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

/** The filter window hands over one whole draft or nothing, and selecting is one tap in and one tap out. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w392dp-h800dp-xhdpi")
class TransferViewModalTest {
    @get:Rule val rule = createComposeRule()
    private val context get() = ApplicationProvider.getApplicationContext<android.content.Context>()
    private val client = EnvironmentId("client")
    private fun key(n: Int) = UnifiedTransferKey.of(client, "$n".repeat(40))
    private val source = EnvironmentTransferSnapshot(client, EnvironmentAvailability.LIVE, true, 1, (1..3).map {
        UnifiedTransferObservation(key = key(it), displayName = "Job $it", originalName = "Job $it", sizeBytes = 10, progressPpm = 5,
            started = true, downloadBytesPerSecond = 0, uploadBytesPerSecond = 0, peers = 0, clientLabels = listOf("archive"))
    })
    private val types = mapOf(key(1) to MediaTypeGroup.entries[0], key(2) to MediaTypeGroup.entries[1])
    private val collections = mapOf(key(1) to listOf("Films"), key(2) to listOf("Books"))

    @Before fun reset() {
        CombinedViewPreferences(context).save(UnifiedTransferQuery())
        CombinedViewPreferences(context).namedViews()?.forEach { CombinedViewPreferences(context).removeNamed(it) }
    }

    private var query by mutableStateOf(UnifiedTransferQuery())
    private var open by mutableStateOf(true)
    private var applied = 0
    private val session = CombinedSessionView()

    private fun window(theme: AppTheme = AppTheme.DARK, text: Float = 1f) = rule.setContent {
        CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, text)) {
            ChunksTheme(theme) {
                if (open) TransferViewModal(query, session, types, collections, listOf(source), mapOf(client to "Seedbox"), { true },
                    onDismiss = { open = false }) { query = it; applied++; open = false }
            }
        }
    }
    private fun reopen() { rule.runOnIdle { open = true }; rule.waitForIdle() }
    private fun choose(text: String) = TransferViewActions.choose(rule, text)
    private fun tab(tab: TransferViewTab) = TransferViewActions.tab(rule, tab)

    @Test fun oneApplyHandsOverEveryTabAndClosingHandsOverNothing() {
        query = UnifiedTransferQuery(scope = EnvironmentViewScope.All, environmentOrder = listOf(client))
        window()
        fun chooseAll() {
            choose("Stopped"); choose("Films · 1"); choose("archive · 3"); choose(MediaTypeGroup.entries[0].label + " · 1")
            tab(TransferViewTab.SORT); choose("Size"); choose("Smallest first"); choose("By status")
            tab(TransferViewTab.DISPLAY); choose("Roomy"); choose("Text only"); choose(TransferRowField.ADDED_DATE.label())
        }
        chooseAll()
        TransferViewActions.close(rule)
        assertEquals(0, applied)
        assertFalse(session.narrowing)
        assertEquals(UnifiedTransferQuery(environmentOrder = listOf(client)), query)

        reopen()
        // A fresh window starts from the list, not from what was dropped.
        rule.onNodeWithText("Clear filters").assertIsNotEnabled()
        chooseAll()
        assertEquals("nothing changes before Apply", UnifiedTransferFilter.ALL, query.filter)
        TransferViewActions.apply(rule)
        assertEquals(1, applied)
        assertEquals(UnifiedTransferFilter.STOPPED, query.filter)
        assertEquals("Films", session.collection)
        assertEquals("archive", session.label)
        assertEquals(MediaTypeGroup.entries[0], session.type)
        assertEquals(UnifiedSortKey.SIZE to UnifiedSortDirection.ASCENDING, query.sortKey to query.direction)
        assertTrue(query.groupByStatus && !query.groupByEnvironment)
        assertEquals(TransferRowDensity.ROOMY, query.rowPresentation.density)
        assertTrue(query.rowPresentation.textOnly && TransferRowField.ADDED_DATE in query.rowPresentation.fields)
        assertEquals(listOf(client), query.environmentOrder)
        assertTrue(transferFiltersActive(query, session))

        reopen()
        val before = query
        rule.onNodeWithText("Clear filters").assertIsEnabled().performClick()
        assertEquals("clearing waits for Apply too", before, query)
        TransferViewActions.apply(rule)
        assertFalse(transferFiltersActive(query, session))
        assertEquals("sorting, grouping and display stay", before.copy(filter = UnifiedTransferFilter.ALL), query)
    }

    @Test fun everyChoiceTheListKnowsIsOffered() {
        window()
        UnifiedTransferFilter.entries.forEach { filter -> choose(filter.label()) }
        tab(TransferViewTab.SORT)
        CombinedSortChoices.forEach { (key, label) ->
            choose(label)
            UnifiedSortDirection.entries.forEach { rule.onNodeWithText(TransferSortOrdering.label(key.orderingKind(), it)).assertExists() }
        }
        TransferGrouping.entries.forEach { choose(it.label) }
        tab(TransferViewTab.DISPLAY)
        TransferRowDensity.entries.forEach { choose(it.label()) }
        TransferRowField.entries.forEach { choose(it.label()) }
        TransferViewActions.apply(rule)
        assertEquals(TransferRowField.entries.toSet(), query.rowPresentation.fields)
        assertTrue("grouping by type is for this session", session.byType)
    }

    @Test fun aSavedViewIsPickedIntoTheDraftAndComesBackExactly() {
        val exact = UnifiedTransferQuery(filter = UnifiedTransferFilter.COMPLETE, sortKey = UnifiedSortKey.RATIO,
            direction = UnifiedSortDirection.DESCENDING, groupByEnvironment = true)
        assertTrue(CombinedViewPreferences(context).saveNamed("Done", exact))
        window()
        tab(TransferViewTab.SAVED)
        rule.waitUntil(5_000) { rule.onAllNodesWithText("Use Done").fetchSemanticsNodes().isNotEmpty() }
        choose("Use Done")
        rule.waitUntil(5_000) { rule.onAllNodesWithText("This view is ready to apply.").fetchSemanticsNodes().isNotEmpty() }
        assertEquals(0, applied)
        tab(TransferViewTab.SORT)
        rule.onNodeWithText("Ratio").performScrollTo().assertIsSelected()
        TransferViewActions.apply(rule)
        assertEquals(exact, query)
    }

    @Test fun onlyAFilterMarksTheListAsFiltered() {
        val none = CombinedSessionView()
        val plain = UnifiedTransferQuery()
        assertFalse(transferFiltersActive(plain, none))
        assertFalse(transferFiltersActive(plain.copy(sortKey = UnifiedSortKey.SIZE, direction = UnifiedSortDirection.DESCENDING,
            groupByStatus = true), CombinedSessionView(byType = true)))
        assertFalse("clients and search have their own controls in view",
            transferFiltersActive(plain.copy(search = "x", scope = EnvironmentViewScope.Only(setOf(client))), none))
        assertTrue(transferFiltersActive(plain.copy(filter = UnifiedTransferFilter.STARTED), none))
        for (one in listOf(CombinedSessionView(collection = "Films"), CombinedSessionView(type = MediaTypeGroup.entries[0]),
            CombinedSessionView(label = "archive"))) assertTrue(transferFiltersActive(plain, one))
    }

    private val label = "https://box.example/RPC2\u0000reader".let { it to serverEnvironmentLabel(it) }
    private var discovers = 0
    private val commands = mutableListOf<String>()

    private fun list() {
        val rows = listOf(RemoteTransfer("1".repeat(40), "Big Archive", 900, 900, true, "/d", 0, 10),
            RemoteTransfer("2".repeat(40), "Small Episode", 10, 5, false, "/d", null, null))
        rule.setContent { ChunksTheme { Surface(color = ChunksColors.Background) {
            CombinedTransfersScreen(server = CombinedServerSource(label.first, rows, stale = false, fullView = true,
                observedAtEpochMillis = System.currentTimeMillis(), lifecycle = CombinedServerLifecycle(begin = { true }, settled = {},
                    setStarted = { hash, _ -> commands += hash; io.github.gamesbyian.chunks.rpc.LifecycleOutcome.Verified(true) })),
                savedProfiles = emptyList(), onOpenLocal = {}, onOpenServer = {}, onDiscover = { discovers++ }, onBack = {})
        } } }
        reveal(hasContentDescription("Big Archive on ${label.second}"))
    }
    private fun reveal(matcher: androidx.compose.ui.test.SemanticsMatcher) = rule.waitUntil(10_000) {
        runCatching { rule.onNode(hasScrollToIndexAction()).performScrollToNode(matcher) }.isSuccess
    }
    private fun state(tag: String): String {
        reveal(hasTestTag(tag))
        return rule.onNodeWithTag(tag).fetchSemanticsNode().config[SemanticsProperties.StateDescription]
    }

    @Test
    @Config(qualifiers = "w1000dp-h800dp-mdpi")
    fun wideDetailsKeepsTheSameListAndFooterVisible() {
        list()
        val open = hasContentDescription("Details for Big Archive on ${label.second}")
        reveal(open)
        rule.onNode(open).performClick()
        rule.onNodeWithTag("transfers-list-pane").assertIsDisplayed()
        rule.onNodeWithTag("transfers-detail-pane").assertIsDisplayed()
        rule.onNodeWithTag(ChunksSemantics.DETAILS_SCREEN).assertIsDisplayed()
        rule.onNodeWithTag(ChunksSemantics.FOOTER_TRANSFERS).assertIsDisplayed()
        assertFalse(splitTransferDetails(1000, 2f))
        assertFalse(splitTransferDetails(412, 1f))
    }

    @Test fun oneTapSelectsAndTheNextLeavesWithoutRunningAnything() {
        list()
        assertEquals("Off", state(ChunksSemantics.TRANSFERS_BATCH_TOOLS))
        rule.onNodeWithTag(ChunksSemantics.TRANSFERS_BATCH_TOOLS).performClick()
        rule.onNodeWithText("Select…").assertDoesNotExist()
        val big = hasContentDescription("Select Big Archive on ${label.second}")
        reveal(big)
        val before = rule.onNode(big).fetchSemanticsNode().positionInRoot
        rule.onNode(big and isOff()).assertHeightIsAtLeast(48.dp).performClick()
        rule.onNode(big and isOn()).assertExists()
        assertEquals("choosing a card moves nothing", before, rule.onNode(big).fetchSemanticsNode().positionInRoot)
        for (text in listOf("1 selected", "Start…", "Stop…", "Clear", "More actions")) rule.onNodeWithText(text).assertIsDisplayed()
        rule.onNodeWithText("Remove jobs…").assertDoesNotExist()
        rule.onRoot().captureRoboImage("build/chunks-visual/selection-list.png")
        rule.onNodeWithText("More actions").performClick()
        rule.onNodeWithText("Remove jobs…").performScrollTo().assertIsDisplayed()
        rule.onRoot().captureRoboImage("build/chunks-visual/selection-more.png")
        assertEquals("On, 1 selected", state(ChunksSemantics.TRANSFERS_BATCH_TOOLS))
        rule.onNodeWithTag(ChunksSemantics.TRANSFERS_BATCH_TOOLS).performClick()
        assertEquals("Off", state(ChunksSemantics.TRANSFERS_BATCH_TOOLS))
        rule.onNodeWithTag(ChunksSemantics.TRANSFERS_BATCH_TOOLS).performClick()
        assertEquals("a new selection starts empty", "On, 0 selected", state(ChunksSemantics.TRANSFERS_BATCH_TOOLS))
        assertTrue(commands.isEmpty())
    }

    @Test fun theIndicatorFollowsTheListAndSortingLeavesItNeutral() {
        list()
        assertEquals("No filters", state(ChunksSemantics.TRANSFERS_FILTER_SORT))
        rule.onRoot().captureRoboImage("build/chunks-visual/toolbar-neutral.png")
        rule.onNodeWithTag("transfers-discover").performClick()
        assertEquals("Discover opens at once", 1, discovers)
        TransferViewActions.open(rule, TransferViewTab.SORT)
        choose("Size")
        TransferViewActions.apply(rule)
        assertEquals("No filters", state(ChunksSemantics.TRANSFERS_FILTER_SORT))
        TransferViewActions.open(rule)
        choose("Started")
        TransferViewActions.apply(rule)
        assertEquals("Filters active", state(ChunksSemantics.TRANSFERS_FILTER_SORT))
        rule.onRoot().captureRoboImage("build/chunks-visual/toolbar-filtered.png")
        TransferViewActions.open(rule)
        rule.onNodeWithText("Clear filters").performClick()
        TransferViewActions.apply(rule)
        assertEquals("No filters", state(ChunksSemantics.TRANSFERS_FILTER_SORT))
        assertEquals(UnifiedSortKey.SIZE, CombinedViewPreferences(context).load().sortKey)
    }

    private fun renders(name: String, theme: AppTheme, text: Float) {
        window(theme, text)
        for (tab in TransferViewTab.entries) {
            tab(tab)
            if (tab == TransferViewTab.FILTER) choose("Stopped")
            rule.onNode(isDialog()).captureRoboImage("build/chunks-visual/view-$name-${tab.name.lowercase()}.png")
        }
    }
    @Test fun rendersDark() = renders("dark", AppTheme.DARK, 1f)
    @Test fun rendersLight() = renders("light", AppTheme.LIGHT, 1f)
    @Test @Config(sdk = [35], qualifiers = "w320dp-h700dp-xhdpi") fun rendersNarrow() = renders("narrow", AppTheme.LIGHT, 1f)
    @Test @Config(sdk = [35], qualifiers = "w320dp-h700dp-xhdpi", fontScale = 2f) fun rendersNarrowLargeText() = renders("large", AppTheme.DARK, 2f)

    /** Checkboxes, radio buttons, fields and panels of the moulded family, in every state that changes their look. */
    private fun controls(name: String, theme: AppTheme, text: Float) {
        rule.setContent { CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, text)) {
            ChunksTheme(theme) { Surface(color = ChunksColors.Background) {
                Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (enabled in listOf(true, false)) Row {
                        for (n in 0..3) Checkbox("sample$n", n % 2 == 0, {}, enabled = enabled)
                        for (n in 0..3) RadioButton("sample$n", n % 2 == 0, {}, enabled = enabled)
                    }
                    var typed by androidx.compose.runtime.remember { mutableStateOf("") }
                    OutlinedTextField(typed, { typed = it }, label = { Text("Name shown in Chunks") }, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField("https://not a feed", {}, label = { Text("Feed address") }, isError = true,
                        supportingText = { Text("Enter a complete address.") }, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField("First line\nSecond line\nThird line", {}, label = { Text("Notes") }, minLines = 3, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField("Unavailable", {}, enabled = false, label = { Text("Folder") }, modifier = Modifier.fillMaxWidth())
                    ChunksBanner("Couldn't refresh", "Showing the last list from 10:42.", ChunksTone.ERROR)
                }
            } }
        } }
        rule.onNodeWithText("Name shown in Chunks").performTextInput("Harbour")
        rule.waitForIdle()
        rule.onRoot().captureRoboImage("build/chunks-visual/controls-$name.png")
    }
    @Test fun rendersControlsDark() = controls("dark", AppTheme.DARK, 1f)
    @Test fun rendersControlsLight() = controls("light", AppTheme.LIGHT, 1f)
    @Test fun rendersControlsLargeText() = controls("large", AppTheme.DARK, 2f)
}
