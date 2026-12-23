package io.github.gamesbyian.chunks

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.model.TransferMove
import io.github.gamesbyian.chunks.rpc.*
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A verified Copy stays finishable after the screen, connection or process that made it is gone. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ClientMoveRecoveryTest {
    @get:Rule val rule = createComposeRule()
    private val context get() = ApplicationProvider.getApplicationContext<Context>()
    private val prefs get() = context.getSharedPreferences("chunks_transfer_moves_v1", Context.MODE_PRIVATE)
    private val hash = "ab".repeat(20)
    private val source = Fake(true)
    private val target = Fake(false)

    @Before @After fun clear() { prefs.edit().clear().commit() }

    private inner class Fake(var present: Boolean) : TorrentClient {
        override val kind = TorrentClientKind.QBITTORRENT
        var name = "Torrent"
        var directory: String? = null
        var registration: LocalJobRegistration? = null
        var adds = 0
        val removals = mutableListOf<Boolean>()
        var onRemove: () -> Unit = { present = false }
        override suspend fun session() = ClientSessionInfo(kind, "5", "/d", ClientCapability.entries.toSet())
        override suspend fun torrents() = listOfNotNull(torrent(hash))
        override suspend fun torrent(hash: String) = if (present && hash == this@ClientMoveRecoveryTest.hash)
            ClientTorrent(hash, name, ClientRunState.STOPPED, 1, 0, 0, 0, directory,
                localRegistration = registration) else null
        override suspend fun files(hash: String) = emptyList<ClientFile>()
        override suspend fun add(request: ClientAddRequest) { adds++; present = true }
        override suspend fun setStarted(hash: String, started: Boolean) = Unit
        override suspend fun remove(hash: String, deleteData: Boolean) { removals += deleteData; onRemove() }
        override suspend fun setFilePriorities(hash: String, priorities: Map<Int, ClientFilePriority>) = Unit
        override suspend fun setLocation(hash: String, directory: String, moveData: Boolean) = Unit
        override suspend fun recheck(hash: String) = Unit
        override suspend fun transferSource(hash: String) = ClientMagnets.build(hash, name, emptyList())
    }

    private fun ops(client: Fake) = ClientOperations(client, 2, 1)
    private fun store() = TransferMoveStore(context)
    private fun saved() = store().fromClient("source", hash).singleOrNull()

    private fun copied(): TransferMove.Record = runBlocking {
        val from = ops(source); val to = ops(target)
        val transfer = ClientJobTransfer(from, source, to, target, "source", "target")
        val receipt = transfer.copy(hash, null, false) as ClientJobTransfer.CopyResult.Copied
        requireNotNull(journalVerifiedCopy(store(), transfer, receipt, "source", "target"))
    }

    private fun review(record: TransferMove.Record) = runBlocking { reviewRecordedSource(record, ops(source)) }

    /** Fresh adapters and store each time, as after a restart. */
    private fun finish(record: TransferMove.Record, reviewed: ClientTorrent? = review(record), from: String = "source",
                       to: String = "target", current: () -> Boolean = { true }) = runBlocking {
        val destination = ops(target); val origin = ops(source)
        retireJournaledClientJob(store(), record, from, to) { journal ->
            ClientJobTransfer(origin, source, destination, target, from, to)
                .retireReviewed(record.infoHash, requireNotNull(reviewed), journal, current)
        }
    }

    @Test fun aRestoredMoveRemovesOnlyTheJobAndThenForgetsItself() {
        val record = copied()
        assertEquals(record, saved())
        val reviewed = requireNotNull(review(record))
        source.onRemove = {
            assertTrue("journaled before the write", prefs.all.values.single().toString()
                .contains(TransferMove.Stage.SOURCE_REMOVAL_REQUESTED.name))
            source.present = false
        }
        assertTrue(finish(record) is ClientOperationOutcome.Verified)
        assertEquals(listOf(false), source.removals)
        assertTrue(target.present && target.removals.isEmpty())
        assertNull(saved())
        source.present = true
        assertTrue("a job added again later is not part of this Move",
            finish(record, reviewed) is ClientOperationOutcome.Refused)
        assertEquals(1, source.removals.size)
    }

    @Test fun changedJobsClientsOrConnectionsKeepTheSource() {
        val record = copied()
        val reviewed = requireNotNull(review(record))
        fun refused(outcome: ClientOperationOutcome) {
            assertTrue(outcome is ClientOperationOutcome.Refused)
            assertTrue(source.present && source.removals.isEmpty())
            assertEquals(record, saved())
        }
        source.directory = "/elsewhere"; refused(finish(record, reviewed)); source.directory = null
        source.name = "Replacement"; refused(finish(record, reviewed)); source.name = "Torrent"
        source.registration = LocalJobRegistration("later:1", "/d"); refused(finish(record, reviewed)); source.registration = null
        target.present = false; refused(finish(record)); target.present = true
        refused(finish(record, from = "other"))
        refused(finish(record, to = "other"))
        refused(finish(record) { false })
        assertTrue(store().fromClient("other", hash).isEmpty())
        // Metadata, a folder change or a restarted local engine only needs a fresh review.
        source.name = "Settled name"; source.directory = "/elsewhere"
        assertTrue(finish(record) is ClientOperationOutcome.Verified)
    }

    @Test fun aDefiniteRefusalLeavesTheMoveReadyAndACompleteListEndsIt() {
        val record = copied()
        source.onRemove = { throw ClientRefusedException("denied") }
        assertTrue(finish(record) is ClientOperationOutcome.Refused)
        assertEquals(record, saved())
        store().forgetAbsentSources(mapOf("source" to setOf(hash), "other" to emptySet()))
        assertEquals(record, saved())
        assertTrue(TransferMoveStore.mayHaveClientMoves.value)
        store().forgetAbsentSources(mapOf("source" to emptySet()))
        assertNull(saved())
        assertFalse("lists are no longer compared once no Move is left", TransferMoveStore.mayHaveClientMoves.value)
    }

    @Test fun aRowMissingFromThisDevicesListEndsAMoveOnlyWithTheEnginesCompleteInventory() {
        val local = io.github.gamesbyian.chunks.model.EnvironmentSnapshots.LOCAL
        source.registration = LocalJobRegistration("engine:1", "/d")
        val from = ops(source); val to = ops(target)
        val transfer = ClientJobTransfer(from, source, to, target, local.value, "target")
        runBlocking {
            val receipt = transfer.copy(hash, null, false) as ClientJobTransfer.CopyResult.Copied
            requireNotNull(journalVerifiedCopy(store(), transfer, receipt, local.value, "target"))
        }
        fun settle(inventory: List<String>?) = settleAbsentClientMoves(store(), listOf(
            io.github.gamesbyian.chunks.model.EnvironmentTransferSnapshot(local,
                io.github.gamesbyian.chunks.model.EnvironmentAvailability.LIVE, true, 1L, emptyList()))) { inventory }
        settle(null)
        settle(listOf(hash))
        assertEquals("a job that failed to restore is not gone", 1, store().fromClient(local.value, hash).size)
        settle(emptyList())
        assertTrue(store().fromClient(local.value, hash).isEmpty())
    }

    @Test fun aLostReplyIsNeverRepeatedAndOnlyAReadSettlesIt() {
        val record = copied()
        source.onRemove = { throw ClientWriteUncertainException("lost") }
        finish(record)
        val uncertain = requireNotNull(saved())
        assertEquals(TransferMove.Stage.SOURCE_REMOVAL_UNCERTAIN, uncertain.stage)
        assertTrue(finish(record) is ClientOperationOutcome.Refused)
        assertTrue(finish(uncertain) is ClientOperationOutcome.Refused)
        assertEquals(1, source.removals.size)
        runBlocking { checkRecordedClientSource(store(), uncertain, "source", ops(source)) { false } }
        assertEquals(uncertain, saved())
        runBlocking { checkRecordedClientSource(store(), uncertain, "source", ops(source)) { true } }
        assertEquals("still listed: a new, separate consent is required", record, saved())
        store().save(uncertain)
        source.present = false
        runBlocking { checkRecordedClientSource(store(), uncertain, "source", ops(source)) { true } }
        assertNull(saved())
        assertEquals(1, source.removals.size)
    }

    @Test fun destinationsStayIndependentAndAnUnreadableJournalIsNeverReplaced() {
        val first = copied()
        val second = first.copy(targetScopeDigest = TransferMoveStore.scopeDigest("second"))
        assertTrue(store().saveVerifiedCopy(second))
        assertEquals(second, TransferMove.decode(second.encode()))
        assertEquals(setOf(first, second), store().fromClient("source", hash).toSet())
        assertTrue(store().remove(second))
        assertEquals(first, saved())
        prefs.edit().putString(prefs.all.keys.single(), "damaged").commit()
        assertFalse(store().saveVerifiedCopy(first))
        assertFalse(store().save(first))
        assertNull(saved())
    }

    @Test fun aNewScreenNeedsFreshReviewBeforeItFinishesTheMove() {
        var session by mutableStateOf(1)
        var connected by mutableStateOf(true)
        val sourceOperations = { ops(source) }
        rule.setContent {
            ChunksTheme {
                key(session) {
                    Column {
                        ProtocolClientOperationsPanel(
                            hash = hash, clientLabel = "Source", sourceClientId = "source", observedStarted = false,
                            current = true, sourceGeneration = "generation-$session",
                            receiptOwner = androidx.compose.runtime.remember { ProtocolOperationReceiptOwner() },
                            createOperations = sourceOperations, onChanged = {}, moveOnly = true,
                            moveTargets = listOfNotNull(ProtocolMoveTarget("target", "Target",
                                connectionWitness = session) { ops(target) }.takeIf { connected }))
                    }
                }
            }
        }
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_MOVE).performClick()
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_MOVE + ".target").performClick()
        rule.waitUntil(5_000) {
            rule.onAllNodesWithTag(ChunksSemantics.PROTOCOL_MOVE_RETIRE).fetchSemanticsNodes().size == 1
        }
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_MOVE_RESUME).assertDoesNotExist()
        rule.runOnIdle { session = 2; connected = false }
        rule.waitUntil(5_000) {
            rule.onAllNodesWithTag(ChunksSemantics.PROTOCOL_MOVE_RETIRE).fetchSemanticsNodes().isEmpty()
        }
        rule.waitUntil(5_000) { runCatching {
            rule.onNodeWithText("Connect or unlock the destination client to finish this move.").assertExists() }.isSuccess }
        rule.runOnIdle { connected = true }
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_MOVE_RESUME).performClick()
        rule.waitUntil(5_000) {
            rule.onAllNodesWithTag(ChunksSemantics.PROTOCOL_MOVE_RESUME_CONFIRM).fetchSemanticsNodes().size == 1
        }
        assertTrue("reviewing removes nothing", source.present)
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_MOVE_RESUME_CONFIRM).performClick()
        rule.waitUntil(5_000) { !source.present && saved() == null }
        assertEquals(listOf(false), source.removals)
        assertEquals(1, target.adds)
    }
}
