package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Surface
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import io.github.gamesbyian.chunks.model.EnvironmentAvailability
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.EnvironmentTransferSnapshot
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import io.github.gamesbyian.chunks.rpc.ClientCapability
import io.github.gamesbyian.chunks.rpc.ClientOperations
import io.github.gamesbyian.chunks.rpc.ClientRunState
import io.github.gamesbyian.chunks.rpc.ClientSessionInfo
import io.github.gamesbyian.chunks.rpc.ClientTorrent
import io.github.gamesbyian.chunks.rpc.RemoteDeleteDataOutcome
import io.github.gamesbyian.chunks.rpc.TorrentClient
import io.github.gamesbyian.chunks.rpc.TorrentClientKind
import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** One Remove for the list and for Details: compact consent, one exact request, and only confirmed results called done. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
class TransferRemovalTest {
    @get:Rule val rule = createComposeRule()
    @After fun clear() { TransferRemovals.clear(); RemovedTransfers.clear() }

    private class Client(vararg hashes: String) : TorrentClient by RemotePeerBansTest.BanClient(emptySet()) {
        override val kind = TorrentClientKind.QBITTORRENT
        val jobs = hashes.toMutableSet()
        val sent = mutableListOf<Pair<String, Boolean>>()
        var name = "Show"
        var exactReads = 0
        var lost = false
        var ignored = false
        var retired = false
        override suspend fun session() = ClientSessionInfo(kind, "5", "/d", ClientCapability.entries.toSet())
        override suspend fun torrents() = jobs.mapNotNull { torrent(it) }
        override suspend fun torrent(hash: String): ClientTorrent? {
            exactReads++
            return if (hash !in jobs) null
                else ClientTorrent(hash, name, ClientRunState.STOPPED, 1L, 0L, 0L, 0L, "/d")
        }
        override suspend fun remove(hash: String, deleteData: Boolean) {
            sent += hash to deleteData
            if (lost) throw IOException("reply lost")
            if (retired) throw kotlinx.coroutines.CancellationException("The selected connection changed")
            if (!ignored) jobs -= hash
        }
    }

    private val environment = EnvironmentId("client-" + System.nanoTime())
    private val hash = "a1".repeat(20)
    private val other = "b2".repeat(20)
    private fun row(h: String = hash) = UnifiedTransferObservation(UnifiedTransferKey.of(environment, h), "Show", "Show",
        1L, 0, false, 0L, 0L, null, reportedSaveFolder = "/d")
    private var refreshed = 0
    private var owned = true
    private fun target(client: Client) = RemovalTarget(TypedRemoveTarget("Seedbox", { ClientOperations(client, 2, 1) }) { owned },
        refresh = { refreshed++ })
    private fun remove(client: Client, files: Boolean = false, receipts: ProtocolOperationReceiptOwner = ProtocolOperationReceiptOwner()) =
        runBlocking { removeTransfer(row(), target(client), files, receipts) { _, _ -> } }

    @Test fun onlyTheExactTransferIsRemovedAndItsFilesAreKeptUnlessAsked() {
        val client = Client(hash, other)
        assertEquals(RemovalPhase.REMOVED, remove(client).phase)
        assertEquals(listOf(hash to false), client.sent)
        assertEquals(setOf(other), client.jobs)
        assertEquals("one authoritative preflight and one independent readback", 2, client.exactReads)
    }

    @Test fun aRefusalOrAChangedTransferSendsNothingAndIsNotCalledRemoved() {
        val client = Client(hash).apply { name = "Something else now" }
        remove(client).let { assertEquals(RemovalPhase.NOT_REMOVED, it.phase); assertTrue(it.text, it.text.startsWith("Not removed")) }
        assertEquals(1, client.exactReads)
        owned = false
        assertEquals(RemovalPhase.NOT_REMOVED, remove(client.apply { name = "Show" }).phase)
        assertTrue(client.sent.isEmpty())
    }

