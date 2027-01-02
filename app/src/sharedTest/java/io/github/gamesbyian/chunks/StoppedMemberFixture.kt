package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.engine.peerDelivered
import io.github.gamesbyian.chunks.engine.*
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.UnifiedTransferObservations
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import java.io.File
import org.junit.Assert.*
import org.libtorrent4j.TorrentBuilder

internal object StoppedMemberFixture {
    fun run(temp: org.junit.rules.TemporaryFolder, family: Int, activeSeed: Boolean = false, missing: Boolean = false) {
        val bep52 = family != 1
        val root = temp.newFolder("destination").canonicalFile
        val source = temp.newFolder("source").canonicalFile
        val folder = File(root, "set").apply { check(mkdir()) }
        val bytes = kotlin.random.Random(43).nextBytes(49152)
        val other = kotlin.random.Random(44).nextBytes(32768)
        val original = File(folder, "part.bin").apply { writeBytes(bytes) }
        val sibling = File(folder, "other.bin").apply { writeBytes(other) }
        val donor = File(source, "seed.bin").apply { writeBytes(bytes) }
        fun definition(path: File) = TorrentBuilder().path(path).pieceSize(16384)
            .apply { if (family == 1) flags(TorrentBuilder.V1_ONLY)
                if (family == 2) flags(TorrentBuilder.V2_ONLY) }.generate().entry().bencode()
        val seed = definition(donor)
        val target = definition(folder)
        val owner = TorrentMetainfoReader.reviewLocalFile(target).identity
        val gap = bytes.copyOf().apply { fill(0, 16384, 32768) }
        val gain = if (missing) bytes.size else 16384
        if (missing) {
            check(activeSeed)
            assertTrue(original.delete())
        } else original.writeBytes(gap)
        fun originalUnchanged() {
            if (missing) assertFalse(original.exists()) else assertArrayEquals(gap, original.readBytes())
        }
        val partial = if (activeSeed) bytes else bytes.copyOf().apply { fill(0, 0, 16384); fill(0, 32768) }
        donor.writeBytes(partial)
        val config = LocalEngineConfig(listenInterfaces = "127.0.0.1:0", stateDirectory = temp.newFolder("state"),
            fileRenameRoots = { listOf(root) })
        val logs = temp.newFolder("logs").canonicalFile
        var mapped = ""
        LocalTorrentEngine(config).use { engine ->
            engine.start()
            fun register(meta: ByteArray, place: File): LocalTransferStatus {
                val add = if (bep52) engine.addStoppedChecked(meta, place, TorrentMetainfoReader.inspectV2(meta).identity)
                    else engine.addStoppedChecked(meta, place)
                val initial = (add as LocalAddResult.AddedStopped).status
                val row = requireNotNull(engine.recheckRegistration(initial).status)
                assertEquals(LocalCommandOutcome.VERIFIED, engine.toggleReviewed(row).outcome)
                assertEquals(LocalCommandOutcome.VERIFIED, engine.pause(row.infoHash).outcome)
                return requireNotNull(engine.recheckRegistration(requireNotNull(engine.status(row.infoHash))).status)
            }
            val from = register(seed, source)
            val initial = register(target, root)
            assertEquals(LocalCommandOutcome.VERIFIED, engine.resume(initial.infoHash).outcome)
            val active = UnifiedTransferObservations.fromLocal(EnvironmentSnapshots.LOCAL, requireNotNull(engine.status(initial.infoHash)))
            val runningFile = requireNotNull(LocalStoppedSwarmReview.metadataChoices(engine, active) { true }).single()
            if (!activeSeed) {
                assertEquals(LocalCommandOutcome.VERIFIED, engine.resume(from.infoHash).outcome)
                val input = TorrentMetainfoReader.reviewLocalFile(seed).identity.encode()
                assertNull(LocalSwarmSourceStop.review(engine, active, input) { true })
                val offer = requireNotNull(LocalSwarmSourceStop.review(engine, active, input, runningFile) { true })
                assertEquals(16384, offer.possible)
                assertEquals(LocalSwarmSourceStop.Result.REFUSED, LocalSwarmSourceStop.stop(engine, active,
                    offer.copy(targetFile = runningFile.copy(path = "set/other.bin"))) { true })
                assertEquals(LocalSwarmSourceStop.Result.REFUSED, LocalSwarmSourceStop.stop(engine, active, offer) { false })
                assertFalse(requireNotNull(engine.status(from.infoHash)).stopped)
                assertEquals(LocalSwarmSourceStop.Result.SAVED, LocalSwarmSourceStop.stop(engine, active, offer) { true })
                assertEquals(LocalSwarmSourceStop.Result.REFUSED, LocalSwarmSourceStop.stop(engine, active, offer) { true })
                assertFalse(requireNotNull(engine.status(initial.infoHash)).stopped)
                assertArrayEquals(partial, donor.readBytes())
            }
            val filter = if (activeSeed) {
                assertEquals(LocalCommandOutcome.VERIFIED, engine.resume(from.infoHash).outcome)
                val end = System.nanoTime() + 30_000_000_000L
                while (engine.status(from.infoHash)?.state != LocalTransferState.SEEDING) {
                    check(System.nanoTime() < end)
                    Thread.sleep(40)
                }
                assertTrue(requireNotNull(LocalStoppedSwarmReview.metadataSuggestions(engine, active, runningFile) { true }).isEmpty())
                TorrentMetainfoReader.reviewLocalFile(seed).identity.let { it.v2 ?: requireNotNull(it.v1) }
            } else null
            val metadata = requireNotNull(LocalStoppedSwarmReview.metadataSuggestions(engine, active, runningFile,
                sourceHash = filter) { true }).single()
            val sourceJob = metadata.source
            assertEquals(activeSeed, sourceJob.seeding)
            assertEquals(LocalSwarmHandoff.REFUSED, engine.stopForSwarmReview(active, sourceJob, metadata) { true })
            val checked = requireNotNull(LocalStoppedSwarmReview.metadataSuggestions(engine, active, runningFile,
                verify = listOf(sourceJob)) { true }).single()
            assertEquals(LocalSwarmHandoff.REFUSED, engine.stopForSwarmReview(active, sourceJob, checked) { false })
            assertEquals(LocalSwarmHandoff.REFUSED, engine.stopForSwarmReview(active.copy(localRegistration = "stale"), sourceJob, checked) { true })
            assertFalse(requireNotNull(engine.status(initial.infoHash)).stopped)
            assertEquals(LocalSwarmHandoff.READY, engine.stopForSwarmReview(active, sourceJob, checked) { true })
            assertEquals(LocalSwarmHandoff.REFUSED, engine.stopForSwarmReview(active, sourceJob, checked) { true })
            originalUnchanged()
            val to = requireNotNull(engine.status(initial.infoHash))
            val row = UnifiedTransferObservations.fromLocal(EnvironmentSnapshots.LOCAL, to)
            val member = requireNotNull(LocalStoppedSwarmReview.metadataChoices(engine, row) { true }).single()
            val job = requireNotNull(LocalStoppedSwarmReview.metadataSuggestions(engine, row, member, sourceHash = filter) { true }).single().source
            val verified = requireNotNull(LocalStoppedSwarmReview.metadataSuggestions(engine, row, member,
                verify = listOf(job)) { true }).single()
            assertEquals(gain.toLong(), verified.additional)
            assertEquals(verified.coverage.missing, verified.coverage.matched)
            fun checkFile() = requireNotNull(LocalMemberRecovery.check(engine, row, member, listOf(job)) { true })
            if (missing) {
                val absent = checkFile()
                assertTrue(absent.review.b.absent)
                original.writeText("prior occupant")
                assertEquals(0L, LocalMemberRecovery.run(engine, absent, logs) { false }.recovered)
                assertEquals("prior occupant", original.readText())
                assertFalse(absent.folder.exists())
                assertTrue(original.delete())
            }
            val stale = checkFile()
            assertEquals(0L, LocalMemberRecovery.run(engine, stale, logs) { true }.recovered)
            assertFalse(stale.folder.exists())
            val held = File(folder, "held.bin")
            assertTrue(sibling.renameTo(held))
            sibling.writeBytes(other)
            assertEquals(0L, LocalMemberRecovery.run(engine, stale, logs) { false }.recovered)
            assertFalse(stale.folder.exists())
            val occupied = checkFile()
            assertTrue(occupied.folder.mkdir())
            occupied.copy.writeText("untouched")
            assertEquals(0L, LocalMemberRecovery.run(engine, occupied, logs) { false }.recovered)
            assertEquals("untouched", occupied.copy.readText())
            val plan = checkFile()
            val result = LocalMemberRecovery.run(engine, plan, logs) { false }
            assertEquals(result.message, gain.toLong(), result.recovered)
            assertEquals(0L, LocalMemberRecovery.run(engine, plan, logs) { false }.recovered)
            mapped = plan.relative
            assertArrayEquals(bytes, plan.copy.readBytes())
            assertArrayEquals(other, held.readBytes())
            assertEquals(!activeSeed, engine.status(from.infoHash)?.stopped)
            if (activeSeed) assertEquals(LocalCommandOutcome.VERIFIED, engine.pause(from.infoHash).outcome)
            assertTrue(engine.list().all { it.stopped })
        }
        LocalTorrentEngine(config).use { cold ->
            cold.start()
            val row = requireNotNull(cold.status(owner.legacyLocator()))
            assertTrue(row.stopped)
            assertEquals(owner, cold.readVerifiedInfohashes(row.infoHash)?.identity)
            assertEquals(setOf(mapped, "set/other.bin"), cold.files(row.infoHash)?.map { it.path }?.toSet())
            assertEquals(1_000_000, cold.recheckRegistration(row).status?.progressPpm)
            val observation = UnifiedTransferObservations.fromLocal(EnvironmentSnapshots.LOCAL, requireNotNull(cold.status(row.infoHash)))
            assertTrue(LocalMemberRecovery.history(logs, cold, observation).single().contains("$gain recovered bytes"))
            assertArrayEquals(bytes, File(root, mapped).readBytes())
            assertArrayEquals(other, sibling.readBytes())
            originalUnchanged()
            assertArrayEquals(partial, donor.readBytes())
            val id = mapped.substringBefore('/').removePrefix("merged-")
            val log = File(logs, "member-recovery-receipts/$id.log")
            val history = log.readText()
            log.writeText(history.removeSuffix("VERIFIED\n"))
            val offers = mutableListOf<LocalMemberRecovery.Interrupted>()
            assertTrue(LocalMemberRecovery.history(logs, cold, observation) { offers += it }.single().contains("interrupted"))
            val offer = offers.single()
            assertFalse(LocalMemberRecovery.checkpoint(logs, cold, observation, offer) { false })
            assertFalse(LocalMemberRecovery.checkpoint(logs, cold, observation.copy(localRegistration = "stale"), offer) { true })
            log.writeText(history.replace(" $gain\n", " ${gain - 1}\n"))
            assertFalse(LocalMemberRecovery.checkpoint(logs, cold, observation, offer) { true })
            log.writeText(history.removeSuffix("VERIFIED\n"))
            assertTrue(LocalMemberRecovery.checkpoint(logs, cold, observation, offer) { true })
            assertFalse(LocalMemberRecovery.checkpoint(logs, cold, observation, offer) { true })
            assertEquals(history.removeSuffix("VERIFIED\n"), log.readText())
            assertTrue(LocalMemberRecovery.history(logs, cold, observation) { fail() }.single().contains("separate recheck"))
            assertTrue(requireNotNull(cold.status(row.infoHash)).stopped)
            log.writeText(history.replace(" $gain\n", " ${gain - 1}\n"))
            assertTrue(LocalMemberRecovery.history(logs, cold, observation).isEmpty())
            assertEquals(0L, cold.status(row.infoHash)?.payloadDownloadedBytes)
            assertEquals(LocalCommandOutcome.VERIFIED, cold.resume(row.infoHash).outcome)
            val receive = temp.newFolder("receive")
            LocalTorrentEngine(config.copy(stateDirectory = temp.newFolder("peer-state"))).use { peer ->
                peer.start()
                val endpoints = listOf(java.net.InetSocketAddress("127.0.0.1", cold.listenPort()))
                val result = if (bep52) peer.addStoppedChecked(target, receive, owner, endpoints)
                    else peer.addStopped(target, receive, endpoints)
                assertTrue(result is LocalAddResult.AddedStopped)
                assertEquals(LocalCommandOutcome.VERIFIED, peer.resume(row.infoHash).outcome)
                val end = System.nanoTime() + 30_000_000_000L
                while (peer.status(row.infoHash)?.progressPpm != 1_000_000 ||
                    !peerDelivered(peer.status(row.infoHash), cold.status(row.infoHash), bytes.size.toLong() + other.size)) {
                    check(System.nanoTime() < end) { "Waiting for independently received mapped files" }
                    Thread.sleep(80)
                }
                assertTrue(peer.flushCompletedForLibraryRead(row.infoHash))
                assertArrayEquals(bytes, File(receive, "set/part.bin").readBytes())
                assertArrayEquals(other, File(receive, "set/other.bin").readBytes())
            }
            originalUnchanged()
        }
    }
}
