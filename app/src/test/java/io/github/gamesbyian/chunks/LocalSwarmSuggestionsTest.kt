package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.engine.*
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.UnifiedTransferObservations
import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.libtorrent4j.TorrentBuilder

class LocalSwarmSuggestionsTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun pastedTopicsDiscardAddressesAndPreserveTheHybridPair() {
        val v1 = "c".repeat(40)
        val v2 = "a".repeat(64)
        val magnet = "magnet:?xt=urn:btih:$v1&xt=urn:btmh:1220$v2&tr=https://example.invalid/passkey&dn=private"
        val safe = requireNotNull(LocalStoppedSwarmReview.sourceInput(magnet))
        assertEquals("1:$v1:$v2", safe)
        assertEquals(io.github.gamesbyian.chunks.model.TorrentIdentity(v1, v2), LocalStoppedSwarmReview.sourceTopics(safe))
        assertNull(LocalStoppedSwarmReview.sourceInput("$magnet&xt=urn:btih:$v1"))
        assertNull(LocalStoppedSwarmReview.sourceInput("magnet:?xt=urn:btmh:1220$v1"))
        assertNull(LocalStoppedSwarmReview.sourceInput("magnet:?xt=%"))
        assertNull(LocalStoppedSwarmReview.sourceInput("a".repeat(8193)))
        assertNull(LocalStoppedSwarmReview.sourceTopics(safe.dropLast(1)))
    }

    @Test fun suggestsTheMatchingMemberOfAStoppedSeedAndRejectsStaleTarget() {
        DesktopLibtorrent.ensureLoaded()
        val source = temp.newFolder("source")
        val set = File(source, "set").apply { check(mkdir()) }
        val bytes = kotlin.random.Random(37).nextBytes(65536)
        val subset = bytes.copyOfRange(16384, 32768)
        val sibling = File(set, "other.bin").apply { writeBytes(subset) }
        val member = File(set, "source.bin").apply { writeBytes(bytes) }
        val destination = temp.newFolder("destination")
        val partial = File(destination, "wanted.bin").apply { writeBytes(bytes) }
        fun definition(file: File) = TorrentBuilder().path(file).pieceSize(16384)
            .flags(TorrentBuilder.V1_ONLY).generate().entry().bencode()
        val donor = definition(set)
        val receiver = definition(partial)
        val kept = bytes.copyOf().apply { fill(0, 0, 32768) }
        partial.writeBytes(kept)
        LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0",
            stateDirectory = temp.newFolder("state"))).use { engine ->
            engine.start()
            fun register(torrent: ByteArray, root: File): LocalTransferStatus {
                val added = engine.addStoppedChecked(torrent, root) as LocalAddResult.AddedStopped
                val checked = engine.recheckRegistration(added.status)
                assertEquals(LocalCommandOutcome.VERIFIED, checked.outcome)
                return requireNotNull(checked.status)
            }
            val seed = register(donor, source)
            val topic = requireNotNull(LocalStoppedSwarmReview.sourceInput("magnet:?xt=urn:btih:${seed.infoHash}"))
            assertEquals(seed.nativeReviewToken, LocalStoppedSwarmReview.source(engine, topic)?.token)
            assertNull(LocalStoppedSwarmReview.source(engine, "1:$topic:" + "d".repeat(64)))
            val roster = requireNotNull(engine.readVerifiedFileInventory(seed.infoHash)).files
            val identity = requireNotNull(engine.readVerifiedInfohashes(seed.infoHash)).identity
            assertEquals(List(5) { true }, engine.swarmSearchPieces(identity, seed.nativeReviewToken, seed.savePath))
            assertNull(engine.swarmSearchPieces(identity, "replaced", seed.savePath))
            assertNull(engine.swarmSearchPieces(identity, seed.nativeReviewToken, destination.path))
            val changed = roster.dropLast(1) + roster.last().copy(path = "changed.bin")
            assertNull(StoppedPieceComparison.donors(donor, identity, changed))
            assertNull(StoppedPieceComparison.donor(donor, identity, roster, roster.first().copy(priority = 0)))
            val target = requireNotNull(LocalStoppedSwarmReview.job(register(receiver, destination)))
            assertEquals(listOf(false, false, true, true),
                engine.swarmSearchPieces(target.key.identity, target.token, target.place))
            assertNull(LocalStoppedSwarmReview.suggestions(engine, target) { false })
            assertNull(LocalStoppedSwarmReview.suggestions(engine, target.copy(token = "replacement")) { true })
            val hints = requireNotNull(LocalStoppedSwarmReview.suggestions(engine, target) { true })
            assertEquals(listOf(32768, 16384), hints.map { it.bytes })
            assertEquals(listOf(32768, 0), hints.map { it.additional })
            assertEquals("set/other.bin", hints.last().source.member?.path)
            val hint = hints.first()
            assertEquals(seed.nativeReviewToken, hint.source.token)
            assertEquals("set/source.bin", hint.source.member?.path)
            assertEquals(32768, hint.bytes)
            assertTrue(hint.source in LocalStoppedSwarmReview.choices(engine, hint.source.copy(member = null)))
            assertTrue(engine.list().all { it.stopped })
            assertArrayEquals(bytes, member.readBytes())
            assertArrayEquals(subset, sibling.readBytes())
            assertArrayEquals(kept, partial.readBytes())

            val hash = target.key.identity.legacyLocator()
            assertEquals(LocalCommandOutcome.VERIFIED, engine.resume(hash).outcome)
            val running = requireNotNull(engine.status(hash))
            assertFalse(running.stopped)
            assertNull(LocalStoppedSwarmReview.job(running))
            val expected = UnifiedTransferObservations.fromLocal(EnvironmentSnapshots.LOCAL, running)
            assertNull(LocalStoppedSwarmReview.activeSuggestions(engine, expected.copy(localRegistration = "old")) { true })
            assertNull(LocalStoppedSwarmReview.activeSuggestions(engine, expected.copy(reportedSaveFolder = "/other")) { true })
            val runningHints = requireNotNull(LocalStoppedSwarmReview.activeSuggestions(engine, expected) { true })
            assertEquals(hints.map { it.source }, runningHints.map { it.source })
            assertEquals(32768, runningHints.sumOf { it.additional })
            val active = runningHints.first()
            assertEquals(hint.source, active.source)
            assertEquals(hint.bytes, active.bytes)
            assertFalse(requireNotNull(engine.status(hash)).stopped)
            assertTrue(requireNotNull(engine.status(seed.infoHash)).stopped)
            assertArrayEquals(bytes, member.readBytes())
            assertArrayEquals(kept, partial.readBytes())
        }
    }
}
