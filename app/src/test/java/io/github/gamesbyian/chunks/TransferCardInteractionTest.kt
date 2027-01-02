package io.github.gamesbyian.chunks

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.click
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import io.github.gamesbyian.chunks.engine.LocalTransferState
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.EnvironmentAvailability
import io.github.gamesbyian.chunks.model.EnvironmentHue
import io.github.gamesbyian.chunks.model.EnvironmentTransferSnapshot
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import io.github.gamesbyian.chunks.model.UnifiedTransferObservations
import io.github.gamesbyian.chunks.model.UnifiedTransferQuery
import io.github.gamesbyian.chunks.rpc.RTorrentRemote
import io.github.gamesbyian.chunks.rpc.RemoteCredentials
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** A card: everyday facts collapsed, at most six controls expanded, and Move, Remove and Share only in the swipe. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w392dp-h800dp-xhdpi")
class TransferCardInteractionTest {
    @get:Rule val rule = createComposeRule()
    private val context get() = ApplicationProvider.getApplicationContext<android.content.Context>()
    private val hash = "2".repeat(40)

    @Before fun reset() {
        CombinedViewPreferences(context).save(UnifiedTransferQuery())
        DetailsShortcut.forget()
    }

    private fun has(text: String) = rule.onAllNodes(hasText(text, substring = true)).fetchSemanticsNodes().isNotEmpty()
    private fun reveal(matcher: androidx.compose.ui.test.SemanticsMatcher) = rule.waitUntil(10_000) {
        runCatching { rule.onNode(hasScrollToIndexAction()).performScrollToNode(matcher) }.isSuccess
    }

    /** One rTorrent with two transfers, shown in the real list. */
    private fun list(fake: FakeRTorrent): String {
        fake.seed(hash, "Small Episode")
        fake.seed("1".repeat(40), "Big Archive", started = true)
        val remote = RTorrentRemote(RemoteCredentials(fake.endpoint, "", ""))
        val scope = remote.addAccountScope()
        fun read() = kotlinx.coroutines.runBlocking { remote.listTransfers("main") }
        val live = mutableStateOf(read())
        rule.setContent { ChunksTheme { Surface(color = ChunksColors.Background) {
            CombinedTransfersScreen(
                server = CombinedServerSource(scope, live.value, stale = false, fullView = true,
                    observedAtEpochMillis = System.currentTimeMillis(),
                    lifecycle = CombinedServerLifecycle(begin = { true }, settled = { live.value = read() },
                        setStarted = remote::setStarted, probe = remote::probe, ownerSession = remote),
                    authenticatedSession = remote),
                savedProfiles = emptyList(), onOpenLocal = {}, onOpenServer = {}, onBack = {})
        } } }
        val row = "Small Episode on ${serverEnvironmentLabel(scope)}"
        reveal(hasContentDescription(row))
        return row
    }

    private val controls = hasAnyAncestor(hasTestTag(ChunksSemantics.TRANSFER_ROW_QUICK_CONTROLS)) and hasClickAction()

    @Test fun collapsedMonitorsAndExpandedHasExactlySixControlsWithoutTheSwipeActions() {
        FakeRTorrent().use { fake ->
            val row = list(fake)
            assertTrue(!has("Added") && !has("Limits"))
            rule.onNodeWithContentDescription(row).performClick()
            reveal(hasContentDescription("Recheck the files of Small Episode"))
            assertEquals(6, rule.onAllNodes(controls, useUnmergedTree = true).fetchSemanticsNodes().size)
            for (label in listOf("Start", "Limits", "Priority", "Files", "Organize", "Recheck"))
                rule.onNode(hasText(label) and hasClickAction() and !hasTestTag("transfer-search-mode-$label")).assertExists()
            for (label in listOf("Move", "Remove", "Share", "Pause", "Resume"))
                assertTrue(label, rule.onAllNodes(hasText(label)).fetchSemanticsNodes().isEmpty())
            for (fact in listOf("Added", "Size", "Uploaded", "Peers")) assertTrue(fact, has("$fact "))
        }
    }

