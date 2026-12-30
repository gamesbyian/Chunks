package io.github.gamesbyian.chunks

import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Surface
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.EnvironmentAvailability
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.EnvironmentTransferSnapshot
import io.github.gamesbyian.chunks.model.UnifiedTransferDetail
import io.github.gamesbyian.chunks.model.UnifiedTransferDetails
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import io.github.gamesbyian.chunks.model.UnifiedTransferObservations
import io.github.gamesbyian.chunks.engine.LocalTransferState
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.rpc.*
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** A client that can do everything, and says what it was asked. */
internal class DetailsFixtureClient : TorrentClient {
    val hash = "d".repeat(40)
    val reads = CopyOnWriteArrayList<String>()
    val writes = CopyOnWriteArrayList<String>()
    override val kind = TorrentClientKind.TRANSMISSION
    override val reportsTrackerStatus get() = true
    override suspend fun trackerStatus(hash: String) =
        io.github.gamesbyian.chunks.model.TrackerFacts(2, 0, 0, 2).also { reads += "trackers" }
    override suspend fun session() = ClientSessionInfo(kind, "4.0.6", "/d", ClientCapability.entries.toSet())
    override suspend fun torrents() = listOfNotNull(torrent(hash))
    @Volatile var folder = "/d"
    override suspend fun torrent(hash: String) =
        ClientTorrent(this.hash, "Field recordings", ClientRunState.DOWNLOADING, 100, 40, 1, 1, folder)
    override suspend fun files(hash: String): List<ClientFile> {
        reads += "files"
        return (0..5).map {
            ClientFile(it, "Field recordings/Disc ${it / 3 + 1}/${it + 1} - Morning by the river.flac", 40_000_000L + it,
                it * 6_000_000L, ClientFilePriority.entries[it % 4])
        }
    }
    override suspend fun add(request: ClientAddRequest) { writes += "add" }
    override suspend fun setStarted(hash: String, started: Boolean) { writes += "started:$started" }
    override suspend fun remove(hash: String, deleteData: Boolean) { writes += "remove" }
    override suspend fun setFilePriorities(hash: String, priorities: Map<Int, ClientFilePriority>) { writes += "priorities" }
    override suspend fun setLocation(hash: String, directory: String, moveData: Boolean) { writes += "location"; folder = directory }
    override suspend fun recheck(hash: String) { writes += "recheck" }
}

