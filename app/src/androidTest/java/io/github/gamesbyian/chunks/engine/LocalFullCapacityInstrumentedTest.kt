package io.github.gamesbyian.chunks.engine

import androidx.test.platform.app.InstrumentationRegistry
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

class LocalFullCapacityInstrumentedTest {
    @get:Rule val temp = TemporaryFolder(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir)

    @Test fun mixedFullIdentitiesRequireExactReceiptsAndCannotAuthorizeDeletion() = runBlocking {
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
                val result = engine.addStoppedChecked(bytes, folder, identity)
                if (result is LocalAddResult.Refused) error(result.reason)
                val row = (result as LocalAddResult.AddedStopped).status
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
            assertEquals(LocalCommandOutcome.REFUSED, review.start {
                // A pending receipt blocks a keep-data removal, even via a forged choice.
                LocalCapacityStartReview.Approval(mapOf(automatic.infoHash to Action.REMOVE), emptySet(), false)
            })
            assertFalse(checkLocalStartReceipt(owner, ticket, key(hold), hold.nativeReviewToken, engine) { true })
            assertFalse(checkLocalStartReceipt(owner, ticket, key(automatic), "stale", engine) { true })
            assertTrue(checkLocalStartReceipt(owner, ticket, key(automatic), automatic.nativeReviewToken, engine) { true })
            assertFalse(requireNotNull(engine.status(automatic.infoHash)).automaticallyManaged)
            for (action in listOf(Action.REMOVE, Action.DELETE)) {
                assertEquals(LocalCommandOutcome.REFUSED, review.start { request ->
                    assertFalse(hold.infoHash in request.deletionScopes)
                    LocalCapacityStartReview.Approval(mapOf(hold.infoHash to action),
                        setOf(hold.infoHash), false)
                })
            }
            assertTrue(readLocalQueueMembership(engine, key(hold).storedIdentity()))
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

    @Test fun reviewedRemovalRetainsBothV2AndHybridFilesBeforeStartingTheTarget() = removeJobs(false)

    @Test fun onlyTheConsentedHybridPayloadIsDeletedBeforeStartingTheTarget() = removeJobs(true)

    private fun removeJobs(deleteHybrid: Boolean) = runBlocking {
        val folder = temp.newFolder("payload")
        val source = temp.newFolder("source")
        LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0",
            stateDirectory = temp.newFolder("state"))).use { engine ->
            engine.start()
            val jobs = (1..3).map { i ->
                val file = File(source, "keep-$i.bin").apply { writeBytes(ByteArray(33_000) { i.toByte() }) }
                val bytes = TorrentBuilder().path(file).pieceSize(16_384).apply {
                    if (i != 2) flags(TorrentBuilder.V2_ONLY)
                }.generate().entry().bencode()
                if (i < 3) file.copyTo(File(folder, file.name))
                val identity = TorrentMetainfoReader.inspectV2(bytes).identity
                val result = engine.addStoppedChecked(bytes, folder, identity)
                if (result is LocalAddResult.Refused) error(result.reason)
                val row = (result as LocalAddResult.AddedStopped).status
                if (i < 3) assertEquals(LocalCommandOutcome.VERIFIED, engine.resume(row.infoHash).outcome)
                row
            }
            val target = jobs.last()
            val victims = jobs.take(2)
            withTimeout(30_000L) {
                while (victims.any { engine.status(it.infoHash)?.state != LocalTransferState.SEEDING } ||
                    engine.status(target.infoHash)?.state != LocalTransferState.DOWNLOADING) delay(50)
            }
            assertTrue(engine.setQueueLimit(requireNotNull(engine.queueActivity()), LocalSlot.OVERALL, 2))
            val history = mutableListOf<List<Persisted>>()
            val owner = ProtocolOperationReceiptOwner().apply {
                attach(object : ProtocolOperationReceiptOwner.Journal {
                    override fun load() = emptyList<Persisted>()
                    override fun save(entries: List<Persisted>): Boolean { history += entries.toList(); return true }
                })
            }
            fun key(row: LocalTransferStatus) = UnifiedTransferKey.fromLocal(EnvironmentSnapshots.LOCAL, row)
            val evidence = mutableListOf<String>()
            val review = LocalCapacityStartReview(engine, target.infoHash, setOf(target.infoHash), { true },
                { true }, evidence, owner, key(target), target.nativeReviewToken)
            val hybrid = victims.last()
            val choices = victims.associate {
                it.infoHash to if (deleteHybrid && it == hybrid) Action.DELETE else Action.REMOVE
            }
            val extra = File(folder, "unrelated").apply { writeText("keep") }
            if (deleteHybrid) {
                assertEquals(LocalCommandOutcome.REFUSED, review.start {
                    LocalCapacityStartReview.Approval(choices, emptySet(), false)
                })
                assertTrue(victims.all { engine.status(it.infoHash) != null })
                assertTrue(history.flatten().isEmpty())
            }
            val outcome = review.start { request ->
                assertEquals(choices.keys, request.deletionScopes.keys)
                for (victim in victims) {
                    val scope = request.deletionScopes.getValue(victim.infoHash)
                    assertEquals(victim.verifiedV2Identity, scope.owner)
                    assertEquals(victim.nativeReviewToken, scope.registration)
                    assertEquals(33_000L, scope.bytes)
                }
                assertEquals(choices.keys, request.plan.eligible.map { it.infoHash }.toSet())
                LocalCapacityStartReview.Approval(choices, if (deleteHybrid) setOf(hybrid.infoHash) else emptySet(), false)
            }
            assertEquals(evidence.toString(), LocalCommandOutcome.VERIFIED, outcome)
            assertTrue(history.last().isEmpty())
            for (row in victims) {
                val deleted = deleteHybrid && row == hybrid
                val kind = if (deleted) ProtocolOperationKind.REMOVE_DATA else ProtocolOperationKind.REMOVE
                assertTrue(history.flatten().any { it.kind == kind.name && it.hash == key(row).storedIdentity() })
                assertFalse(readLocalQueueMembership(engine, key(row).storedIdentity()))
                if (deleted) assertFalse(File(folder, row.name).exists())
                else assertArrayEquals(File(source, row.name).readBytes(), File(folder, row.name).readBytes())
            }
            assertEquals("keep", extra.readText())
            assertFalse(requireNotNull(engine.status(target.infoHash)).stopped)
        }
    }

    @Test fun queuedHybridWaitsForTheEarlierV2DownloadAndStopWithdrawsConsent() = runBlocking {
        val folder = temp.newFolder("downloads")
        val source = temp.newFolder("definitions")
        LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0",
            countSlowTransfers = true, stateDirectory = temp.newFolder("state"))).use { engine ->
            engine.start()
            val jobs = (1..2).map { i ->
                val file = File(source, "file-$i.bin").apply { writeBytes(ByteArray(33_000) { i.toByte() }) }
                val bytes = TorrentBuilder().path(file).pieceSize(16_384).apply {
                    if (i != 2) flags(TorrentBuilder.V2_ONLY)
                }.generate().entry().bencode()
                val identity = TorrentMetainfoReader.inspectV2(bytes).identity
                val result = engine.addStoppedChecked(bytes, folder, identity)
                if (result is LocalAddResult.Refused) error(result.reason)
                val row = (result as LocalAddResult.AddedStopped).status
                if (i == 1) assertEquals(LocalCommandOutcome.VERIFIED, engine.resume(row.infoHash).outcome)
                row
            }
            val (first, target) = jobs
            withTimeout(15_000L) {
                while (engine.list().any { it.state != LocalTransferState.DOWNLOADING }) delay(50)
            }
            assertTrue(engine.setQueueLimit(requireNotNull(engine.queueActivity()), LocalSlot.DOWNLOADS, 1))
            assertEquals(LocalCommandOutcome.VERIFIED, engine.returnToQueueIfMatching(
                requireNotNull(engine.status(first.infoHash))) { true })
            val history = mutableListOf<List<Persisted>>()
            val journal = object : ProtocolOperationReceiptOwner.Journal {
                override fun load() = history.lastOrNull().orEmpty()
                override fun save(entries: List<Persisted>): Boolean { history += entries.toList(); return true }
            }
            val owner = ProtocolOperationReceiptOwner().apply { attach(journal) }
            fun key(row: LocalTransferStatus) = UnifiedTransferKey.fromLocal(EnvironmentSnapshots.LOCAL, row)
            val review = LocalCapacityStartReview(engine, target.infoHash, setOf(target.infoHash), { true },
                { true }, mutableListOf(), owner, key(target), target.nativeReviewToken)
            assertEquals(LocalCommandOutcome.VERIFIED, review.start { request ->
                assertTrue(request.plan.canQueueNext())
                LocalCapacityStartReview.Approval(emptyMap(), emptySet(), false, queueNext = true)
            })
            assertEquals(setOf(key(target).storedIdentity()), history.flatten().map { it.hash }.toSet())
            assertTrue(history.last().isEmpty())
            assertTrue(requireNotNull(engine.status(target.infoHash)).waitingForSlot)
            assertFalse(requireNotNull(engine.status(first.infoHash)).waitingForSlot)
            assertEquals(LocalCommandOutcome.VERIFIED, engine.setVerifiedStarted(
                key(target).identity, target.nativeReviewToken, false).outcome)
            val held = requireNotNull(engine.status(target.infoHash))
            assertTrue(held.stopped && !held.automaticallyManaged)
        }
    }
}