    @Test fun aLostReplyIsNeitherSuccessNorRepeated() {
        val client = Client(hash).apply { lost = true }
        val result = remove(client)
        assertFalse(result.phase.jobGone)
        assertEquals(RemovalPhase.UNCONFIRMED, result.phase)
        assertEquals(1, client.sent.size)
    }

    @Test fun queuedFileCleanupIsNeverReportedAsDeleted() {
        val gone = ruTorrentRemoval(hash, RemoteDeleteDataOutcome.QueuedForCleanup(hash, sessionRemoved = true)).second
        assertEquals(RemovalPhase.REMOVED_FILES_UNCONFIRMED, gone.phase)
        assertTrue(gone.text, gone.text.contains("isn't confirmed"))
        assertEquals(RemovalPhase.UNCONFIRMED, ruTorrentRemoval(hash, RemoteDeleteDataOutcome.QueuedForCleanup(hash, sessionRemoved = false)).second.phase)
        assertEquals(RemovalPhase.UNCONFIRMED, ruTorrentRemoval(hash, RemoteDeleteDataOutcome.Uncertain(hash)).second.phase)
    }

    private fun list(at: Long, vararg rows: UnifiedTransferObservation) =
        listOf(EnvironmentTransferSnapshot(environment, EnvironmentAvailability.LIVE, true, at, rows.toList()))

    @Test fun anOlderListCannotBringARemovedTransferBack() {
        RemovedTransfers.confirm(row(), now = 1_000)
        fun shown(at: Long) = RemovedTransfers.visible(list(at, row(), row(other))).single().transfers.map { it.key.infoHash }
        assertEquals("read before the removal", listOf(other), shown(900))
        assertEquals("a read that began before it and ended after", listOf(other), shown(2_000))
        assertEquals("still listed long after: the truth wins", listOf(hash, other), shown(1_000 + RemovedTransfers.SETTLE_MS + 1))
    }

    @Test fun addingItAgainAfterANewerListWithoutItShowsAtOnce() {
        RemovedTransfers.confirm(row(), now = 1_000)
        RemovedTransfers.settle(list(1_500, row(other)))
        assertEquals(1, RemovedTransfers.visible(list(1_600, row())).single().transfers.size)
    }

    private fun show(client: Client, problem: String? = null) {
        rule.setContent {
            val opened = remember { mutableStateOf(false) }
            ChunksTheme { Surface { Column {
                TransferRemoveControl(row(), target(client), opened.value, { opened.value = it }, null,
                    problemWithFiles = { _, _ -> problem }) { target, files ->
                    TransferRemovals.start(row(), target, files, ProtocolOperationReceiptOwner()) { _, _ -> } }
                val refresh = remember { ListRefresh() }
                val priority = remember { SelectedFilePriorityRun() }
                ActivityStrip(transferActivity(refresh, TransferRemovals.runs.toList(), emptyList(),
                    visible = { it == environment }, batchRunning = false, quickName = null,
                    priority = priority, localChange = false))
            } } }
        }
    }

    @Test fun removeSplitsIntoItsTwoOutcomesAndCancelSendsNothing() {
        val client = Client(hash)
        show(client)
        rule.onNodeWithTag(ChunksSemantics.TRANSFER_REMOVE).performClick()
        rule.onNodeWithText("Remove transfer").assertHeightIsAtLeast(48.dp).assertIsEnabled()
        rule.onNodeWithText("Remove transfer + data").assertHeightIsAtLeast(48.dp).assertIsEnabled()
        for (technical in listOf(hash, "/d", "RPC", "infohash")) assertTrue(technical,
            rule.onAllNodesWithText(technical, substring = true).fetchSemanticsNodes().isEmpty())
        rule.onRoot().captureRoboImage("build/chunks-visual/removal-choices-412.png")
        rule.onNodeWithContentDescription("Cancel removing Show").performClick()
        rule.onNodeWithTag(ChunksSemantics.TRANSFER_REMOVE).assertExists()
        assertTrue(client.sent.isEmpty())
        assertNull(TransferRemovals.run(row().key))
    }

