package io.github.gamesbyian.chunks.engine

import io.github.gamesbyian.chunks.LocalCapacityStartReview
import io.github.gamesbyian.chunks.LocalStartCapacity.Action
import io.github.gamesbyian.chunks.ProtocolOperationReceiptOwner
import io.github.gamesbyian.chunks.ProtocolOperationReceiptOwner.Persisted
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.checkLocalStartReceipt
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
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

    @Test fun v1WithSpareCapacityNeedsADurableReceiptAndCanCheckPresenceWithoutReplay() = runBlocking {
        DesktopLibtorrent.ensureLoaded()
        val state = temp.newFolder("state")
        val file = temp.newFile("small.bin").apply { writeBytes(ByteArray(33000)) }
        val bytes = TorrentBuilder().path(file).pieceSize(16384).flags(TorrentBuilder.V1_ONLY)
            .generate().entry().bencode()
        var writable = false
        var saved = emptyList<Persisted>()
        var interrupted = emptyList<Persisted>()
        val journal = object : ProtocolOperationReceiptOwner.Journal {
            override fun load() = saved
            override fun save(entries: List<Persisted>): Boolean {
                if (!writable) return false
                saved = entries.toList()
                if (saved.isNotEmpty()) interrupted = saved
                return true
            }
        }
        val config = LocalEngineConfig(stateDirectory = state, listenInterfaces = "127.0.0.1:0")
        val original = LocalTorrentEngine(config).use { engine ->
            engine.start()
            val row = (engine.addStoppedChecked(bytes, temp.newFolder("dest")) as LocalAddResult.AddedStopped).status
            val hash = row.infoHash
            val owner = ProtocolOperationReceiptOwner().apply { attach(journal) }
            val review = LocalCapacityStartReview(engine, hash, setOf(hash), { true }, { true }, mutableListOf(),
                owner, generation = row.nativeReviewToken)
            assertEquals(LocalCommandOutcome.REFUSED, review.start { error("No limit") })
            assertTrue(requireNotNull(engine.status(hash)).stopped)
            writable = true
            assertEquals(LocalCommandOutcome.VERIFIED, review.start { error("No limit") })
            assertEquals("START", interrupted.single().kind)
            assertEquals(hash, interrupted.single().hash)
            assertTrue(saved.isEmpty())
            assertTrue(engine.saveResumeDataFor(hash))
            row
        }
        saved = interrupted
        LocalTorrentEngine(config).use { cold ->
            cold.start()
            val owner = ProtocolOperationReceiptOwner().apply { attach(journal) }
            val ticket = owner.checkable(EnvironmentSnapshots.LOCAL.value).single().ticket
            val key = UnifiedTransferKey.of(EnvironmentSnapshots.LOCAL, original.infoHash)
            val row = requireNotNull(cold.status(original.infoHash))
            assertFalse(checkLocalStartReceipt(owner, ticket, key, original.nativeReviewToken, cold) { true })
            assertFalse(checkLocalStartReceipt(owner, ticket, key, row.nativeReviewToken, cold) { false })
            assertTrue(owner.blocksWrite(ticket.key))
            assertTrue(checkLocalStartReceipt(owner, ticket, key, row.nativeReviewToken, cold) { true })
            assertFalse(owner.blocksWrite(ticket.key))
            assertTrue(requireNotNull(cold.status(row.infoHash)).stopped)
        }
    }

    @Test fun fiveActiveCancelRejectUnapprovedDeleteThenExecuteEveryMixedChoice() = mixedQueue(temp, Topics.V1)

    @Test fun pendingTargetNeedsItsOwnDownloadSlotAndCannotDisplaceAnotherJob() = runBlocking {
        DesktopLibtorrent.ensureLoaded()
        val state = temp.newFolder("pending")
        LocalTorrentEngine(LocalEngineConfig(stateDirectory = state, listenInterfaces = "127.0.0.1:0")).use { engine ->
            engine.start()
            assertTrue(engine.setQueueLimit(requireNotNull(engine.queueActivity()), LocalSlot.DOWNLOADS, 1))
            val active = "da".repeat(20)
            val target = "ef".repeat(20)
            val digest = "cb".repeat(32)
            val folder = temp.newFolder("target")
            val uri = "magnet:?xt=urn:btih:$target&xt=urn:btmh:1220$digest&so=1"
            val pending = engine.addMagnet(uri, folder) as LocalAddResult.FetchingMetadata
            assertEquals(LocalCommandOutcome.VERIFIED, engine.pause(target).outcome)
            assertTrue(engine.addMagnet("magnet:?xt=urn:btih:$active", temp.newFolder("active"))
                is LocalAddResult.FetchingMetadata)
            val review = LocalCapacityStartReview(engine, target, setOf(target), { true }, { true },
                mutableListOf(), ProtocolOperationReceiptOwner(), generation = pending.status.nativeReviewToken)
            var prompted = false
            assertEquals(LocalCommandOutcome.REFUSED, review.start {
                prompted = true
                assertEquals(digest, it.pending?.proposedV2)
                assertEquals("1", it.pending?.indices)
                assertTrue(it.plan.eligible.isEmpty())
                assertTrue(it.plan.counts().single { count ->
                    count.slot == io.github.gamesbyian.chunks.LocalStartCapacity.Slot.DOWNLOAD
                }.binding)
                null
            })
            assertTrue(prompted)
            assertEquals(LocalCommandOutcome.REFUSED, review.start {
                LocalCapacityStartReview.Approval(mapOf(active to Action.HOLD), emptySet(), true)
            })
            assertTrue(requireNotNull(engine.status(target)).stopped)
            assertEquals(LocalCommandOutcome.VERIFIED, review.start {
                LocalCapacityStartReview.Approval(emptyMap(), emptySet(), true)
            })
            assertFalse(requireNotNull(engine.status(active)).stopped)
            assertTrue(requireNotNull(engine.pendingRequest(target, pending.status.nativeReviewToken, folder.path)).startRequested)
            assertEquals(0L, requireNotNull(engine.status(target)).payloadDownloadedBytes)
        }
    }

    @Test fun activeMagnetCountsWithoutBlockingAReviewedPauseOrBecomingEligible() = runBlocking {
        DesktopLibtorrent.ensureLoaded()
        val payload = temp.newFolder("queue")
        val source = temp.newFolder("source")
        LocalTorrentEngine(LocalEngineConfig(stateDirectory = temp.newFolder("state"), listenInterfaces = "127.0.0.1:0")).use { engine ->
            engine.start()
            assertTrue(engine.setQueueLimit(requireNotNull(engine.queueActivity()), LocalSlot.DOWNLOADS, 2))
            val (first, target) = (1..2).map { index ->
                val file = File(source, "$index.bin").apply { writeBytes(ByteArray(33_000) { index.toByte() }) }
                val definition = TorrentBuilder().path(file).pieceSize(16384)
                    .flags(TorrentBuilder.V1_ONLY).generate().entry().bencode()
                (engine.addStoppedChecked(definition, payload) as LocalAddResult.AddedStopped).status.infoHash
            }
            assertEquals(LocalCommandOutcome.VERIFIED, engine.resume(first).outcome)
            val key = "ca".repeat(20)
            val pending = engine.addMagnet("magnet:?xt=urn:btih:$key", temp.newFolder("magnet"))
                as LocalAddResult.FetchingMetadata
            withTimeout(15_000L) {
                while (engine.list().any { it.state != (if (it.infoHash == key)
                    LocalTransferState.DOWNLOADING_METADATA else LocalTransferState.DOWNLOADING) }) delay(50)
            }
            val review = LocalCapacityStartReview(engine, target, setOf(target), { true }, { true },
                mutableListOf(), ProtocolOperationReceiptOwner())
            assertEquals(LocalCommandOutcome.REFUSED, review.start {
                assertEquals(listOf(first), it.plan.eligible.map { row -> row.infoHash })
                assertTrue(it.deletionScopes.isEmpty())
                assertTrue(key in it.plan.protected)
                LocalCapacityStartReview.Approval(mapOf(key to Action.HOLD), emptySet(), false)
            })
            assertFalse(requireNotNull(engine.status(first)).stopped)
            assertEquals(LocalCommandOutcome.VERIFIED, review.start {
                val holds = requireNotNull(it.plan.suggestHolds(emptyMap()))
                assertEquals(mapOf(first to Action.HOLD), holds)
                LocalCapacityStartReview.Approval(holds, emptySet(), false)
            })
            assertTrue(requireNotNull(engine.status(first)).stopped)
            assertFalse(requireNotNull(engine.status(target)).stopped)
            val after = requireNotNull(engine.status(key))
            assertFalse(after.stopped)
            assertFalse(after.metadataKnown)
            assertEquals(pending.status.nativeReviewToken, after.nativeReviewToken)
        }
    }

    @Test fun queueEnrollmentRefusesRedirectedAndShortenedDestinationsBeforeNativeManagement() {
        DesktopLibtorrent.ensureLoaded()
        val source = temp.newFolder("source")
        val place = temp.newFolder("place")
        val canary = temp.newFile("outside").apply { writeText("untouched") }
        LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0", stateDirectory = temp.newFolder("state"))).use { engine ->
            engine.start()
            for (redirect in listOf(false, true)) {
                val input = File(source, "target-$redirect.bin").apply { writeBytes(kotlin.random.Random(45).nextBytes(65536)) }
                val definition = TorrentBuilder().path(input).pieceSize(16384).flags(TorrentBuilder.V1_ONLY)
                    .generate().entry().bencode()
                val file = File(place, input.name)
                if (!redirect) file.writeBytes(input.readBytes().copyOf(32768))
                val added = engine.addStoppedChecked(definition, place) as LocalAddResult.AddedStopped
                val key = added.status.infoHash
                assertEquals(LocalCommandOutcome.VERIFIED, engine.recheckRegistration(added.status).outcome)
                val reviewed = requireNotNull(engine.status(key))
                assertEquals(if (redirect) 0L else 32768L, reviewed.doneBytes)
                if (redirect) java.nio.file.Files.createSymbolicLink(file.toPath(), canary.toPath())
                else file.writeBytes(byteArrayOf(1))
                assertEquals(LocalCommandOutcome.REFUSED, engine.enqueuePausedDownload(reviewed) { true })
                val held = requireNotNull(engine.status(key))
                assertTrue(held.stopped)
                assertFalse(held.automaticallyManaged)
                assertEquals("untouched", canary.readText())
                if (!redirect) assertEquals(1L, file.length())
            }
        }
    }

    @Test fun laterDownloadWaitsAndIsPromotedWithoutForcingOrPausingTheFirst() = runBlocking {
        DesktopLibtorrent.ensureLoaded()
        val payload = temp.newFolder("waiting")
        val source = temp.newFolder("originals")
        LocalTorrentEngine(LocalEngineConfig(countSlowTransfers = true, listenInterfaces = "127.0.0.1:0")).use { engine ->
            engine.start()
            assertTrue(engine.setQueueLimit(requireNotNull(engine.queueActivity()), LocalSlot.DOWNLOADS, 1))
            val jobs = (0..2).map { index ->
                val file = File(source, "later-$index.bin").apply { writeBytes(ByteArray(33_000) { index.toByte() }) }
                val metainfo = TorrentBuilder().path(file).pieceSize(16_384)
                    .flags(TorrentBuilder.V1_ONLY).generate().entry().bencode()
                (engine.addStoppedChecked(metainfo, payload) as LocalAddResult.AddedStopped).status.infoHash
            }
            val (first, target, last) = jobs
            assertEquals(LocalCommandOutcome.VERIFIED, engine.resume(first).outcome)
            withTimeout(15_000L) {
                while (engine.list().any { it.state != LocalTransferState.DOWNLOADING }) delay(50)
            }
            val receipts = mutableListOf<String>()
            val owner = ProtocolOperationReceiptOwner()
            val review = LocalCapacityStartReview(engine, target, setOf(target), { true }, { true }, receipts, owner)
            val wait = LocalCapacityStartReview.Approval(emptyMap(), emptySet(), false, queueNext = true)
            assertEquals(LocalCommandOutcome.REFUSED, review.start {
                assertFalse(it.plan.canQueueNext())
                wait
            })
            assertEquals(LocalCommandOutcome.VERIFIED,
                engine.returnToQueueIfMatching(requireNotNull(engine.status(first))) { true })
            assertEquals(LocalCommandOutcome.REFUSED, review.start {
                assertTrue(it.plan.canQueueNext())
                LocalCapacityStartReview.Approval(mapOf(first to Action.HOLD), emptySet(), false, queueNext = true)
            })
            assertEquals(LocalCommandOutcome.REFUSED, review.start {
                assertTrue(it.plan.canQueueNext())
                assertTrue(engine.setQueueLimit(it.plan.limits, LocalSlot.DOWNLOADS, 2))
                wait
            })
            assertTrue(requireNotNull(engine.status(target)).stopped)
            assertTrue(engine.setQueueLimit(requireNotNull(engine.queueActivity()), LocalSlot.DOWNLOADS, 1))
            val result = review.start { assertTrue(it.plan.canQueueNext()); wait }
            assertEquals(receipts.toString(), LocalCommandOutcome.VERIFIED, result)
            assertTrue(receipts.last().contains("Waiting for a download slot"))
            assertTrue(requireNotNull(engine.status(target)).waitingForSlot)
            assertFalse(requireNotNull(engine.status(first)).waitingForSlot)
            val join = LocalCapacityStartReview(engine, last, setOf(last), { true }, { true }, receipts, owner)
            val protected = LocalCapacityStartReview(engine, last, setOf(target, last), { true }, { true }, receipts, owner)
            assertEquals(LocalCommandOutcome.REFUSED, protected.start {
                assertFalse(it.plan.canQueueNext())
                wait
            })
            assertTrue(requireNotNull(engine.status(last)).stopped)
            val joined = join.start {
                assertEquals(listOf(target), it.plan.waiters.map { row -> row.infoHash })
                assertTrue(it.plan.queueNextBlock(), it.plan.canQueueNext())
                wait
            }
            assertEquals(receipts.toString(), LocalCommandOutcome.VERIFIED, joined)
            assertTrue(requireNotNull(engine.status(last)).waitingForSlot)
            assertTrue(requireNotNull(engine.status(target)).waitingForSlot)
            assertFalse(requireNotNull(engine.status(first)).waitingForSlot)
            assertEquals(LocalCommandOutcome.VERIFIED, engine.pause(first).outcome)
            withTimeout(45_000L) {
                while (engine.status(target)?.waitingForSlot != false) delay(100)
            }
            val promoted = requireNotNull(engine.status(target))
            assertTrue(promoted.automaticallyManaged && !promoted.stopped)
            assertTrue(requireNotNull(engine.status(last)).waitingForSlot)
            assertEquals(LocalCommandOutcome.VERIFIED, engine.pause(target).outcome)
            withTimeout(45_000L) {
                while (engine.status(last)?.waitingForSlot != false) delay(100)
            }
            assertFalse(requireNotNull(engine.status(last)).stopped)
            assertTrue(requireNotNull(engine.status(first)).stopped)
        }
    }
}

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(manifest = org.robolectric.annotation.Config.NONE, sdk = [35],
    shadows = [ResumeHostOsShadow::class])
