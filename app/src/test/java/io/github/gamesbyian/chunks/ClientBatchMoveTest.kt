package io.github.gamesbyian.chunks

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.TorrentIdentity
import io.github.gamesbyian.chunks.model.TransferMove
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.rpc.*
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ClientBatchMoveTest {
    @get:Rule val rule = createComposeRule()
    private val context get() = ApplicationProvider.getApplicationContext<Context>()
    private val hashes = listOf("a1", "b2", "c3").map { it.repeat(20) }
    private val receipts = ProtocolOperationReceiptOwner()
    private val a = Fake()
    private val b = Fake()
    private val target = Fake()
    private val clients = mapOf("a" to a, "b" to b, "t" to target)
    private val connections = clients.mapValues { (id, client) ->
        ProtocolMoveTarget(id, "Client $id") { ClientOperations(client, 2, 1) }
    }

    @Before @After fun clear() {
        context.getSharedPreferences("chunks_transfer_moves_v1", Context.MODE_PRIVATE).edit().clear().commit()
    }

    private class Fake : TorrentClient {
        override val kind = TorrentClientKind.QBITTORRENT
        val jobs = sortedMapOf<String, ClientRunState>()
        val adds = mutableListOf<Pair<String, Boolean>>()
        val removals = mutableListOf<Pair<String, Boolean>>()
        var onAdd: (String) -> Unit = {}
        var onRemove: (String) -> Unit = {}
        var onRead: (String) -> Unit = {}
        var startsAs = ClientRunState.DOWNLOADING
        var directory = "/d"
        override suspend fun session() = ClientSessionInfo(kind, "5", "/d", ClientCapability.entries.toSet())
        override suspend fun torrents() = jobs.keys.mapNotNull { torrent(it) }
        override suspend fun torrent(hash: String): ClientTorrent? {
            onRead(hash)
            return jobs[hash]?.let { ClientTorrent(hash, "Job ${hash.take(2)}", it, 1, 0, 0, 0, directory) }
        }
        override suspend fun files(hash: String) = emptyList<ClientFile>()
        override suspend fun add(request: ClientAddRequest) {
            val hash = request.source.infoHash
            adds += hash to request.startNow
            onAdd(hash)
            jobs[hash] = if (request.startNow) startsAs else ClientRunState.STOPPED
        }
        override suspend fun setStarted(hash: String, started: Boolean) = Unit
        override suspend fun remove(hash: String, deleteData: Boolean) {
            removals += hash to deleteData
            onRemove(hash)
            jobs -= hash
        }
        override suspend fun setFilePriorities(hash: String, priorities: Map<Int, ClientFilePriority>) = Unit
        override suspend fun setLocation(hash: String, directory: String, moveData: Boolean) = Unit
        override suspend fun recheck(hash: String) = Unit
        override suspend fun transferSource(hash: String) = ClientMagnets.build(hash, "Job", emptyList())
    }

    private fun job(client: String, hash: String, started: Boolean = false): ClientBatchJob {
        clients.getValue(client).jobs[hash] = if (started) ClientRunState.DOWNLOADING else ClientRunState.STOPPED
        return ClientBatchJob(UnifiedTransferKey.of(EnvironmentId(client), hash), "Job ${hash.take(2)}", started)
    }

    private fun copy(jobs: List<ClientBatchJob>, start: Boolean = false, current: () -> Boolean = { true }) =
        mutableListOf<ClientBatchResult>().also { lines ->
            runBlocking { copyClientJobs(context, receipts, jobs, connections, connections.getValue("t"), start, current) { lines += it } }
        }

    private fun review() = runBlocking { reviewClientMoves(finishableClientMoves(TransferMoveStore(context), connections)) }
    private fun finish(moves: List<ReviewedClientMove>) = mutableListOf<ClientBatchResult>().also { lines ->
        runBlocking { finishClientMoves(context, receipts, moves, { true }) { lines += it } }
    }

    @Test fun jobsFromDifferentClientsAreCopiedThenRemovedOnlyAfterTheSecondReview() {
        val jobs = listOf(job("a", hashes[0], started = true), job("b", hashes[1]))
        val bystander = job("a", hashes[2])
        assertTrue(copy(jobs, start = true).all { it.done })
        assertEquals("only jobs that were started are started", listOf(hashes[0] to true, hashes[1] to false), target.adds)
        assertTrue(a.removals.isEmpty() && b.removals.isEmpty())
        val moves = review()
        assertEquals(2, moves.size)
        assertTrue(finish(moves).all { it.done })
        assertEquals(listOf(hashes[0] to false), a.removals)
        assertEquals(listOf(hashes[1] to false), b.removals)
        assertTrue(bystander.key.infoHash in a.jobs)
        assertEquals(hashes.take(2).toSet(), target.jobs.keys)
        assertTrue(review().isEmpty())
    }

    @Test fun anUnconfirmedCopyStopsTheBatchButKeepsFinishedItems() {
        val jobs = hashes.map { job("a", it) }
        target.onAdd = { if (it == hashes[1]) throw ClientWriteUncertainException("lost") }
        val lines = copy(jobs)
        assertEquals(listOf(true, false), lines.map { it.done })
        assertTrue(lines.last().stopped)
        assertEquals("nothing after the lost reply is sent, and it is not repeated",
            listOf(hashes[0], hashes[1]), target.adds.map { it.first })
        assertTrue(receipts.blocksWrite(ProtocolOperationReceiptOwner.Key("t", hashes[1])))
        assertEquals(listOf(hashes[0]), review().map { it.record.infoHash })
        // A later batch leaves the unresolved item alone and still copies the rest.
        val later = copy(jobs.drop(1))
        assertEquals(listOf(false, true), later.map { it.done })
        assertEquals(3, target.adds.size)
    }

    @Test fun anUnconfirmedRemovalStopsAndADefiniteRefusalDoesNot() {
        assertTrue(copy(hashes.map { job("a", it) }).all { it.done })
        a.onRemove = { hash ->
            if (hash == hashes[0]) throw ClientRefusedException("denied")
            if (hash == hashes[1]) throw ClientWriteUncertainException("lost")
        }
        val lines = finish(review().sortedBy { it.record.infoHash })
        assertEquals(2, lines.size)
        assertFalse(lines[0].done || lines[0].stopped)
        assertTrue(lines[1].stopped)
        assertEquals(listOf(hashes[0], hashes[1]), a.removals.map { it.first })
        val stages = TransferMoveStore(context).all(TransferMove.Direction.CLIENT_TO_CLIENT).associate { it.infoHash to it.stage }
        assertEquals(TransferMove.Stage.TARGET_VERIFIED, stages[hashes[0]])
        assertEquals(TransferMove.Stage.SOURCE_REMOVAL_UNCERTAIN, stages[hashes[1]])
        assertEquals(TransferMove.Stage.TARGET_VERIFIED, stages[hashes[2]])
    }

    @Test fun unsuitableJobsAndAChangedConnectionWriteNothing() {
        val full = ClientBatchJob(UnifiedTransferKey.verified(EnvironmentId("a"), TorrentIdentity(hashes[0], "d".repeat(64))), "Hybrid", false)
        val gone = ClientBatchJob(UnifiedTransferKey.of(EnvironmentId("gone"), hashes[1]), "Offline", false)
        val same = job("t", hashes[2])
        assertEquals(3, copy(listOf(full, gone, same)).count { !it.done && !it.stopped })
        val lines = copy(hashes.take(2).map { job("a", it) }) { false }
        assertEquals(1, lines.size)
        assertTrue(lines.single().stopped)
        assertTrue(target.adds.isEmpty() && a.removals.isEmpty())
    }

    @Test fun aFullDestinationQueueDoesNotStopTheBatch() {
        target.startsAs = ClientRunState.QUEUED
        val lines = copy(hashes.map { job("a", it, started = true) }, start = true)
        assertEquals(listOf(true, true, true), lines.map { it.done })
        assertTrue(lines.all { "waiting in its queue" in it.text })
        assertTrue(hashes.none { receipts.blocksWrite(ProtocolOperationReceiptOwner.Key("t", it)) })
        assertEquals(3, review().size)
    }

    @Test fun anOriginalCopiedTwiceIsRemovedOnceForTheCopyThatStillExists() {
        val selected = listOf(job("a", hashes[0]))
        assertTrue(copy(selected).single().done)
        runBlocking { copyClientJobs(context, receipts, selected, connections, connections.getValue("b"), false, { true }) {} }
        val moves = review()
        assertEquals(2, moves.size)
        clients.getValue(moves.first().target.id).jobs.clear()
        assertTrue(finish(moves).single().done)
        assertEquals(listOf(hashes[0] to false), a.removals)
        assertTrue(review().isEmpty())
    }

    @Test fun repeatingABatchKeepsTheEarlierCopyRecord() {
        val scoped = connections.mapValues { (id, value) -> value.copy(aliasScope = "scope-$id") }
        val selected = listOf(job("a", hashes[0]))
        fun run() = mutableListOf<ClientBatchResult>().also { lines -> runBlocking {
            copyClientJobs(context, receipts, selected, scoped, scoped.getValue("t"), false, { true }) { lines += it } } }
        val history = RoutingHistory(context.noBackupFilesDir, "scope-a", "scope-t", hashes[0])
        assertTrue(run().single().done)
        val recorded = requireNotNull(history.read().getOrThrow())
        assertEquals(RoutingHistory.Copy.VERIFIED, recorded.copy)
        assertTrue("Already on" in run().single().text)
        assertEquals(recorded, history.read().getOrThrow())
        assertEquals(1, target.adds.size)
    }

    @Test fun oneUnresolvedMoveDoesNotHoldBackTheOthers() {
        assertTrue(copy(hashes.map { job("a", it) }).all { it.done })
        val blocked = requireNotNull(receipts.begin(ProtocolOperationReceiptOwner.Key("a", hashes[0]), "g", ProtocolOperationKind.RETIRE_SOURCE))
        assertTrue(receipts.possibleWrite(blocked))
        receipts.cancel(blocked)
        val lines = finish(review().sortedBy { it.record.infoHash })
        assertEquals(listOf(false, true, true), lines.map { it.done })
        assertTrue(lines.none { it.stopped })
        assertEquals(hashes.drop(1), a.removals.map { it.first })
    }

    @Test fun aConnectionChangeIsReportedWithEverythingLeftOut() {
        val jobs = hashes.map { job("a", it) }
        fun changed(): Nothing = throw kotlinx.coroutines.CancellationException("Remote write owner changed")
        a.onRead = { if (it == hashes[0]) changed() }
        val before = copy(jobs)
        assertEquals(1, before.size)
        assertTrue(before.single().stopped && "2 more" in before.single().text)
        assertFalse(receipts.blocksWrite(ProtocolOperationReceiptOwner.Key("t", hashes[0])))
        a.onRead = {}
        target.onAdd = { if (it == hashes[1]) changed() }
        val during = copy(jobs)
        assertEquals(listOf(true, false), during.map { it.done })
        assertTrue("a request that may have gone out is never called unsent", during.last().text.startsWith("Not confirmed"))
        assertTrue(receipts.blocksWrite(ProtocolOperationReceiptOwner.Key("t", hashes[1])))
    }

    @Test fun thisDevicesNextChangeWaitsForAFreshList() = runBlocking {
        val local = io.github.gamesbyian.chunks.model.EnvironmentSnapshots.LOCAL.value
        val fence = LocalMutationFence.revision
        assertTrue(fence.beginMutation())
        fence.settledMutation()
        assertTrue("other clients do not wait", LocalMutationFence.awaitInventory("a"))
        val waiting = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            LocalMutationFence.awaitInventory(local)
        }
        assertFalse(waiting.isCompleted)
        assertTrue(fence.acceptObservation<String>(fence.snapshot(), null))
        assertFalse(waiting.isCompleted)
        assertFalse(fence.acceptObservation(fence.snapshot() - 1, emptyList<String>()))
        assertTrue(fence.acceptObservation(fence.snapshot(), emptyList<String>()))
        assertTrue(kotlinx.coroutines.withTimeout(1_000L) { waiting.await() })
    }

    @Test fun aMoveWhoseOriginalChangedIsNotChosenByDefault() {
        copy(listOf(job("a", hashes[0]), job("b", hashes[1])))
        a.directory = "/elsewhere"
        rule.setContent {
            ChunksTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    ClientBatchMovePanel(ClientBatchMoveState(), emptyList(), connections.values.toList(), enabled = true,
                        current = { true }, scope = androidx.compose.runtime.rememberCoroutineScope(), onRunning = {},
                        onChanged = {}, receipts = receipts)
                }
            }
        }
        rule.waitUntil(5_000) { rule.onAllNodesWithTag(ChunksSemantics.CLIENT_BATCH_FINISH).fetchSemanticsNodes().size == 1 }
        rule.onNodeWithTag(ChunksSemantics.CLIENT_BATCH_FINISH).performScrollTo().performClick()
        rule.waitUntil(5_000) {
            rule.onAllNodesWithTag(ChunksSemantics.CLIENT_BATCH_FINISH_CONFIRM).fetchSemanticsNodes().size == 1
        }
        rule.onNodeWithTag(ChunksSemantics.CLIENT_BATCH_FINISH_CONFIRM).performScrollTo().performClick()
        rule.waitUntil(5_000) { b.removals.size == 1 }
        rule.waitForIdle()
        assertTrue("the changed job was left alone", a.removals.isEmpty())
    }

    @Test fun thePanelKeepsCopyAndRemovalAsSeparateConsents() {
        val jobs = listOf(job("a", hashes[0]), job("b", hashes[1]))
        val state = ClientBatchMoveState()
        rule.setContent {
            ChunksTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    ClientBatchMovePanel(state, jobs, connections.values.toList(), enabled = true, current = { true },
                        scope = androidx.compose.runtime.rememberCoroutineScope(), onRunning = {}, onChanged = {}, receipts = receipts)
                }
            }
        }
        fun tap(tag: String) {
            // A button is shown but disabled until the running batch has ended, and a tap on it then does nothing.
            rule.waitUntil(5_000) {
                rule.onAllNodes(hasTestTag(tag) and isEnabled()).fetchSemanticsNodes().size == 1
            }
            rule.onNodeWithTag(tag).performScrollTo().performClick()
        }
        tap(ChunksSemantics.CLIENT_BATCH_MOVE)
        tap(ChunksSemantics.CLIENT_BATCH_MOVE + ".t")
        assertTrue(target.adds.isEmpty())
        tap(ChunksSemantics.CLIENT_BATCH_MOVE_CONFIRM)
        rule.waitUntil(5_000) { target.adds.size == 2 }
        tap(ChunksSemantics.CLIENT_BATCH_FINISH)
        rule.waitUntil(5_000) {
            rule.onAllNodesWithTag(ChunksSemantics.CLIENT_BATCH_FINISH_CONFIRM).fetchSemanticsNodes().size == 1
        }
        assertTrue("reviewing removes nothing", a.removals.isEmpty() && b.removals.isEmpty())
        tap(ChunksSemantics.CLIENT_BATCH_FINISH_CONFIRM)
        rule.waitUntil(5_000) { a.removals.size == 1 && b.removals.size == 1 }
    }
}
