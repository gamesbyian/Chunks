package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.engine.*
import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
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

    @Test fun progressDuringSearchCanOnlyRemovePreviouslyMatchedPieces() {
        val first = java.util.BitSet().apply { set(0); set(2) }
        val second = java.util.BitSet().apply { set(0) }
        val before = listOf(false, true, false)
        val after = listOf(true, true, false)
        fun update(have: List<Boolean>, keep: Boolean = false) =
            LocalStoppedSwarmReview.remainingMatches(before, have, listOf("a" to first, "b" to second), keep)
        assertEquals(listOf("a" to java.util.BitSet().apply { set(2) }), update(after))
        assertTrue(requireNotNull(update(after, true)).last().second.isEmpty)
        assertEquals(2, first.cardinality())
        assertEquals(1, second.cardinality())
        assertNull(update(listOf(true, false, false)))
        assertNull(update(after.dropLast(1)))
        assertNull(update(List(3) { true }))
        first.set(3)
        assertNull(update(after))
    }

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

    @Test fun aFileTooLargeForMemoryIsSearchedByMetadataAndOfferedForAnIndependentCopy() {
        DesktopLibtorrent.ensureLoaded()
        val bytes = kotlin.random.Random(49).nextBytes(StoppedPieceComparison.LIMIT + 17)
        val source = temp.newFolder("large-source")
        val destination = temp.newFolder("large-target")
        fun definition(file: File) = TorrentBuilder().path(file).pieceSize(16384)
            .flags(TorrentBuilder.V1_ONLY).generate().entry().bencode()
        val donor = definition(File(source, "source.bin").apply { writeBytes(bytes) })
        val file = File(destination, "destination.bin").apply { writeBytes(bytes) }
        val hash = io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.preview(donor).infoHashV1
        val receiver = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request(
            file.name, listOf(TorrentMetainfoBuilder.Entry(listOf(file.name), file.length()) { file.inputStream() }),
            pieceLength = 16384, similarV1 = listOf(hash))).torrent
        bytes.fill(0, 0, 16384)
        file.writeBytes(bytes)
        LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0",
            stateDirectory = temp.newFolder("large-state"))).use { engine ->
            engine.start()
            fun register(torrent: ByteArray, root: File): LocalTransferStatus {
                val added = engine.addStoppedChecked(torrent, root) as LocalAddResult.AddedStopped
                return requireNotNull(engine.recheckRegistration(added.status).status)
            }
            val seed = register(donor, source)
            val target = register(receiver, destination)
            val expected = UnifiedTransferObservations.fromLocal(EnvironmentSnapshots.LOCAL, target)
            // The in-memory paths, such as active import, still refuse it.
            assertNull(StoppedPieceComparison.review(receiver, expected.key.identity))
            assertNotNull(StoppedPieceComparison.recovery(receiver, expected.key.identity))
            assertNotNull(LocalStoppedSwarmReview.job(target))
            assertNotNull(LocalStoppedSwarmReview.source(engine, seed.infoHash))
            assertNull(LocalStoppedSwarmReview.metadataSuggestions(engine, expected.copy(started = true)) { true })
            val hints = requireNotNull(LocalStoppedSwarmReview.metadataSuggestions(engine, expected) { true })
            assertEquals(16384, hints.single().additional)
            assertTrue(hints.single().related)
            assertTrue(hints.single().source.matches(seed))
            fun find(hash: String) = LocalStoppedSwarmReview.metadataSuggestions(engine, expected, sourceHash = hash) { true }
            assertEquals(16384, requireNotNull(find(seed.infoHash)).single().additional)
            assertNull(find(target.infoHash))
            assertNull(find("f".repeat(40)))
            assertNull(find("1234"))
            assertTrue(engine.list().all { it.stopped })
            assertArrayEquals(bytes, file.readBytes())
            assertEquals(LocalCommandOutcome.VERIFIED, engine.resume(target.infoHash).outcome)
            assertNull(LocalStoppedSwarmReview.metadataSuggestions(engine, expected) { true })
            val running = UnifiedTransferObservations.fromLocal(EnvironmentSnapshots.LOCAL,
                requireNotNull(engine.status(target.infoHash)))
            val active = requireNotNull(LocalStoppedSwarmReview.metadataSuggestions(engine, running) { true })
            assertEquals(16384, active.single().additional)
            val specific = LocalStoppedSwarmReview.metadataSuggestions(engine, running, sourceHash = seed.infoHash) { true }
            assertEquals(active.single().source, requireNotNull(specific).single().source)
            assertArrayEquals(bytes, file.readBytes())
        }
    }

    @Test fun searchesOnlyTheSelectedMissingMemberAtItsNativeOffset() {
        DesktopLibtorrent.ensureLoaded()
        val source = temp.newFolder("seed")
        val root = temp.newFolder("destination")
        val folder = File(root, "set").apply { check(mkdir()) }
        val bytes = kotlin.random.Random(71).nextBytes(16384)
        val seed = File(source, "seed.bin").apply { writeBytes(bytes) }
        val files = (0..2).map { i -> File(folder, "$i.bin").apply { writeBytes(bytes) } }
        fun definition(path: File) = TorrentBuilder().path(path).pieceSize(16384)
            .flags(TorrentBuilder.V1_ONLY).generate().entry().bencode()
        val receiver = definition(folder)
        val middle = requireNotNull(AddFileChoices.declared(receiver))[1]
        val missing = File(root, middle.path)
        missing.writeBytes(ByteArray(16384))
        LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0",
            stateDirectory = temp.newFolder("state"))).use { engine ->
            engine.start()
            fun register(torrent: ByteArray, place: File): LocalTransferStatus {
                val added = engine.addStoppedChecked(torrent, place) as LocalAddResult.AddedStopped
                return requireNotNull(engine.recheckRegistration(added.status).status)
            }
            val donor = register(definition(seed), source)
            val wideRoot = temp.newFolder("wide")
            val wideFile = File(wideRoot, "wide.bin").apply { writeBytes(bytes + bytes) }
            val wide = register(TorrentBuilder().path(wideFile).pieceSize(32768)
                .flags(TorrentBuilder.V1_ONLY).generate().entry().bencode(), wideRoot)
            val target = register(receiver, root)
            val observed = UnifiedTransferObservations.fromLocal(EnvironmentSnapshots.LOCAL, target)
            val member = requireNotNull(LocalStoppedSwarmReview.metadataChoices(engine, observed) { true }).single()
            assertEquals(middle.index, member.index)
            assertEquals(0L, member.doneBytes)
            assertNull(LocalStoppedSwarmReview.metadataChoices(engine, observed.copy(localRegistration = "old")) { true })
            assertNull(LocalStoppedSwarmReview.metadataSuggestions(engine, observed, member.copy(index = 0)) { true })
            assertNull(LocalStoppedSwarmReview.metadataSuggestions(engine, observed, member) { false })
            val hint = requireNotNull(LocalStoppedSwarmReview.metadataSuggestions(engine, observed, member) { true }).single()
            val manual = requireNotNull(LocalStoppedSwarmReview.metadataSuggestions(engine, observed, member,
                sourceHash = wide.infoHash, includeUnmatched = true) { true }).single()
            assertEquals(wide.nativeReviewToken, manual.source.token)
            assertEquals(0, manual.bytes)
            assertTrue(manual.summary().contains("metadata alone"))
            assertTrue(requireNotNull(LocalStoppedSwarmReview.metadataSuggestions(engine, observed, member,
                sourceHash = wide.infoHash) { true }).isEmpty())
            assertEquals(hint.source, requireNotNull(LocalStoppedSwarmReview.metadataSuggestions(engine, observed,
                member, includeUnmatched = true) { true }).single().source)
            assertEquals(donor.nativeReviewToken, hint.source.token)
            assertEquals(16384, hint.additional)
            val job = requireNotNull(LocalStoppedSwarmReview.job(target))
            assertNull(LocalStoppedSwarmReview.suggestions(engine, job) { true })
            for (file in files) assertArrayEquals(if (file == missing) ByteArray(16384) else bytes, file.readBytes())
            assertTrue(engine.list().all { it.stopped })
        }
    }

    @Test fun aLargeDonorMemberCanSupplyASmallTarget() {
        DesktopLibtorrent.ensureLoaded()
        val source = temp.newFolder("seed")
        val folder = File(source, "set").apply { check(mkdir()) }
        val targetRoot = temp.newFolder("partial")
        val bytes = kotlin.random.Random(43).nextBytes(StoppedPieceComparison.LIMIT + 16384)
        File(folder, "a.bin").writeBytes(ByteArray(16384))
        File(folder, "b.bin").writeBytes(bytes)
        val file = File(targetRoot, "wanted.bin").apply { writeBytes(bytes.copyOf(32768)) }
        fun definition(path: File) = TorrentBuilder().path(path).pieceSize(16384)
            .flags(TorrentBuilder.V1_ONLY).generate().entry().bencode()
        val donor = definition(folder)
        val receiver = definition(file)
        val partial = bytes.copyOf(32768).apply { fill(0, 0, 16384) }
        file.writeBytes(partial)
        LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0",
            stateDirectory = temp.newFolder("state"))).use { engine ->
            engine.start()
            fun register(torrent: ByteArray, root: File): LocalTransferStatus {
                val added = engine.addStoppedChecked(torrent, root) as LocalAddResult.AddedStopped
                return requireNotNull(engine.recheckRegistration(added.status).status)
            }
            val seed = register(donor, source)
            val target = register(receiver, targetRoot)
            val observation = UnifiedTransferObservations.fromLocal(EnvironmentSnapshots.LOCAL, target)
            val hint = requireNotNull(LocalStoppedSwarmReview.metadataSuggestions(engine, observation) { true }).single()
            assertEquals("set/b.bin", hint.source.member?.path)
            assertEquals(16384, hint.additional)
            assertTrue(hint.source.matches(seed))
            val roster = requireNotNull(engine.readVerifiedFileInventory(seed.infoHash)).files
            val eligible = requireNotNull(StoppedPieceComparison.donors(donor, hint.source.key.identity, roster))
            assertEquals(setOf("set/a.bin", "set/b.bin"), eligible.keys.map { it.path }.toSet())
            val job = requireNotNull(LocalStoppedSwarmReview.job(target))
            val usable = requireNotNull(LocalStoppedSwarmReview.suggestions(engine, job) { true }).single()
            assertEquals("set/b.bin", usable.source.member?.path)
            assertEquals(16384, usable.additional)
            assertTrue(engine.list().all { it.stopped })
            assertArrayEquals(partial, file.readBytes())
        }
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
            assertEquals(listOf(32768L, 16384L), hints.map { it.bytes })
            assertEquals(listOf(32768L, 0L), hints.map { it.additional })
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
            assertNull(LocalStoppedSwarmReview.metadataSuggestions(engine, expected.copy(localRegistration = "old")) { true })
            assertNull(LocalStoppedSwarmReview.metadataSuggestions(engine, expected.copy(reportedSaveFolder = "/other")) { true })
            val runningHints = requireNotNull(LocalStoppedSwarmReview.metadataSuggestions(engine, expected) { true })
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
