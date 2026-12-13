package io.github.gamesbyian.chunks

import androidx.test.platform.app.InstrumentationRegistry
import io.github.gamesbyian.chunks.engine.LocalAddResult
import io.github.gamesbyian.chunks.engine.LocalArchivePiecePlan
import io.github.gamesbyian.chunks.engine.LocalEngineConfig
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalTransferFile
import io.github.gamesbyian.chunks.engine.LocalTransferState
import io.github.gamesbyian.chunks.media.inspection.FileMediaByteSource
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import java.io.File
import kotlin.random.Random
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.libtorrent4j.TorrentBuilder

class LocalFullArchivePiecesInstrumentedTest {
    @get:Rule val temp = TemporaryFolder(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir)

    @Test fun pureV2MemberAfterPaddingRequiresEveryPiece() = exercise(true)
    @Test fun hybridChecksMerkleAndPaddedV1BeforeAcceptingTheGroup() = exercise(false)

    private fun exercise(pure: Boolean) {
        val root = temp.newFolder("payload")
        val folder = File(root, "set").apply { check(mkdir()) }
        val data = Random(811).nextBytes(694_123)
        File(folder, "a.txt").writeText("other")
        val target = File(folder, "b.rar").apply { writeBytes(data) }
        File(folder, "c.bin").writeText("last")
        val torrent = TorrentBuilder().path(folder).pieceSize(262_144)
            .apply { if (pure) flags(TorrentBuilder.V2_ONLY) }.generate().entry().bencode()
        val owner = TorrentMetainfoReader.inspectV2(torrent).identity
        val key = owner.legacyLocator()
        val config = LocalEngineConfig(listenInterfaces = "127.0.0.1:0", stateDirectory = temp.newFolder())
        LocalTorrentEngine(config).use { engine ->
            engine.start()
            val added = engine.addStoppedChecked(torrent, root, owner) as LocalAddResult.AddedStopped
            engine.setVerifiedStarted(owner, added.status.nativeReviewToken, true)
            val deadline = System.nanoTime() + 30_000_000_000L
            while (engine.status(key)?.state != LocalTransferState.SEEDING) {
                if (System.nanoTime() >= deadline) fail("No verified seed")
                Thread.sleep(100)
            }
            val inventory = requireNotNull(engine.readVerifiedFileInventory(key))
            val status = inventory.status
            val selected = inventory.files.filter { it.path.endsWith(".rar") }
            assertTrue(selected.single().index > 1)
            fun read(token: String = status.nativeReviewToken) =
                engine.readArchivePiecePlan(key, token, status.savePath, selected)
            assertNull(read("old"))
            val plan = requireNotNull(read())
            assertTrue(plan.sameLayout(read()))
            assertEquals(owner, plan.definition?.identity)
            assertEquals(listOf(1, 2, 3), plan.pieces.map { it.index })
            val definition = requireNotNull(plan.definition)
            assertNull(LocalArchivePiecePlan.fromDefinition(selected, inventory.files, definition,
                LocalArchivePiecePlan.CaptureBudget.MEMORY) { it != 2 })
            fun open(file: LocalTransferFile): FileMediaByteSource {
                assertEquals(selected.single().index, file.index)
                return FileMediaByteSource(target)
            }
            assertNull(LocalArchiveByteSnapshot.capture(plan, ::open) { true })
            val review = requireNotNull(LocalArchiveInventory.review(engine, key))
            val group = review.candidates.single()
            assertNull(LocalArchiveInventory.captureExactBytes(engine, review.copy(full = null), group))
            val complete = requireNotNull(LocalArchiveInventory.captureExactBytes(engine, review, group))
            assertArrayEquals(data, complete.sources().single().read(0, data.size))
            val snapshot = requireNotNull(LocalArchiveByteSnapshot.capture(plan, ::open) { false })
            assertArrayEquals(data, snapshot.sources().single().read(0, data.size))
            target.writeBytes(data.copyOf().apply { this[lastIndex]++ })
            assertNull(LocalArchiveByteSnapshot.capture(plan, ::open) { false })
        }
    }
}