    @Test fun aShortcutOpensItsOwnViewAndBackReturnsToTheList() {
        FakeRTorrent().use { fake ->
            val row = list(fake)
            rule.onNodeWithContentDescription(row).performClick()
            for ((control, section) in listOf("Speed and seeding limits of" to DetailsSection.SPEED,
                "Priority and queue of" to DetailsSection.PRIORITY, "Files of" to DetailsSection.FILES,
                "Collections and labels of" to DetailsSection.COLLECTIONS)) {
                reveal(hasContentDescription("$control Small Episode"))
                rule.onNodeWithContentDescription("$control Small Episode").performClick()
                rule.waitForIdle()
                rule.onNodeWithTag(ChunksSemantics.DETAILS_SCREEN).assertExists()
                if (section.inline) {
                    assertTrue("$section", DetailsActions.open(rule, section))
                    rule.onNodeWithTag(section.tag).assertIsDisplayed()
                } else assertTrue("$section", rule.onNodeWithTag(ChunksSemantics.DETAILS_SCREEN).fetchSemanticsNode()
                    .config[androidx.compose.ui.semantics.SemanticsProperties.PaneTitle].startsWith(section.label))
                assertNull(DetailsShortcut.pending)
                if (section.inline) androidx.test.espresso.Espresso.pressBack() else rule.onNodeWithTag(DETAILS_SECTION_BACK).performClick()
                rule.waitForIdle()
                rule.onNodeWithTag(ChunksSemantics.DETAILS_SCREEN).assertDoesNotExist()
            }
            // Details itself still opens at its dashboard.
            val details = "Details for $row"
            reveal(hasContentDescription(details))
            rule.onNodeWithContentDescription(details).performClick()
            rule.waitForIdle()
            assertEquals("Transfer details", rule.onNodeWithTag(ChunksSemantics.DETAILS_SCREEN).fetchSemanticsNode()
                .config[androidx.compose.ui.semantics.SemanticsProperties.PaneTitle])
            assertTrue(fake.methods.none { it in setOf("d.start", "d.stop", "d.erase", "d.check_hash") })
        }
    }

    @Test fun removeAsksBesideTheCollapsedCardAndCancelChangesNothing() {
        FakeRTorrent().use { fake ->
            val row = list(fake)
            val actions = rule.onNodeWithContentDescription(row).fetchSemanticsNode().config[SemanticsActions.CustomActions]
            assertEquals(listOf("Move", "Pin", "Remove", "Share"), actions.map { it.label })
            rule.runOnIdle { actions.single { it.label == "Remove" }.action() }
            rule.waitUntil(10_000) { rule.onAllNodes(hasTestTag(ChunksSemantics.TRANSFER_REMOVE_KEEP)).fetchSemanticsNodes().isNotEmpty() }
            assertTrue("the card stays collapsed", rule.onAllNodes(hasTestTag(ChunksSemantics.TRANSFER_ROW_QUICK_CONTROLS))
                .fetchSemanticsNodes().isEmpty() && !has("Limits"))
            rule.onNodeWithContentDescription("Cancel removing Small Episode").performClick()
            rule.waitForIdle()
            assertTrue(rule.onAllNodes(hasTestTag(ChunksSemantics.TRANSFER_REMOVE_KEEP)).fetchSemanticsNodes().isEmpty())
            assertTrue(fake.methods.none { it == "d.erase" })
            for (label in listOf("Move", "Pin", "Remove", "Share")) rule.onNodeWithText(label).assertIsDisplayed()
        }
    }

    /** From the swipe and from the card's own action: the stored pin of this transfer changes, and nothing reaches its client. */
    @Test fun pinningFromTheCardChangesTheStoredPinOnly() {
        FakeRTorrent().use { fake ->
            val row = list(fake)
            fun spoken() = rule.onNodeWithContentDescription(row).fetchSemanticsNode().config[SemanticsActions.CustomActions]
            fun pins() = TransferShortcuts(context).read()?.pins.orEmpty()
            rule.runOnIdle { spoken().single { it.label == "Move" } }
            val sent = fake.methods.toSet()
            rule.waitUntil(10_000) { rule.runOnIdle { spoken().firstOrNull { it.label == "Pin" }?.action?.invoke(); pins().size == 1 } }
            rule.waitUntil(10_000) { spoken().any { it.label == "Unpin" } }
            rule.onNodeWithContentDescription(row).performTouchInput { swipeLeft() }
            rule.waitForIdle()
            rule.onNodeWithContentDescription("Unpin Small Episode").performClick()
            rule.waitUntil(10_000) { pins().isEmpty() && rule.onAllNodes(hasContentDescription("Pin Small Episode")).fetchSemanticsNodes().isNotEmpty() }
            assertTrue("the card stays collapsed", rule.onAllNodes(hasTestTag(ChunksSemantics.TRANSFER_ROW_QUICK_CONTROLS)).fetchSemanticsNodes().isEmpty())
            assertTrue((fake.methods.toSet() - sent).none { it in setOf("d.start", "d.stop", "d.erase", "d.check_hash") })
        }
    }

