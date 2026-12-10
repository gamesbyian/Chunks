package io.github.gamesbyian.chunks.engine

import io.github.gamesbyian.chunks.model.MetainfoReview
import io.github.gamesbyian.chunks.model.TorrentIdentityHandoff
import java.io.File
import java.net.InetSocketAddress
import kotlin.random.Random
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.libtorrent4j.TorrentBuilder

/**
 * TRANSFER-SHARING phase 1 against real libtorrent: the Details magnet, built from the reviewed
 * definition of a seeding Local transfer, carries no tracker, and a second independent engine
 * that adds it resolves the exact metadata and downloads verified identical bytes from the peer.
 */
class LocalShareMagnetEngineTest {
    @get:Rule val temp = TemporaryFolder()
    private val engines = ArrayList<LocalTorrentEngine>()

    @Before fun native() = DesktopLibtorrent.ensureLoaded()
    @After fun stop() { engines.forEach { it.close() } }

    private fun engine() = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0",
        allowMultipleConnectionsPerIp = true)).also { it.start(); engines += it }

    private fun wait(timeoutMs: Long, condition: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) { if (condition()) return; Thread.sleep(100) }
        throw AssertionError("Timed out")
    }

    @Test fun selectiveMagnetKeepsTheSparseSelectionThroughAStoppedMetadataReview() {
        verifySelectiveMagnetTransfer(temp.newFolder("selective-magnet"), ::engine, { condition ->
            wait(60_000, condition)
        }) { file, bytes ->
            wait(30_000) { file.isFile && file.readBytes().contentEquals(bytes) }
        }
    }

    @Test fun theSharedMagnetHasNoTrackerAndAnotherEngineFetchesTheExactTransferFromIt() {
        val root = File(temp.newFolder("seed"), "Share Film").apply { mkdirs() }
        val payload = ByteArray(300 * 1024).also { Random(5).nextBytes(it) }
        File(root, "film.bin").writeBytes(payload)
        val torrent = TorrentBuilder().path(root).pieceSize(16 * 1024).flags(TorrentBuilder.V1_ONLY)
            .addTracker("https://tracker.example.org/SECRET99/announce").generate().entry().bencode()

        val device = engine()
        val hash = (device.addStopped(torrent, root.parentFile) as LocalAddResult.AddedStopped).status.infoHash
        device.resume(hash)
        wait(30_000) { device.status(hash)?.state == LocalTransferState.SEEDING }

        // What Details offers: reviewed from the engine's own export, then the identity magnet.
        val review = MetainfoReview.of(device.exportTorrentFile(hash), hash) as MetainfoReview.Reviewed
        assertEquals(1, review.preview.trackerCount)
        val magnet = TorrentIdentityHandoff.prepare(review.preview.infoHashV1, review.preview.name)!!
        assertEquals("magnet:?xt=urn:btih:$hash&dn=Share%20Film", magnet)
        assertFalse("no tracker or passkey in the magnet", magnet.contains("tr=") || magnet.contains("SECRET99"))

        val peer = engine()
        val target = temp.newFolder("peer")
        assertTrue(peer.addMagnet(magnet, target, listOf(InetSocketAddress("127.0.0.1", device.listenPort())),
            autoStartAfterMetadata = true) is LocalAddResult.FetchingMetadata)
        wait(60_000) { peer.status(hash)?.let { it.metadataKnown && it.wantedBytes > 0 && it.doneBytes == it.wantedBytes } == true }
        assertEquals("the same exact transfer", hash, peer.status(hash)!!.infoHash)
        assertArrayEquals(payload, File(target, "Share Film/film.bin").readBytes())
        println("CHUNKS_SHARE_MAGNET: hash=$hash bytes=${payload.size} trackers_in_magnet=0")
    }
}
