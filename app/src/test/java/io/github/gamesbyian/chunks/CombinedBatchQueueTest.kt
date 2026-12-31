package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import io.github.gamesbyian.chunks.rpc.ClientOperationOutcome
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CombinedBatchQueueTest {
    private val environment = EnvironmentId("queue-test")
    private fun row(name: Char) = UnifiedTransferObservation(
        UnifiedTransferKey.of(environment, name.toString().repeat(40)), name.toString(), name.toString(),
        null, null, false, null, null, null)

    /** The native order lives in [server]; a move is refused unless it starts from exactly that order. */
    private inner class Queue(val order: List<Char>, val server: MutableList<Char>, val sent: MutableList<Char>,
                              val lose: Char? = null, override val blocked: String? = null,
                              override val receiptScope: String? = null) : BatchQueue {
        override val size get() = order.size
        override fun position(row: UnifiedTransferObservation) =
            (order.indexOf(row.displayName.single()) + 1).takeIf { it > 0 }
        private fun after(row: UnifiedTransferObservation, edge: BatchQueueEdge): List<Char> {
            val name = row.displayName.single()
            return if (edge == BatchQueueEdge.FRONT) listOf(name) + (order - name) else (order - name) + name
        }
        override fun moved(row: UnifiedTransferObservation, edge: BatchQueueEdge): BatchQueue? =
            after(row, edge).takeIf { it != order }?.let { Queue(it, server, sent, lose) }
        override suspend fun move(row: UnifiedTransferObservation, edge: BatchQueueEdge, authority: BatchQueueAuthority): ClientOperationOutcome {
            val name = row.displayName.single()
            if (server != order) return ClientOperationOutcome.Refused(row.key.infoHash, "The queue changed")
            sent += name
            if (name == lose) return ClientOperationOutcome.Uncertain(row.key.infoHash, "no reply")
            val next = after(row, edge)
            server.clear(); server += next
            return ClientOperationOutcome.Verified(row.key.infoHash, null)
        }
    }

    private fun run(queue: Queue, edge: BatchQueueEdge, vararg selected: Char, current: () -> Boolean = { true }) = runBlocking {
        val plan = planBatchQueue(environment, "Box", queue, selected.map(::row), edge) { true }
        plan to runBatchQueues(listOf(plan), ProtocolOperationReceiptOwner(), current)
    }

    @Test fun selectedJobsReachEitherEndInTheirOwnOrderAndOthersKeepTheirs() {
        for ((edge, expected) in listOf(BatchQueueEdge.FRONT to "BDACE", BatchQueueEdge.BACK to "ACEBD")) {
            val server = "ABCDE".toMutableList()
            val (plan, lines) = run(Queue("ABCDE".toList(), server, mutableListOf()), edge, 'D', 'B')
            assertEquals(expected, server.joinToString(""))
            assertEquals(listOf("Box: moved to the ${edge.label}, confirmed."), lines)
            assertEquals(2, plan.lines.size)
        }
    }

    @Test fun aSelectionAlreadyThereWritesNothing() {
        val sent = mutableListOf<Char>()
        val (plan, lines) = run(Queue("ABC".toList(), "ABC".toMutableList(), sent), BatchQueueEdge.FRONT, 'A', 'B')
        assertEquals(listOf("Box: A, stays at 1 of 3.", "Box: B, stays at 2 of 3."), plan.lines)
        assertEquals(listOf("Nothing needed to move."), lines)
        assertTrue(sent.isEmpty())
    }

    @Test fun theFirstUnconfirmedMoveEndsTheBatchWithoutARetry() {
        val sent = mutableListOf<Char>()
        val (_, lines) = run(Queue("ABCD".toList(), "ABCD".toMutableList(), sent, lose = 'C'), BatchQueueEdge.FRONT, 'B', 'C', 'D')
        assertEquals(listOf('D', 'C'), sent)
        assertEquals("Box: 1 confirmed.", lines.first())
        assertTrue("$lines", lines.last().endsWith("The batch stopped here."))
    }

    @Test fun aChangedOrderOrOwnerWritesNothing() {
        val sent = mutableListOf<Char>()
        run(Queue("ABC".toList(), "ACB".toMutableList(), sent), BatchQueueEdge.FRONT, 'C')
        run(Queue("ABC".toList(), "ABC".toMutableList(), sent), BatchQueueEdge.FRONT, 'C') { false }
        assertTrue(sent.isEmpty())
    }

    @Test fun aRunningQueueAMissingJobAndAnUnsupportedClientAreExplainedNotMoved() = runBlocking {
        val sent = mutableListOf<Char>()
        val blocked = planBatchQueue(environment, "Box", Queue("AB".toList(), "AB".toMutableList(), sent, blocked = "Stop them first."),
            listOf(row('B')), BatchQueueEdge.FRONT) { true }
        assertEquals(listOf("Box: Stop them first."), blocked.lines)
        assertTrue(blocked.steps.isEmpty())
        val partial = planBatchQueue(environment, "Box", Queue("AB".toList(), "AB".toMutableList(), sent),
            listOf(row('B'), row('F')), BatchQueueEdge.FRONT) { true }
        assertEquals(listOf("B"), partial.steps.map { it.displayName })
        assertEquals("Box: F, not moved. It has no place in this queue.", partial.lines.last())
        val none = reviewBatchQueues(listOf(row('A')), emptyMap(), mapOf(environment to "Seedbox"), BatchQueueEdge.BACK, ProtocolOperationReceiptOwner())
        assertEquals(listOf("Seedbox: this client's queue order cannot be changed here."), none.single().lines)
        assertTrue(sent.isEmpty())
    }

    @Test fun ambiguousSavedProfilesCannotSupplyLifecycleOrRemoveAuthority() {
        val profile = CombinedReadOnlyProtocolProfile("a".repeat(64),
            io.github.gamesbyian.chunks.model.RemoteBackendKind.QBITTORRENT, "First", 1,
            operations = { error("Do not open a connection to an ambiguous owner") }) {
            error("Do not inspect an ambiguous owner")
        }
        val candidates = listOf(profile, profile.copy(label = "Second", verifiedAtMillis = 2))
        assertTrue(combinedTypedLifecycle(candidates, emptyList(), ProtocolOperationReceiptOwner(),
            { true }).isEmpty())
        assertTrue(typedRemoveTargets(candidates, emptyMap(), { true }).isEmpty())
    }

    @Test fun aRemoveBatchHoldsASharedClientOnceAndReleasesItOnlyWhenHeld() = runBlocking {
        for (free in listOf(true, false)) {
            var begun = 0
            var settled = 0
            var asked = 0
            val target = TypedRemoveTarget("rTorrent", { asked++; null }, { begun++; free }, { settled++ }) { true }
            val lines = removeSelectedJobs(listOf(row('A'), row('B')), mapOf(environment to target),
                ProtocolOperationReceiptOwner(), { _, _ -> error("Nothing was removed") }) { true }
            assertEquals(1, begun)
            assertEquals(if (free) 1 else 0, settled)
            assertEquals(if (free) 2 else 0, asked)
            assertTrue("$lines", lines.size == 2 && lines.all { "Not removed." in it })
        }
    }

    @Test fun aFreshReviewReleasesAnUnconfirmedMoveKeptWithTheQueueAndNeverRepeatsIt() = runBlocking {
        val receipts = ProtocolOperationReceiptOwner()
        val key = ProtocolOperationReceiptOwner.Key("queue-scope", "b".repeat(40))
        val ticket = requireNotNull(receipts.begin(key, "token", ProtocolOperationKind.QUEUE_ORDER))
        assertTrue(receipts.possibleWrite(ticket))
        receipts.complete(ticket, ClientOperationOutcome.Uncertain(key.hash, "no reply"))
        assertTrue(receipts.blocksWrite(key))
        val sent = mutableListOf<Char>()
        val target = BatchQueueTarget("Box", {
            Queue("AB".toList(), "AB".toMutableList(), sent, receiptScope = "queue-scope")
        }) { true }
        val plan = reviewBatchQueues(listOf(row('B')), mapOf(environment to target), emptyMap(), BatchQueueEdge.FRONT, receipts).single()
        assertTrue(!receipts.blocksWrite(key) && sent.isEmpty())
        assertEquals("Box: an earlier unconfirmed move was checked. This is the order now.", plan.lines.first())
        // A queue that cannot be read releases nothing.
        val again = requireNotNull(receipts.begin(key, "token", ProtocolOperationKind.QUEUE_ORDER))
        assertTrue(receipts.possibleWrite(again))
        receipts.complete(again, ClientOperationOutcome.Uncertain(key.hash, "no reply"))
        reviewBatchQueues(listOf(row('B')), mapOf(environment to BatchQueueTarget("Box", { throw java.io.IOException() }) { true }),
            emptyMap(), BatchQueueEdge.FRONT, receipts)
        assertTrue(receipts.blocksWrite(key))
    }

    @Test fun aSilentClientIsUncertainOnlyAfterTheRequestMayHaveLeft() {
        assertTrue(noReply("a".repeat(40), sent = true) is ClientOperationOutcome.Uncertain)
        assertTrue(noReply("a".repeat(40), sent = false) is ClientOperationOutcome.Refused)
    }

    @Test fun anUnreadableClientIsNotReportedAsAChangedJobAndEndsTheBatch() = runBlocking {
        var asked = 0
        val target = TypedRemoveTarget("aria2", { asked++; throw java.io.IOException("offline") }) { true }
        val lines = removeSelectedJobs(listOf(row('A'), row('B')), mapOf(environment to target),
            ProtocolOperationReceiptOwner(), { _, _ -> error("Nothing was removed") }) { true }
        assertEquals(1, asked)
        assertEquals(listOf("A: Not removed. aria2 could not be read, so nothing was sent.", "1 more was not attempted."), lines)
    }
}