    /** The footer row opens Details in both states of the card and never expands it. */
    @Test fun theDetailsRowOpensDetailsWhereverItIsTappedAndKeepsTheCardAsItWas() {
        val opened = mutableListOf<String>(); var toggles = 0
        val expanded = mutableStateOf(false)
        rule.setContent { ChunksTheme { CombinedTransferRow(remoteRow, "Seedbox", EnvironmentHue.CYAN,
            source = EnvironmentTransferSnapshot(remoteRow.key.environment, EnvironmentAvailability.LIVE, true, System.currentTimeMillis(),
                listOf(remoteRow)), onDetails = { opened += "details" }, expanded = expanded.value, onToggleExpanded = { toggles++ }) } }
        val row = hasContentDescription("Details for ", substring = true)
        for (open in listOf(false, true)) {
            rule.runOnIdle { expanded.value = open }
            val bounds = rule.onNode(row).fetchSemanticsNode().boundsInRoot
            val card = rule.onRoot().fetchSemanticsNode().boundsInRoot
            assertTrue("the whole width answers", bounds.width > card.width * .9f)
            rule.onNode(row).performTouchInput { click(androidx.compose.ui.geometry.Offset(30f, height / 2f)) }
            rule.onNode(row).performTouchInput { click(androidx.compose.ui.geometry.Offset(width - 30f, height / 2f)) }
        }
        assertEquals(4, opened.size)
        assertEquals(0, toggles)
    }

    /** Both ways to tell the client apart, in every combination, with the client still said to a screen reader. */
    @Test fun identificationChoicesKeepTheClientSpokenAndLeaveNoGap() {
        val every = listOf(true to true, true to false, false to true, false to false)
        fun choose(stripe: Boolean, name: Boolean) = kotlinx.coroutines.runBlocking {
            InterfaceDisplay.choose(context, DisplayOption.CLIENT_STRIPE, stripe)
            InterfaceDisplay.choose(context, DisplayOption.CLIENT_NAME, name)
        }
        try {
            choose(true, true)
            rule.setContent { ChunksTheme { Surface(color = ChunksColors.Canvas) { Column(Modifier.padding(12.dp)) {
                Card(remoteRow, false, EnvironmentHue.CYAN, null, false) } } } }
            for ((stripe, name) in every) {
                rule.runOnIdle { choose(stripe, name) }
                rule.waitForIdle()
                assertEquals("$stripe $name", name, rule.onAllNodes(hasText("Seedbox", substring = true), useUnmergedTree = true)
                    .fetchSemanticsNodes().isNotEmpty())
                rule.onNode(hasContentDescription("${remoteRow.displayName} on Seedbox")).assertExists()
                rule.onRoot().captureRoboImage("build/chunks-visual/card-identity-$stripe-$name.png")
                InterfaceDisplay.load(context)
                assertEquals("kept over a restart", stripe to name, DisplayOption.CLIENT_STRIPE.on to DisplayOption.CLIENT_NAME.on)
            }
        } finally { choose(true, true) }
    }

    @Test fun shareOpensTheSharingView() {
        FakeRTorrent().use { fake ->
            val row = list(fake)
            val actions = rule.onNodeWithContentDescription(row).fetchSemanticsNode().config[SemanticsActions.CustomActions]
            rule.runOnIdle { actions.single { it.label == "Share" }.action() }
            rule.waitForIdle()
            assertTrue(rule.onNodeWithTag(ChunksSemantics.DETAILS_SCREEN).fetchSemanticsNode()
                .config[androidx.compose.ui.semantics.SemanticsProperties.PaneTitle].startsWith("Share"))
        }
    }

    @Test fun recheckAsksTheExactClientOnceAndNeverClaimsMoreThanItKnows() {
        FakeRTorrent().use { fake ->
            val row = list(fake)
            rule.onNodeWithContentDescription(row).performClick()
            reveal(hasContentDescription("Recheck the files of Small Episode"))
            rule.onNodeWithContentDescription("Recheck the files of Small Episode").performClick()
            // The fixture does not answer the reads that must come first, so the check is refused and nothing is sent.
            rule.waitUntil(15_000) { has("Check files") && rule.onAllNodes(hasText("Recheck")).fetchSemanticsNodes().isNotEmpty() }
            rule.waitForIdle()
            assertTrue(fake.calls.count { it.first == "d.check_hash" } <= 1)
            assertTrue(fake.calls.none { it.first == "d.check_hash" && it.second.firstOrNull() != hash })
            assertTrue("a check is not a Start", fake.methods.none { it == "d.start" || it == "d.stop" })
        }
    }

