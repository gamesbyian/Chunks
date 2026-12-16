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

    @Test fun interruptedSwitchUsesExactStoppedBytesEvenBesideAnUnreadableLog() {
        DesktopLibtorrent.ensureLoaded()
        val root = temp.newFolder("root").canonicalFile
        val id = LocalStoppedReconstruction.newId()
        val folder = LocalStoppedReconstruction.destination(root, id).apply { check(mkdir()) }
        val payload = kotlin.random.Random(72).nextBytes(65536)
        val file = File(folder, "example.bin").apply { writeBytes(payload) }
        val definition = TorrentBuilder().path(file).pieceSize(16384).generate().entry().bencode()
        val owner = TorrentMetainfoReader.inspectV2(definition).identity
        val logs = File(root, "stopped-merge-receipts").apply { check(mkdir()) }
        val sha = java.security.MessageDigest.getInstance("SHA-256").digest(payload).toHexString()
        val source = io.github.gamesbyian.chunks.model.TorrentIdentity(null, "a".repeat(64))
        val receipt = "V1 ${source.encode()} ${owner.encode()} 32768 65536 $sha\nSWITCH\n"
        val valid = File(logs, "$id.log").apply { writeText(receipt) }
        val torn = File(logs, "${LocalStoppedReconstruction.newId()}.log").apply { writeText("incomplete") }
        LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0",
            stateDirectory = temp.newFolder("state"))).use { engine ->
            engine.start()
            val added = engine.addStoppedChecked(definition, folder, owner) as LocalAddResult.AddedStopped
            assertEquals(LocalCommandOutcome.VERIFIED, engine.recheckRegistration(added.status).outcome)
            val token = added.status.nativeReviewToken
            fun history(place: String = folder.path) = LocalStoppedReconstruction.history(root, engine, owner, token, place)
            assertThrows(IllegalArgumentException::class.java) { history("/moved") }
            val result = history()
            assertEquals(2, result.size)
            assertTrue(result.first().contains("independently verifies"))
            assertTrue(result.last().contains("across all transfers: 1"))
            file.writeBytes(ByteArray(payload.size))
            assertTrue(history().first().contains("unconfirmed"))
            assertArrayEquals(ByteArray(payload.size), file.readBytes())
            assertEquals(receipt, valid.readText())
            assertEquals("incomplete", torn.readText())
            assertTrue(requireNotNull(engine.exactStatus(owner)).stopped)
        }
    }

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