/** Details opens as a dashboard. Its views hold everything else, read when opened, and keep what was begun in them. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w392dp-h800dp-mdpi")
class TransferDetailsSectionsTest {
    @get:Rule val rule = createComposeRule()
    private val client = DetailsFixtureClient()
    private val key = UnifiedTransferKey.of(EnvironmentId("sections-remote"), client.hash)
    private var back: androidx.activity.OnBackPressedDispatcher? = null

    private fun detail(key: UnifiedTransferKey = this.key, availability: EnvironmentAvailability = EnvironmentAvailability.LIVE): UnifiedTransferDetail {
        val now = System.currentTimeMillis()
        return UnifiedTransferDetails.resolve(key, listOf(EnvironmentTransferSnapshot(key.environment, availability, true, now,
            listOf(UnifiedTransferObservation(key = key, displayName = "Field recordings", originalName = "Field recordings",
                sizeBytes = 240_000_015, progressPpm = 375_000, started = true, downloadBytesPerSecond = 900_000,
                uploadBytesPerSecond = 0, peers = 12, hasError = false, ratioThousandths = 120, reportedSaveFolder = "/d")))), null, now)
    }

    private val shown = mutableStateOf(detail())
    private val removing = mutableStateOf(false)

    private fun show() {
        rule.setContent { ChunksTheme { Surface {
            back = LocalOnBackPressedDispatcherOwner.current?.onBackPressedDispatcher
            UnifiedTransferDetailPanel(shown.value, "Seedbox", onBack = {}, privateOwnerScope = "sections",
                removal = { _, cell -> ActionTile("Remove", ChunksColors.Red, {}, cell) }, removing = removing.value,
                onCheckCapabilities = { client.reads += "capabilities" }, onInspectStall = { client.reads += "stall" },
                exactServerOperations = {
                    ProtocolClientOperationsPanel(hash = client.hash, clientLabel = "Seedbox", sourceClientId = "sections",
                        observedStarted = true, current = true, sourceGeneration = "sections",
                        receiptOwner = ProtocolOperationReceiptOwner(), createOperations = { ClientOperations(client, 3, 1) },
                        onChanged = {}, removeHosted = true, observedDownloadDirectory = "/d", transferName = "Field recordings",
                        copyOwner = DetailCopyOwner(Unit) { true })
                })
        } } }
        rule.waitUntil(10_000) { rule.onAllNodes(hasText("Recheck")).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun pane() = rule.onNode(hasTestTag(ChunksSemantics.DETAILS_SCREEN)).fetchSemanticsNode()
        .config[SemanticsProperties.PaneTitle]
    private fun wait(text: String) = rule.waitUntil(10_000) {
        rule.onAllNodes(hasText(text, substring = true)).fetchSemanticsNodes().isNotEmpty() }

    @Test fun pairedButtonsSpanCollapsedSectionsAndKeepTheTallestRowHeight() {
        rule.setContent {
            DetailsColumn(Modifier.width(320.dp)) {
                Box(Modifier.pairInDetails().fillMaxWidth().height(40.dp).testTag("left"))
                DetailsColumn(shown = false) { Box(Modifier.height(100.dp)) }
                Box(Modifier.pairInDetails().fillMaxWidth().height(60.dp).testTag("right"))
                Box(Modifier.fillMaxWidth().height(20.dp).testTag("separator"))
                Box(Modifier.pairInDetails().fillMaxWidth().height(40.dp).testTag("single"))
            }
        }
        val left = rule.onNodeWithTag("left").getUnclippedBoundsInRoot()
        val right = rule.onNodeWithTag("right").getUnclippedBoundsInRoot()
        val separator = rule.onNodeWithTag("separator").getUnclippedBoundsInRoot()
        val single = rule.onNodeWithTag("single").getUnclippedBoundsInRoot()
        assertEquals(left.top, right.top)
        assertEquals(8.dp, right.left - left.right)
        assertEquals(10.dp, separator.top - maxOf(left.bottom, right.bottom))
        assertEquals(10.dp, single.top - separator.bottom)
        assertEquals(separator.right - separator.left, single.right - single.left)
    }

    @Test fun theDashboardHasTheEverydayActionsAndReadsNothingMore() {
        show()
        for (action in listOf("Stop", "Files", "Recheck", "Remove")) rule.onNodeWithText(action).assertExists()
        // This client reports neither a queue nor a priority, and there is no other client to copy to.
        val absent = setOf(DetailsSection.PRIORITY, DetailsSection.COPY)
        for (section in absent) rule.onNode(hasTestTag(section.tag)).assertDoesNotExist()
        for (section in DetailsSection.entries - absent) rule.onNode(hasTestTag(section.tag)).assertExists()
        assertEquals("Transfer details", pane())
        assertEquals("a closed view reads nothing", emptyList<String>(), client.reads.toList())
        assertEquals(emptyList<String>(), client.writes.toList())
    }

    @Test fun anOpenedViewReadsOnceByItselfAndNeverWrites() {
        show()
        DetailsActions.section(rule, DetailsSection.FILES)
        wait("Morning by the river")
        DetailsActions.section(rule, DetailsSection.PEERS)
        rule.waitUntil(10_000) { "trackers" in client.reads }
        DetailsActions.section(rule, DetailsSection.DIAGNOSTICS)
        rule.waitUntil(10_000) { "capabilities" in client.reads && "stall" in client.reads }
        for (section in listOf(DetailsSection.FILES, DetailsSection.PEERS, DetailsSection.DIAGNOSTICS))
            DetailsActions.section(rule, section)
        rule.waitForIdle()
        assertEquals("coming back shows what was read", client.reads.distinct(), client.reads.toList())
        assertEquals("opening a view never changes the transfer", emptyList<String>(), client.writes.toList())
    }

    @Test fun severalPartsStayOpenUnderTheirOwnHeadingsInOrder() {
        show()
        for (section in listOf(DetailsSection.STORAGE, DetailsSection.PEERS, DetailsSection.HISTORY)) {
            rule.onNode(hasTestTag(section.tag)).performScrollTo().performClick()
            rule.waitForIdle()
        }
        wait("Save folder:"); wait("Changes seen"); wait("Trackers")
        fun top(matcher: SemanticsMatcher) = rule.onAllNodes(matcher)[0].fetchSemanticsNode().positionInRoot.y
        val order = listOf(top(hasTestTag(DetailsSection.PEERS.tag)), top(hasText("Trackers", substring = true) and !hasTestTag(DetailsSection.PEERS.tag)),
            top(hasTestTag(DetailsSection.PIECES.tag)), top(hasTestTag(DetailsSection.STORAGE.tag)), top(hasText("Save folder:", substring = true)),
            top(hasTestTag(DetailsSection.HISTORY.tag)), top(hasText("Changes seen", substring = true)))
        assertEquals(order.sorted(), order)
        for (section in DetailsSection.entries.filter { it.inline && it != DetailsSection.PRIORITY })
            assertEquals(section.label, section in setOf(DetailsSection.STORAGE, DetailsSection.PEERS, DetailsSection.HISTORY), DetailsActions.open(rule, section))
        // Folding one leaves the others.
        rule.onNode(hasTestTag(DetailsSection.STORAGE.tag)).performScrollTo().performClick()
        rule.waitForIdle()
        assertTrue(rule.onAllNodes(hasText("Save folder:", substring = true)).fetchSemanticsNodes().isEmpty())
        assertTrue(DetailsActions.open(rule, DetailsSection.PEERS))
    }

    @Test fun copyAndShareStandUnderTheEverydayActionsAndPiecesSaysWhatItKnows() {
        show()
        rule.onNode(hasTestTag(DetailsSection.SHARE.tag)).performScrollTo().performClick()
        rule.waitForIdle()
        assertEquals("Share, transfer details", pane())
        DetailsActions.section(rule, DetailsSection.PIECES)
        wait("which pieces it has")
        assertEquals(emptyList<String>(), client.writes.toList())
    }

    @Test fun everyFormerFunctionHasItsView() {
        show()
        fun at(section: DetailsSection, vararg texts: String) {
            DetailsActions.section(rule, section)
            for (text in texts) { wait(text); rule.onAllNodes(hasText(text, substring = true))[0].assertExists() }
        }
        at(DetailsSection.FILES, "Filter files by path", "Apply 0 priority changes")
        at(DetailsSection.PEERS, "Trackers")
        at(DetailsSection.SPEED, "Speed history")
        at(DetailsSection.STORAGE, "Save folder:", "New absolute folder on Seedbox")
        at(DetailsSection.SHARE, "Share magnet link")
        at(DetailsSection.COLLECTIONS, "Collections: none")
        at(DetailsSection.NOTES, "Edit private note", "Track outcome")
        at(DetailsSection.HISTORY, "Changes seen")
        at(DetailsSection.DIAGNOSTICS, "Diagnose slow download", "Why is this transfer inactive?", "Exact infohash:",
            "Capabilities in this client")
    }

    @Test fun aFoldedPartAndAViewThatWasLeftKeepTheirDrafts() {
        show()
        DetailsActions.section(rule, DetailsSection.NOTES)
        assertEquals("it unfolds in place", "Transfer details", pane())
        wait("Edit private note")
        rule.onNodeWithText("Edit private note").performScrollTo().performClick()
        rule.onNode(hasTestTag("private-transfer-note-input")).performScrollTo().performTextInput("half a thought")
        // Folded, and another view opened and left.
        DetailsActions.section(rule, DetailsSection.SHARE)
        assertEquals("Share, transfer details", pane())
        rule.runOnIdle { requireNotNull(back).onBackPressed() }
        rule.waitForIdle()
        assertEquals("Transfer details", pane())
        rule.onAllNodes(hasText("half a thought")).fetchSemanticsNodes().let { assertTrue("a left view is not read aloud", it.isEmpty()) }
        DetailsActions.section(rule, DetailsSection.NOTES)
        rule.onNode(hasTestTag("private-transfer-note-input")).assertTextContains("half a thought")
    }

    @Test fun lockingHidesAnOpenViewAndAnotherTransferStartsAtItsDashboard() {
        show()
        DetailsActions.section(rule, DetailsSection.STORAGE)
        wait("Save folder:")
        rule.runOnIdle { shown.value = detail(availability = EnvironmentAvailability.LOCKED) }
        rule.waitForIdle()
        assertEquals("Transfer details", pane())
        assertTrue(rule.onAllNodes(hasText("/d", substring = true)).fetchSemanticsNodes().isEmpty())
        assertTrue(rule.onAllNodes(hasText("Field recordings", substring = true)).fetchSemanticsNodes().isEmpty())
        rule.runOnIdle { shown.value = detail(UnifiedTransferKey.of(key.environment, "e".repeat(40))) }
        rule.waitForIdle()
        assertEquals("Transfer details", pane())
    }

    @Test fun removeTakesTheWholeLineWhileItAsks() {
        show()
        fun width(text: String) = rule.onNode(hasText(text)).fetchSemanticsNode().size.width
        val tile = width("Remove")
        rule.runOnIdle { removing.value = true }
        rule.waitForIdle()
        assertTrue(width("Remove") > tile * 3)
        rule.onNodeWithText("Files").assertExists()
    }

    @Test fun aRunningLocalTransferSaysWhyItCannotBeRechecked() {
        val status = LocalTransferStatus("ab".repeat(20), "Show S01", LocalTransferState.DOWNLOADING, true,
            400_000, 4, 10, 0, 0, 0, "/storage/Download/Chunks Downloads", null, nativeReviewToken = "gen-7")
        val observed = UnifiedTransferObservations.fromLocal(EnvironmentSnapshots.LOCAL, status)
        val now = System.currentTimeMillis()
        rule.setContent { ChunksTheme { Surface {
            UnifiedTransferDetailPanel(UnifiedTransferDetails.resolve(observed.key, listOf(EnvironmentTransferSnapshot(
                EnvironmentSnapshots.LOCAL, EnvironmentAvailability.LIVE, true, now, listOf(observed))), null, now),
                "Local", onBack = {}, localOperations = { LocalRunningRecheck() })
        } } }
        rule.onNodeWithText("Recheck").performScrollTo().performClick()
        rule.onNodeWithText("Stop this transfer first, then recheck its files.").assertExists()
    }

    @Test fun anUnopenedViewStillRecordsAVerifiedDownload() {
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val store = TransferOutcomeStore(context)
        store.save("sections", client.hash, null, TransferOutcome.start(1L))
        rule.setContent { ChunksTheme { androidx.compose.runtime.CompositionLocalProvider(
            LocalDetailsNav provides androidx.compose.runtime.remember { DetailsNav(mutableStateOf(null)) }) {
            DetailsInlineSections(requireNotNull(LocalDetailsNav.current), "Local")
            DetailsCollections("sections", client.hash, "Field recordings",
                outcome = OutcomeObservation(true, 1_000_000, false, false, false, OutcomeEvidenceSource.LOCAL_ENGINE))
        } } }
        rule.waitUntil(10_000) { store.read("sections", client.hash).outcome?.dataVerified != null }
        assertTrue(rule.onAllNodes(hasText("Outcome", substring = true)).fetchSemanticsNodes().isEmpty())
    }

    @Test fun aChangedFolderIsReadBackIntoTheOpenForm() {
        show()
        DetailsActions.section(rule, DetailsSection.STORAGE)
        wait("Current folder on Seedbox: /d")
        rule.onNode(hasTestTag(ChunksSemantics.PROTOCOL_SET_LOCATION_FOLDER)).performScrollTo().performTextInput("/e")
        rule.onNode(hasTestTag(ChunksSemantics.PROTOCOL_SET_LOCATION_CONFIRM)).performScrollTo().performClick()
        wait("Current folder on Seedbox: /e")
        rule.waitForIdle()
        rule.onNode(hasTestTag(ChunksSemantics.PROTOCOL_SET_LOCATION_CONFIRM)).assertIsNotEnabled()
        assertEquals(listOf("location"), client.writes.toList())
    }
}