    private fun local(stopped: Boolean, error: String? = null) = UnifiedTransferObservations.fromLocal(EnvironmentSnapshots.LOCAL,
        LocalTransferStatus("ab".repeat(20), "Field Recordings, Spring Collection", if (stopped) LocalTransferState.DOWNLOADING else
            LocalTransferState.DOWNLOADING, stopped, 530_000, 4_300_000_000, 2_279_000_000, 2_279_000_000, 734_000_000, 14,
            "/storage/Download/Chunks", error, downloadPayloadRateBytesPerSecond = if (stopped) 0 else 3_400_000,
            uploadPayloadRateBytesPerSecond = if (stopped) 0 else 420_000, addedAtEpochMillis = 1_766_700_000_000,
            nativeReviewToken = "gen-7"))

    private val remoteRow = UnifiedTransferObservation(key = UnifiedTransferKey.of(EnvironmentId("seedbox"), "cd".repeat(20)),
        displayName = "Open Movie Archive 2160p", originalName = "Open Movie Archive 2160p", sizeBytes = 61_000_000_000,
        progressPpm = 1_000_000, started = true, downloadBytesPerSecond = 0, uploadBytesPerSecond = 1_900_000, peers = 31,
        hasError = false, ratioThousandths = 2_410, uploadedBytes = 147_000_000_000, addedAtEpochMillis = 1_764_000_000_000,
        finishedAtEpochMillis = 1_764_000_000_000 + 8_279_000,
        reportedSaveFolder = "/d")

    @Test fun recheckFollowsTheRulesOfItsClient() {
        assertEquals(RowRecheck.Ready, rowRecheck(local(true), true, running = false, busy = false))
        assertTrue((rowRecheck(local(false), true, running = false, busy = false) as RowRecheck.Blocked).reason.startsWith("Stop this transfer"))
        assertEquals(RowRecheck.Ready, rowRecheck(remoteRow, true, running = false, busy = false))
        assertTrue(rowRecheck(remoteRow, false, running = false, busy = false) is RowRecheck.Blocked)
        assertEquals(RowRecheck.Busy, rowRecheck(remoteRow, true, running = false, busy = true))
        assertEquals(RowRecheck.Running, rowRecheck(remoteRow, true, running = true, busy = true))
        assertTrue(rowRecheck(remoteRow.copy(metadataPending = true), true, running = false, busy = false) is RowRecheck.Blocked)
        assertNull("an unidentified local job is never checked", localRecheckOwner(local(true).copy(localRegistration = null)))
    }

    @Test fun aRemoteRecheckIsOneRequestToTheExactClientOnly() = kotlinx.coroutines.runBlocking {
        val client = DetailsFixtureClient()
        val row = remoteRow.copy(key = UnifiedTransferKey.of(EnvironmentId("card-recheck"), client.hash))
        val target = ProtocolMoveTarget("card-recheck", "Seedbox") { io.github.gamesbyian.chunks.rpc.ClientOperations(client, 3, 1) }
        assertTrue(BatchRequests.checkOne(row, emptyMap()) { true }.single().endsWith("Nothing was sent."))
        BatchRequests.checkOne(row, mapOf(target.id to target)) { false }
        assertEquals(emptyList<String>(), client.writes.toList())
        val said = BatchRequests.checkOne(row, mapOf(target.id to target)) { true }
        assertEquals(listOf("recheck"), client.writes.toList())
        assertTrue("$said", said.none { "confirmed" in it || row.displayName in it })
    }

    @Test fun anErrorOffersDiagnoseInPlaceOfOrganize() {
        cards(AppTheme.DARK, 1f, "error", listOf(remoteRow.copy(hasError = true) to true))
        assertEquals(6, rule.onAllNodes(controls, useUnmergedTree = true).fetchSemanticsNodes().size)
        rule.onNodeWithText("Diagnose").assertExists()
        rule.onNodeWithText("Organize").assertDoesNotExist()
    }