    @Test fun oneTapRemovesHidesTheRowAndReadsTheListAgain() {
        val client = Client(hash)
        show(client)
        rule.onNodeWithTag(ChunksSemantics.TRANSFER_REMOVE).performClick()
        rule.onNodeWithTag(ChunksSemantics.TRANSFER_REMOVE_KEEP).performClick()
        rule.waitUntil(5_000) { rule.waitForIdle(); TransferRemovals.run(row().key)?.phase == RemovalPhase.REMOVED }
        assertEquals(listOf(hash to false), client.sent)
        assertTrue(RemovedTransfers.visible(list(System.currentTimeMillis(), row())).single().transfers.isEmpty())
        rule.waitUntil(5_000) { refreshed == 1 }
    }

    @Test fun anUncertainRemovalKeepsTheRowAndSaysSo() {
        val client = Client(hash).apply { lost = true }
        show(client)
        rule.onNodeWithTag(ChunksSemantics.TRANSFER_REMOVE).performClick()
        rule.onNodeWithTag(ChunksSemantics.TRANSFER_REMOVE_KEEP).performClick()
        rule.waitUntil(5_000) { rule.waitForIdle(); TransferRemovals.run(row().key)?.phase == RemovalPhase.UNCONFIRMED }
        rule.onNodeWithText("Removal unconfirmed · Show").assertExists()
        assertEquals(1, RemovedTransfers.visible(list(System.currentTimeMillis(), row())).single().transfers.size)
        assertEquals(1, client.sent.size)
    }

    @Test fun detailsReturnToTheListOnlyWhenTheRemovalIsConfirmed() {
        val client = Client(hash).apply { lost = true }
        val open = mutableStateOf<UnifiedTransferKey?>(row().key)
        rule.setContent { CloseRemovedDetails(open.value) { open.value = null } }
        fun settle(phase: RemovalPhase) {
            TransferRemovals.start(row(), target(client), false, ProtocolOperationReceiptOwner()) { _, _ -> }
            rule.waitUntil(5_000) { rule.waitForIdle(); TransferRemovals.run(row().key)?.phase == phase }
            rule.waitForIdle()
        }
        settle(RemovalPhase.UNCONFIRMED)
        assertEquals("an uncertain result stays on Details", row().key, open.value)
        client.lost = false
        settle(RemovalPhase.REMOVED)
        assertNull(open.value)
        rule.runOnIdle { open.value = row().key }
        rule.waitForIdle()
        assertEquals("the same torrent added again can be opened", row().key, open.value)
    }

    @Test fun leavingTheScreenDuringARemovalNeverLeavesItRunning() {
        val client = Client(hash).apply { retired = true }
        rule.setContent { }
        TransferRemovals.start(row(), target(client), false, ProtocolOperationReceiptOwner()) { _, _ -> }
        rule.waitUntil(5_000) { rule.waitForIdle(); TransferRemovals.run(row().key)?.phase != RemovalPhase.RUNNING }
        assertEquals(RemovalPhase.UNCONFIRMED, TransferRemovals.run(row().key)?.phase)
        assertEquals(1, refreshed)
        TransferRemovals.dismiss(row().key)
        assertNull(TransferRemovals.run(row().key))
    }

    @Test @Config(qualifiers = "w320dp-h700dp-xhdpi", fontScale = 2f)
    fun filesThatCannotBeDeletedOnlyBlockThatChoice() {
        show(Client(hash), problem = "This client can't delete files from here.")
        rule.onNodeWithTag(ChunksSemantics.TRANSFER_REMOVE).performClick()
        rule.waitForIdle()
        rule.onNodeWithTag(ChunksSemantics.TRANSFER_REMOVE_KEEP).assertIsEnabled()
        rule.onNodeWithTag(ChunksSemantics.TRANSFER_REMOVE_DATA).assertIsNotEnabled()
        rule.onNodeWithText("This client can't delete files from here.").assertExists()
        rule.onRoot().captureRoboImage("build/chunks-visual/removal-choices-320-200pct.png")
    }
}