@org.robolectric.annotation.SQLiteMode(org.robolectric.annotation.SQLiteMode.Mode.NATIVE)
class LocalHybridQueueDeletionTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun hybridDeleteRequiresBothTopicsAndFreshConsentBeforeMixedQueueStart() = mixedQueue(temp, Topics.BOTH)

    @Test fun pureV2DeleteRequiresItsWholeTopicAndFreshConsentBeforeMixedQueueStart() = mixedQueue(temp, Topics.V2)
}

private enum class Topics { V1, BOTH, V2 }

private fun mixedQueue(temp: TemporaryFolder, topics: Topics) = runBlocking {
    val hybrid = topics != Topics.V1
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
                .apply {
                    if (!hybrid || index != 3) flags(TorrentBuilder.V1_ONLY) else if (topics == Topics.V2) flags(TorrentBuilder.V2_ONLY)
                }.generate().entry().bencode()
            val add = if (hybrid && index == 3) engine.addStoppedChecked(metainfo, payload,
                io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.inspectV2(metainfo).identity)
                else engine.addStoppedChecked(metainfo, payload)
            check(add is LocalAddResult.AddedStopped) { "Checked Add failed at job $index" }
            val job = add.status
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
        val stored = UnifiedTransferKey.fromLocal(EnvironmentSnapshots.LOCAL, current).storedIdentity()
        if (hybrid) {
            val identity = requireNotNull(current.verifiedV2Identity)
            assertEquals(if (topics == Topics.V2) requireNotNull(identity.v2) else identity.encode(), stored)
            assertEquals(identity, stale.owner)
            val wrong = identity.copy(v2 = "d".repeat(64))
            assertTrue(engine.queueDeletionScope(current.copy(verifiedV2Identity = null)) is LocalQueueDeletion.Blocked)
            assertEquals(LocalDeleteDataDispatch.REFUSED, engine.removeQueuePayload(
                current.copy(verifiedV2Identity = wrong), stale.copy(owner = wrong)).dispatch)
            assertEquals(LocalDeleteDataDispatch.REFUSED, engine.removeQueuePayload(current, stale.copy(owner = wrong)).dispatch)
            assertEquals(LocalDeleteDataDispatch.REFUSED, engine.removeQueuePayload(current, stale.copy(registration = "old")).dispatch)
            if (topics == Topics.V2) {
                assertNull(identity.v1)
                assertTrue(engine.previewDeleteWithData(current) is LocalDeleteDataPreview.Reviewed)
                assertEquals("a short hash alone deletes nothing", LocalDeleteDataDispatch.REFUSED, engine.removeWithDataIfMatching(
                    current.infoHash, current.name, current.savePath, current.nativeReviewToken).dispatch)
                assertEquals(LocalDeleteDataDispatch.REFUSED,
                    engine.removeReviewedPayload(current.copy(verifiedV2Identity = wrong)).dispatch)
            }
            assertArrayEquals(original, deleted.readBytes())
        }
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
        assertTrue(receipts.toString(), receipts.any { "Could not save the pending action" in it })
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
        assertEquals(jobs.toSet() - jobs[2] + stored, pending.map { it.hash }.toSet())
        assertEquals("START", pending.last().kind)
        assertEquals(if (topics == Topics.V2) "FULL_REMOVE_DATA" else "REMOVE_DATA",
            pending.single { it.hash == stored }.kind)
        assertEquals("REMOVE", pending.single { it.hash == jobs[1] }.kind)
        assertEquals("RETURN_TO_QUEUE", pending.single { it.hash == jobs[4] }.kind)
        assertEquals(2, pending.count { it.kind == "STOP" })
        assertTrue(pending.all { it.phase == "POSSIBLE_WRITE" && it.profileId == EnvironmentSnapshots.LOCAL.value })
        assertTrue(journal.load().isEmpty())

        // Restore the exact durable state at the deletion interruption point.
        history += listOf(pending.single { it.hash == stored })
        val restored = ProtocolOperationReceiptOwner().apply { attach(journal) }
        val receipt = restored.checkable(EnvironmentSnapshots.LOCAL.value).single()
        assertTrue(restored.blocksWrite(receipt.ticket.key))
        if (topics == Topics.V2) {
            assertNull(restored.beginReviewedLocalQueueDelete(receipt.ticket.key, current.nativeReviewToken, stale))
        } else assertNull(restored.begin(receipt.ticket.key, "replacement", receipt.ticket.kind))
        assertTrue(restored.reconcile(receipt.ticket, present = false))
        val result = requireNotNull(restored.receipt(receipt.ticket.key)).description()
        assertTrue(result.contains("still not independently verified"))
        assertTrue(result.contains("Nothing was retried"))
        assertTrue(journal.load().isEmpty())
    }
}
