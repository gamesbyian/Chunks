package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.engine.*
import io.github.gamesbyian.chunks.model.TorrentIdentity
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import java.io.File
import java.net.InetSocketAddress
import java.net.URLEncoder
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.libtorrent4j.TorrentBuilder
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

/** O153: an ordinary magnet's files can be reviewed before the one Add, through the real engine and a loopback seed. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35], shadows = [ResumeHostOsShadow::class])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class LocalV1MagnetReviewTest {
    @get:Rule val temp = TemporaryFolder()

    private fun seeded(name: String, v1: Boolean, block: (bytes: ByteArray, identity: TorrentIdentity, peer: List<InetSocketAddress>) -> Unit) {
        val root = File(temp.newFolder("$name-seed"), "Show").apply { mkdir() }
        for (i in 1..3) File(root, "Show.S01E0$i.mkv").writeBytes(ByteArray(40_000) { (i * it).toByte() })
        val bytes = TorrentBuilder().path(root).pieceSize(16_384).apply { if (v1) flags(TorrentBuilder.V1_ONLY) }.generate().entry().bencode()
        val identity = TorrentMetainfoReader.reviewLocalFile(bytes).identity
        LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0", allowMultipleConnectionsPerIp = true,
            stateDirectory = temp.newFolder("$name-seed-state"))).use { seed ->
            seed.start()
            val row = add(seed, bytes, requireNotNull(root.parentFile), identity)
            check(seed.recheckRegistration(row).status?.progressPpm == 1_000_000)
            assertEquals(LocalCommandOutcome.VERIFIED, seed.resume(row.infoHash).outcome)
            block(bytes, identity, listOf(InetSocketAddress("127.0.0.1", seed.listenPort())))
        }
    }

    private fun add(engine: LocalTorrentEngine, bytes: ByteArray, place: File, identity: TorrentIdentity) =
        ((if (identity.v2 == null) engine.addStoppedChecked(bytes, place) else engine.addStoppedChecked(bytes, place, identity))
            as LocalAddResult.AddedStopped).status

    private fun client(name: String) = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0",
        allowMultipleConnectionsPerIp = true, stateDirectory = temp.newFolder("$name-client-state"))).apply { start() }

    @Test fun anOrdinaryMagnetShowsItsFilesWithoutAddingAnythingThenIsAddedOnce() {
        DesktopLibtorrent.ensureLoaded()
        for (v1 in listOf(false, true)) seeded("files-$v1", v1) { _, identity, peer ->
            client("files-$v1").use { client ->
                val scratch = temp.newFolder("files-$v1-scratch")
                val tracker = "http://127.0.0.1:1/announce?key=PRIVATE"
                val magnet = "magnet:?xt=urn:btih:${identity.v1}&dn=Ignored&tr=" + URLEncoder.encode(tracker, "UTF-8") + "&so=0"
                val request = requireNotNull(LocalPeerDefinition.forLocalDraft(magnet))
                assertTrue(request.v1Only)
                assertFalse(request.toString().contains("PRIVATE"))
                val bytes = requireNotNull(client.reviewPeerDefinition(request, scratch, peer) { true }) { "v1=$v1" }
                assertTrue("nothing was added", client.list().isEmpty())
                assertTrue("no scratch files remain", scratch.list().isNullOrEmpty())
                val draft = requireNotNull(request.prepareDraft(bytes))
                assertEquals(identity, draft.preview.identity)
                assertEquals("Show", draft.preview.name)
                assertEquals(3, draft.preview.files.count { !it.padding })
                assertEquals(1, draft.preview.trackerCount)
                assertEquals("only the magnet's chosen file starts wanted", 2, requireNotNull(draft.proposedFiles).skipped.size)
                assertTrue(add(client, bytes, temp.newFolder("files-$v1-place"), identity).stopped)
                assertNull("a job already on this device is not looked up again",
                    client.reviewPeerDefinition(request, scratch, peer) { true })
            }
        }
    }

    @Test fun onlyTheExactPublicTorrentIsAccepted() {
        DesktopLibtorrent.ensureLoaded()
        seeded("exact", true) { bytes, identity, peer ->
            val other = requireNotNull(LocalPeerDefinition.forLocalDraft("magnet:?xt=urn:btih:" + "0".repeat(40)))
            assertNull(other.matchDocument(bytes))
            assertNull(other.prepareDraft(bytes))
            val request = requireNotNull(LocalPeerDefinition.forLocalDraft("magnet:?xt=urn:btih:${identity.v1}"))
            assertEquals("the document's own trackers are not taken", 0,
                TorrentMetainfoReader.preview(requireNotNull(request.matchDocument(
                    "d8:announce23:http://tracker.example/".toByteArray() + bytes.copyOfRange(bytes.decodeToString(
                        throwOnInvalidSequence = false).indexOf("4:info"), bytes.size)))).trackerCount)
            client("exact").use { client ->
                val scratch = temp.newFolder("exact-scratch")
                assertNull("cancelled", client.reviewPeerDefinition(request, scratch, peer) { false })
                assertNull("piece layers belong to v2", client.reviewPeerDefinition(request, scratch, peer, listOf(PieceBytes.Memory(ByteArray(9)))) { true })
                assertTrue(client.list().isEmpty())
            }
        }
        // Everywhere else an ordinary magnet keeps its existing direct route.
        val plain = "magnet:?xt=urn:btih:" + "a".repeat(40)
        assertNull(LocalPeerDefinition.parse(plain))
        assertNull(LocalPeerDefinition.forLocalReview(plain))
        assertEquals("peer hints are never dropped", 1, LocalPeerDefinition.forLocalDraft("$plain&x.pe=192.0.2.1:6881")?.namedPeers?.size)
    }
}