    @Test fun rendersDark() {
        cards(AppTheme.DARK, 1f, "dark", everyday)
        // Only the complete transfer, whose client recorded both dates, says how long it took.
        rule.onNode(hasText("Finished in 2 hours, 17 minutes", substring = true)).assertExists()
    }
    @Test fun rendersLight() = cards(AppTheme.LIGHT, 1f, "light", everyday)
    @Test @Config(sdk = [35], qualifiers = "w320dp-h1400dp-xhdpi")
    fun rendersLargeText() = cards(AppTheme.DARK, 2f, "large", listOf(local(false) to true, remoteRow to false), swiped = 1)
    @Test fun rendersSwiped() = cards(AppTheme.DARK, 1f, "swiped", listOf(local(true) to false, remoteRow to false), swiped = 0)
    @Test fun rendersSwipedLightExpanded() = cards(AppTheme.LIGHT, 1f, "swiped-light", listOf(remoteRow to false, local(true) to true), swiped = 1)

    /** Neighbouring cards of different clients: one straight left edge, bands of one width, and corners of their own. */
    @Test fun rendersNeighboursDark() = cards(AppTheme.DARK, 1f, "neighbours-dark", neighbours, swiped = 3)
    @Test fun rendersNeighboursLight() = cards(AppTheme.LIGHT, 1f, "neighbours-light", neighbours)
    @Test fun rendersSelecting() = cards(AppTheme.DARK, 1f, "selecting", neighbours, selected = setOf(0, 2))
    @Test fun rendersSelectingWithoutPictures() = cards(AppTheme.LIGHT, 1f, "selecting-text", neighbours, selected = setOf(1), textOnly = true)

    private val neighbours get() = listOf("Open Movie Archive 2160p", "Field Recordings, Spring Collection.flac", "Public Domain Reader.epub",
        "Harbour Lights S02E07 1080p", "Linux distribution 42 x86_64.iso", "Garden Atlas").mapIndexed { at, name ->
        remoteRow.copy(key = UnifiedTransferKey.of(EnvironmentId("client$at"), "%040x".format(at * 77 + 5)), displayName = name,
            originalName = name, progressPpm = 160_000 * (at + 1)) to (at == 1)
    }

    private val everyday get() = listOf(local(false) to false, local(true, "Disk full").let { it.copy(hasError = false) } to true,
        remoteRow to true)

    private fun cards(theme: AppTheme, text: Float, name: String, rows: List<Pair<UnifiedTransferObservation, Boolean>>, swiped: Int? = null,
                      selected: Set<Int>? = null, textOnly: Boolean = false) {
        rule.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, text)) {
                ChunksTheme(theme) { Surface(color = ChunksColors.Canvas) { Column(Modifier.fillMaxWidth().background(ChunksColors.Canvas)
                    .verticalScroll(rememberScrollState()).padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    val open = androidx.compose.runtime.remember { mutableStateOf(swiped?.let { "card$it" }) }
                    rows.forEachIndexed { at, (row, expanded) -> TransferRowSwipe("card$at", row.displayName, open, pin = TransferPin(at % 2 == 1, false, null) {}, onReview = {}) {
                        Card(row, expanded, EnvironmentHue.entries[at * 2 % EnvironmentHue.entries.size], selected?.contains(at), textOnly)
                    } }
                } } }
            }
        }
        rule.waitForIdle()
        rule.onRoot().captureRoboImage("build/chunks-visual/cards-$name.png")
        if (swiped != null) for (action in listOf("Move", if (swiped % 2 == 1) "Unpin" else "Pin", "Remove", "Share")) rule.onNodeWithText(action).assertIsDisplayed()
    }

    @Composable
    private fun Card(row: UnifiedTransferObservation, expanded: Boolean, hue: EnvironmentHue, selection: Boolean?, textOnly: Boolean) {
        val label = if (row.key.environment == EnvironmentSnapshots.LOCAL) "This device" else "Seedbox"
        CombinedTransferRow(row, label, hue, selection = selection,
            presentation = io.github.gamesbyian.chunks.model.TransferRowPresentation(textOnly = textOnly), source = EnvironmentTransferSnapshot(
            row.key.environment, EnvironmentAvailability.LIVE, true, System.currentTimeMillis(), listOf(row)), onDetails = {}, expanded = expanded && selection == null,
            onToggleExpanded = if (selection == null) ({}) else null,
            controls = if (selection != null) null else { open -> TransferRowControls(row, open, fresh = true, connected = true,
                recheck = rowRecheck(row, true, running = false, busy = false), onRecheck = {}, notes = emptyList(), open = {}) { cell ->
                    ActionTile(if (row.started == true) "Stop" else "Start", if (row.started == true) ChunksColors.Purple else
                        ChunksColors.Green, {}, cell, icon = if (row.started == true) R.drawable.chunks_glyph_stop else
                        R.drawable.chunks_glyph_play, compact = true, identity = "Start/Stop")
                }
            })
    }
}
