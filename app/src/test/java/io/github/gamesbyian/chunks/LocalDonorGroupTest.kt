package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.engine.*
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.UnifiedTransferObservations
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.libtorrent4j.TorrentBuilder
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35], shadows = [ResumeHostOsShadow::class])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class LocalDonorGroupTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun combinedCheckRejectsStaleOrCorruptSourcesAndKeepsOriginals() {
        DesktopLibtorrent.ensureLoaded()
        val bytes = kotlin.random.Random(88).nextBytes(65536)
        val engine = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0",
            stateDirectory = temp.newFolder("state")))
        engine.use {
            engine.start()
            fun register(name: String, start: Int, end: Int, kind: Int): Pair<LocalTransferStatus, File> {
                val root = temp.newFolder(name)
                val file = File(root, "$name.bin").apply { writeBytes(bytes) }
                val definition = TorrentBuilder().path(file).pieceSize(16384).apply {
                    if (kind == 1) flags(TorrentBuilder.V1_ONLY)
                    if (kind == 2) flags(TorrentBuilder.V2_ONLY)
                }.generate().entry().bencode()
                val payload = ByteArray(bytes.size)
                bytes.copyInto(payload, start, start, end)
                file.writeBytes(payload)
                val result = if (kind == 1) engine.addStoppedChecked(definition, root)
                    else engine.addStoppedChecked(definition, root, TorrentMetainfoReader.inspectV2(definition).identity)
                val row = (result as LocalAddResult.AddedStopped).status
                assertEquals(LocalCommandOutcome.VERIFIED, engine.recheckRegistration(row).outcome)
                return requireNotNull(engine.status(row.infoHash)) to file
            }
            val (left, a) = register("left", 0, 32768, 1)
            val (right, b) = register("right", 16384, 49152, 2)
            val (target, c) = register("target", 49152, 65536, 3)
            val originals = listOf(a, b, c).map { file -> file.readBytes() }
            val expected = UnifiedTransferObservations.fromLocal(EnvironmentSnapshots.LOCAL, target)
            val first = requireNotNull(LocalStoppedSwarmReview.job(left))
            val second = requireNotNull(LocalStoppedSwarmReview.job(right))
            fun checkGroup(vararg sources: LocalStoppedSwarmReview.Job) =
                LocalStoppedSwarmReview.metadataSuggestions(engine, expected, verify = sources.toList()) { true }
            assertNull(checkGroup(first, first))
            assertNull(checkGroup(first, second.copy(token = "old")))
            val combined = requireNotNull(checkGroup(first, second))
            assertEquals(listOf(32768, 32768), combined.map { it.bytes })
            assertEquals(49152, combined.sumOf { it.additional })
            listOf(a, b, c).forEachIndexed { i, file -> assertArrayEquals(originals[i], file.readBytes()) }
            b.writeBytes(ByteArray(bytes.size))
            assertNull(checkGroup(first, second))
            assertArrayEquals(originals.last(), c.readBytes())
            assertTrue(engine.list().all { row -> row.stopped })
        }
    }
}
