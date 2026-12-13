package io.github.gamesbyian.chunks.engine

import io.github.gamesbyian.chunks.checkLocalStartReceipt
import io.github.gamesbyian.chunks.readLocalQueueMembership
import io.github.gamesbyian.chunks.ProtocolOperationKind
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import io.github.gamesbyian.chunks.LocalCapacityStartReview
import io.github.gamesbyian.chunks.LocalStartCapacity.Action
import io.github.gamesbyian.chunks.ProtocolOperationReceiptOwner
import io.github.gamesbyian.chunks.ProtocolOperationReceiptOwner.Persisted
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import java.io.File
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.libtorrent4j.TorrentBuilder

class LocalCapacityStartReviewTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun mixedFullIdentitiesRequireExactReceiptsAndCannotAuthorizeRemoval() = runBlocking {
        DesktopLibtorrent.ensureLoaded()
        val folder = temp.newFolder("downloads")
        val source = temp.newFolder("definitions")
        LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0",
            stateDirectory = temp.newFolder("state"))).use { engine ->
            engine.start()
            val jobs = (1..3).map { i ->
                val file = File(source, "file-$i.bin").apply { writeBytes(ByteArray(33_000) { i.toByte() }) }
                val bytes = TorrentBuilder().path(file).pieceSize(16_384).apply {
                    if (i != 2) flags(TorrentBuilder.V2_ONLY)
                }.generate().entry().bencode()
                val identity = TorrentMetainfoReader.inspectV2(bytes).identity
                val row = (engine.addStoppedChecked(bytes, folder, identity) as LocalAddResult.AddedStopped).status
                if (i < 3) assertEquals(LocalCommandOutcome.VERIFIED, engine.resume(row.infoHash).outcome)
                row
            }
            val (hold, automatic, target) = jobs
            withTimeout(15_000L) {
                while (engine.list().any { it.state != LocalTransferState.DOWNLOADING }) delay(50)
            }
            assertTrue(engine.setQueueLimit(requireNotNull(engine.queueActivity()), LocalSlot.OVERALL, 2))
            val history = mutableListOf<List<Persisted>>()
            val journal = object : ProtocolOperationReceiptOwner.Journal {
                override fun load() = history.lastOrNull().orEmpty()
                override fun save(entries: List<Persisted>): Boolean { history += entries.toList(); return true }
            }
            val owner = ProtocolOperationReceiptOwner().apply { attach(journal) }
            fun key(row: LocalTransferStatus) = UnifiedTransferKey.fromLocal(EnvironmentSnapshots.LOCAL, row)
            val review = LocalCapacityStartReview(engine, target.infoHash, setOf(target.infoHash), { true },
                { true }, mutableListOf(), owner, key(target), target.nativeReviewToken)
            val pending = ProtocolOperationReceiptOwner.Key("local", key(automatic).storedIdentity())
            val ticket = requireNotNull(owner.begin(pending, automatic.nativeReviewToken, ProtocolOperationKind.RETURN_TO_QUEUE))
            assertTrue(owner.possibleWrite(ticket))
            owner.cancel(ticket)
            assertEquals(LocalCommandOutcome.REFUSED, review.start { request ->
                assertEquals(listOf(hold.infoHash), request.plan.eligible.map { it.infoHash })
                null
            })
            assertFalse(checkLocalStartReceipt(owner, ticket, key(hold), hold.nativeReviewToken, engine) { true })
            assertFalse(checkLocalStartReceipt(owner, ticket, key(automatic), "stale", engine) { true })
            assertTrue(checkLocalStartReceipt(owner, ticket, key(automatic), automatic.nativeReviewToken, engine) { true })
            assertFalse(requireNotNull(engine.status(automatic.infoHash)).automaticallyManaged)
            for (action in listOf(Action.REMOVE, Action.DELETE)) {
                assertEquals(LocalCommandOutcome.REFUSED, review.start { request ->
                    assertTrue(request.deletionScopes.isEmpty())
                    LocalCapacityStartReview.Approval(mapOf(hold.infoHash to action),
                        if (action == Action.DELETE) setOf(hold.infoHash) else emptySet(), false)
                })
            }
            assertTrue(readLocalQueueMembership(engine, key(automatic).storedIdentity()))
            assertFalse(readLocalQueueMembership(engine, "ad".repeat(32)))
            assertThrows(Exception::class.java) {
                readLocalQueueMembership(engine, hold.infoHash + "be".repeat(12))
            }
            history.clear()
            assertEquals(LocalCommandOutcome.VERIFIED, review.start {
                LocalCapacityStartReview.Approval(mapOf(hold.infoHash to Action.HOLD,
                    automatic.infoHash to Action.RETURN), emptySet(), false)
            })
            assertTrue(requireNotNull(engine.status(hold.infoHash)).stopped)
            assertTrue(requireNotNull(engine.status(automatic.infoHash)).automaticallyManaged)
            assertFalse(requireNotNull(engine.status(target.infoHash)).stopped)
            assertEquals(jobs.map { key(it).storedIdentity() }.toSet(), history.flatten().map { it.hash }.toSet())
            assertTrue(history.last().isEmpty())
            val limits = requireNotNull(engine.queueActivity())
            val impact = requireNotNull(limits.managedImpact()).single()
            val identity = requireNotNull(automatic.verifiedV2Identity)
            assertTrue(impact.contains(requireNotNull(identity.v1)))
            assertTrue(impact.contains(requireNotNull(identity.v2)))
            assertFalse(engine.setQueueLimit(limits.copy(jobs = limits.jobs.map {
                if (it.managed) it.copy(verifiedV2Identity = null) else it
            }), LocalSlot.OVERALL, 3))
            assertTrue(engine.setQueueLimit(limits, LocalSlot.OVERALL, 3))
        }
    }

    @Test fun fiveActiveCancelRejectUnapprovedDeleteThenExecuteEveryMixedChoice() = runBlocking {
        DesktopLibtorrent.ensureLoaded()
        val payload = temp.newFolder("payload")
        val source = temp.newFolder("source")
        val state = temp.newFolder("state")
        val canary = File(payload, "unrelated").apply { writeText("keep this") }
        LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0", stateDirectory = state)).use { engine ->
            engine.start()
            val jobs = (1..6).map { index ->
                val file = File(source, "job-$index.bin").apply { writeBytes(ByteArray(33_000) { index.toByte() }) }
                val metainfo = TorrentBuilder().path(file).pieceSize(16_384)
                    .flags(TorrentBuilder.V1_ONLY).generate().entry().bencode()
                val job = (engine.addStoppedChecked(metainfo, payload) as LocalAddResult.AddedStopped).status
                if (index < 6) assertEquals(LocalCommandOutcome.VERIFIED, engine.resume(job.infoHash).outcome)
                job.infoHash
            }
            withTimeout(15_000L) {
                while (engine.list().any { it.state != LocalTransferState.DOWNLOADING }) delay(50)
            }
            val original = ByteArray(17_001) { 42 }
            val kept = File(payload, "job-2.bin").apply { writeBytes(original) }
            val deleted = File(payload, "job-3.bin").apply { writeBytes(original) }
            val receipts = mutableListOf<String>()
            val history = mutableListOf<List<Persisted>>()
            var writable = false
            val journal = object : ProtocolOperationReceiptOwner.Journal {
                override fun load() = history.lastOrNull().orEmpty()
                override fun save(entries: List<Persisted>): Boolean {
                    if (entries.isNotEmpty() && !writable) return false
                    history += entries.toList()
                    return true
                }
            }
            val owner = ProtocolOperationReceiptOwner().apply { attach(journal) }
            val review = LocalCapacityStartReview(engine, jobs.last(), setOf(jobs.last()), { true }, { true },
                receipts, owner)
            val choices = jobs.take(5).associateWith { key ->
                when (key) {
                    jobs[1] -> Action.REMOVE
                    jobs[2] -> Action.DELETE
                    jobs[4] -> Action.RETURN
                    else -> Action.HOLD
                }
            }
            assertEquals(LocalCommandOutcome.REFUSED, review.start { request ->
                assertEquals(5, request.plan.eligible.size)
                val scope = request.deletionScopes.getValue(jobs[2])
                assertEquals(original.size.toLong(), scope.bytes)
                assertEquals(deleted.absolutePath, scope.files.single().path)
                null
            })
            assertEquals(LocalCommandOutcome.REFUSED, review.start {
                LocalCapacityStartReview.Approval(choices, emptySet(), false)
            })
            // Same registration and path, but the payload grew while consent was open.
            assertEquals(LocalCommandOutcome.REFUSED, review.start {
                deleted.appendBytes(byteArrayOf(1))
                LocalCapacityStartReview.Approval(choices, setOf(jobs[2]), false)
            })
            assertEquals(17_002L, deleted.length())
            deleted.writeBytes(original)
            val current = requireNotNull(engine.status(jobs[2]))
            val stale = engine.queueDeletionScope(current) as LocalQueueDeletion.Scope
            val moved = File(payload, "prior.bin")
            assertTrue(deleted.renameTo(moved))
            deleted.writeBytes(original)
            assertEquals(LocalDeleteDataDispatch.REFUSED, engine.removeQueuePayload(current, stale).dispatch)
            assertArrayEquals(original, moved.readBytes())
            assertArrayEquals(original, deleted.readBytes())
            // No write is permitted if its recovery record could not be committed.
            assertTrue(history.flatten().isEmpty())
            assertEquals(LocalCommandOutcome.REFUSED, review.start {
                LocalCapacityStartReview.Approval(choices, setOf(jobs[2]), false)
            })
            assertTrue(receipts.any { "Could not save the pending action" in it })
            writable = true
            assertTrue(jobs.take(5).all { engine.status(it)?.stopped == false })
            assertTrue(requireNotNull(engine.status(jobs.last())).stopped)
            assertArrayEquals(original, deleted.readBytes())
            receipts.clear()
            val outcome = review.start {
                LocalCapacityStartReview.Approval(choices, setOf(jobs[2]), false)
            }
            assertEquals(receipts.toString(), LocalCommandOutcome.VERIFIED, outcome)
            assertEquals(5, receipts.count { it.endsWith("confirmed") })
            val returned = requireNotNull(engine.status(jobs[4]))
            assertTrue(returned.automaticallyManaged)
            assertFalse(returned.stopped)
            val before = requireNotNull(engine.queueActivity())
            assertTrue(requireNotNull(before.managedImpact()).single().contains(jobs[4]))
            assertTrue(engine.setQueueLimit(before, LocalSlot.OVERALL, 0))
            withTimeout(45_000L) {
                while (engine.status(jobs[4])?.waitingForSlot != true) delay(100)
            }
            val waiting = requireNotNull(engine.queueActivity())
            assertEquals(0, waiting.overall)
            assertFalse(engine.setQueueLimit(before, LocalSlot.OVERALL, 2))
            assertFalse(engine.setQueueLimit(waiting.copy(jobs = waiting.jobs.map {
                if (it.managed) it.copy(registration = "replaced") else it
            }), LocalSlot.OVERALL, 2))
            assertFalse(requireNotNull(engine.status(jobs.last())).stopped)
            assertTrue(engine.setQueueLimit(waiting, LocalSlot.OVERALL, 1))
            withTimeout(45_000L) {
                while (engine.status(jobs[4])?.waitingForSlot != false) delay(100)
            }
            assertEquals(LocalCommandOutcome.VERIFIED, engine.pause(jobs[4]).outcome)
            assertFalse(requireNotNull(engine.status(jobs[4])).automaticallyManaged)
            for (i in listOf(0, 3, 4)) assertTrue(requireNotNull(engine.status(jobs[i])).stopped)
            assertNull(engine.status(jobs[1]))
            assertNull(engine.status(jobs[2]))
            assertFalse(requireNotNull(engine.status(jobs.last())).stopped)
            assertFalse(deleted.exists())
            assertArrayEquals(original, kept.readBytes())
            assertEquals("keep this", canary.readText())
            val pending = history.flatten()
            assertEquals(6, pending.size)
            assertEquals(jobs.toSet(), pending.map { it.hash }.toSet())
            assertEquals("START", pending.last().kind)
            assertEquals("REMOVE_DATA", pending.single { it.hash == jobs[2] }.kind)
            assertEquals("REMOVE", pending.single { it.hash == jobs[1] }.kind)
            assertEquals("RETURN_TO_QUEUE", pending.single { it.hash == jobs[4] }.kind)
            assertEquals(2, pending.count { it.kind == "STOP" })
            assertTrue(pending.all { it.phase == "POSSIBLE_WRITE" && it.profileId == EnvironmentSnapshots.LOCAL.value })
            assertTrue(journal.load().isEmpty())

            // Restore the exact durable state at the deletion interruption point.
            history += listOf(pending.single { it.hash == jobs[2] })
            val restored = ProtocolOperationReceiptOwner().apply { attach(journal) }
            val receipt = restored.checkable(EnvironmentSnapshots.LOCAL.value).single()
            assertNull(restored.begin(receipt.ticket.key, "replacement", receipt.ticket.kind))
            assertTrue(restored.reconcile(receipt.ticket, present = false))
            val result = requireNotNull(restored.receipt(receipt.ticket.key)).description()
            assertTrue(result.contains("still not independently verified"))
            assertTrue(result.contains("Nothing was retried"))
            assertTrue(journal.load().isEmpty())
        }
    }
}
