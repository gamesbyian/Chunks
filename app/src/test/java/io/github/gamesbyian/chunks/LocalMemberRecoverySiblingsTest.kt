package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.engine.DesktopLibtorrent
import io.github.gamesbyian.chunks.engine.LocalAddResult
import io.github.gamesbyian.chunks.engine.LocalCommandOutcome
import io.github.gamesbyian.chunks.engine.LocalEngineConfig
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.engine.ResumeHostOsShadow
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.UnifiedTransferObservations
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import java.io.File
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.libtorrent4j.TorrentBuilder
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** O178: one stopped transfer with several unfinished files, recovered one at a time from different sources. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35], shadows = [ResumeHostOsShadow::class])
class LocalMemberRecoverySiblingsTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun v1() = recover(1)
    @Test fun pureV2() = recover(2)
    @Test fun hybrid() = recover(3)

    private fun recover(family: Int) {
        DesktopLibtorrent.ensureLoaded()
        val root = temp.newFolder("destination").canonicalFile
        val folder = File(root, "set").apply { check(mkdir()) }
        val logs = temp.newFolder("logs").canonicalFile
        fun bytes(seed: Int, pieces: Int) = kotlin.random.Random(seed).nextBytes(pieces * 16384)
        // Two unfinished files with sources, one unfinished without, one never started.
        val whole = mapOf("a.bin" to bytes(1, 3), "b.bin" to bytes(2, 4), "c.bin" to bytes(3, 3), "d.bin" to bytes(4, 2))
        whole.forEach { (name, data) -> File(folder, name).writeBytes(data) }
        fun definition(path: File) = TorrentBuilder().path(path).pieceSize(16384).apply {
            if (family == 1) flags(TorrentBuilder.V1_ONLY)
            if (family == 2) flags(TorrentBuilder.V2_ONLY)
        }.generate().entry().bencode()
        val target = definition(folder)
        val owner = TorrentMetainfoReader.reviewLocalFile(target).identity
        fun gap(name: String, piece: Int) = whole.getValue(name).copyOf().apply { fill(0, piece * 16384, (piece + 1) * 16384) }
        val partial = mapOf("a.bin" to gap("a.bin", 1), "b.bin" to gap("b.bin", 2), "c.bin" to ByteArray(3 * 16384).also { whole.getValue("c.bin").copyInto(it, 32768, 32768) })
        partial.forEach { (name, data) -> File(folder, name).writeBytes(data) }
        assertTrue(File(folder, "d.bin").delete())
        val seeds = listOf("a.bin", "b.bin").associateWith { name ->
            File(temp.newFolder("seed-$name").canonicalFile, "seed-$name").apply { writeBytes(whole.getValue(name)) }
        }
        val config = LocalEngineConfig(listenInterfaces = "127.0.0.1:0", stateDirectory = temp.newFolder("state"),
            fileRenameRoots = { listOf(root) })
        val mapped = linkedMapOf<String, String>()
        LocalTorrentEngine(config).use { engine ->
            engine.start()
            fun register(meta: ByteArray, place: File): LocalTransferStatus {
                val add = if (family == 1) engine.addStoppedChecked(meta, place)
                    else engine.addStoppedChecked(meta, place, TorrentMetainfoReader.inspectV2(meta).identity)
                val row = requireNotNull(engine.recheckRegistration((add as LocalAddResult.AddedStopped).status).status)
                assertEquals(LocalCommandOutcome.VERIFIED, engine.toggleReviewed(row).outcome)
                assertEquals(LocalCommandOutcome.VERIFIED, engine.pause(row.infoHash).outcome)
                return requireNotNull(engine.recheckRegistration(requireNotNull(engine.status(row.infoHash))).status)
            }
            seeds.values.forEach { register(definition(it), it.parentFile) }
            val hash = register(target, root).infoHash
            // The client can create an empty placeholder when it starts. Here the file is not there at all.
            File(folder, "d.bin").delete()
            // Valid bytes the client has not checked yet: the full recheck finds them, and that is not a failure.
            whole.getValue("c.bin").copyInto(partial.getValue("c.bin"), 16384, 16384, 32768)
            File(folder, "c.bin").writeBytes(partial.getValue("c.bin"))
            for ((step, name) in seeds.keys.withIndex()) {
                val row = UnifiedTransferObservations.fromLocal(EnvironmentSnapshots.LOCAL, requireNotNull(engine.status(hash)))
                val choices = requireNotNull(LocalStoppedSwarmReview.metadataChoices(engine, row) { true })
                assertEquals(whole.keys.drop(step).map { "set/$it" }.toSet(), choices.map { it.path }.toSet())
                val member = choices.single { it.path == "set/$name" }
                val job = requireNotNull(LocalStoppedSwarmReview.metadataSuggestions(engine, row, member) { true }).single().source
                fun check() = requireNotNull(LocalMemberRecovery.check(engine, row, member, listOf(job)) { true })
                val before = requireNotNull(engine.swarmSearchPieces(owner, requireNotNull(row.localRegistration), root.path))
                if (step == 0) {
                    // A file that appears, or an unfinished one that changes, after the review stops it unwritten.
                    val appeared = check()
                    File(folder, "d.bin").writeText("someone else's")
                    assertEquals(0L, LocalMemberRecovery.run(engine, appeared, logs) { false }.recovered)
                    assertFalse(appeared.folder.exists())
                    assertEquals("someone else's", File(folder, "d.bin").readText())
                    assertTrue(File(folder, "d.bin").delete())
                    val changed = check()
                    java.io.RandomAccessFile(File(folder, "c.bin"), "rw").use { it.setLength(it.length() + 1) }
                    assertEquals(0L, LocalMemberRecovery.run(engine, changed, logs) { false }.recovered)
                    assertFalse(changed.folder.exists())
                    File(folder, "c.bin").writeBytes(partial.getValue("c.bin"))
                }
                val plan = check()
                val result = LocalMemberRecovery.run(engine, plan, logs) { false }
                assertEquals(result.message, 16384L, result.recovered)
                assertTrue(result.message, "still incomplete" in result.message && "All files" !in result.message)
                mapped[name] = plan.relative
                assertArrayEquals(whole.getValue(name), File(root, plan.relative).readBytes())
                val live = requireNotNull(engine.status(hash))
                assertTrue(live.stopped && live.progressPpm < 1_000_000)
                val after = requireNotNull(engine.swarmSearchPieces(owner, live.nativeReviewToken, root.path))
                assertEquals("this file's piece, and the one found in c.bin", if (step == 0) 2 else 1, before.indices.count { before[it] != after[it] })
                assertTrue(before.indices.none { before[it] && !after[it] })
            }
            partial.forEach { (name, data) -> assertArrayEquals("original $name", data, File(folder, name).readBytes()) }
            assertFalse(File(folder, "d.bin").exists())
        }
        LocalTorrentEngine(config).use { cold ->
            cold.start()
            val row = requireNotNull(cold.status(owner.legacyLocator()))
            assertTrue(row.stopped)
            assertEquals(mapOf(mapped["a.bin"] to true, mapped["b.bin"] to true, "set/c.bin" to false, "set/d.bin" to false),
                cold.files(row.infoHash)?.associate { it.path to (it.doneBytes == it.sizeBytes) })
            val seen = UnifiedTransferObservations.fromLocal(EnvironmentSnapshots.LOCAL, row)
            assertEquals(2, LocalMemberRecovery.history(logs, cold, seen).count { "16384 recovered bytes" in it })
            // An interrupted record can still be settled while other files are unfinished.
            val log = File(logs, "member-recovery-receipts/${mapped.getValue("b.bin").substringBefore('/').removePrefix("merged-")}.log")
            log.writeText(log.readText().removeSuffix("VERIFIED\n"))
            val offers = mutableListOf<LocalMemberRecovery.Interrupted>()
            LocalMemberRecovery.history(logs, cold, seen) { offers += it }
            assertTrue(LocalMemberRecovery.checkpoint(logs, cold, seen, offers.single()) { true })
            assertEquals(1, LocalMemberRecovery.history(logs, cold, seen).count { "separate recheck" in it })
        }
    }
}
