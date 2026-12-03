package io.github.gamesbyian.chunks.engine

import io.github.gamesbyian.chunks.model.MetainfoReview
import io.github.gamesbyian.chunks.model.metainfoReviewLines
import java.io.File
import kotlin.random.Random
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.libtorrent4j.TorrentBuilder

/**
 * F08.13 against real libtorrent: the review of a private transfer's definition, read back from the engine, names
 * its tracker hosts and private flag but never a tracker path, query or passkey. The transfer stays stopped, so no
 * tracker is ever contacted.
 */
class LocalMetainfoReviewTest {
    @get:Rule val temp = TemporaryFolder()
    private val engines = ArrayList<LocalTorrentEngine>()

    @Before fun native() = DesktopLibtorrent.ensureLoaded()
    @After fun stop() { engines.forEach { it.close() } }

    private val passkey = "a1b2c3d4e5f60718293a4b5c6d7e8f90"

    private fun privateTorrent(): Pair<ByteArray, File> {
        val root = File(temp.newFolder("seed"), "payload").apply { mkdirs() }
        File(root, "a.bin").writeBytes(ByteArray(300 * 1024).also { Random(41).nextBytes(it) })
        File(root, "b.bin").writeBytes(ByteArray(100 * 1024).also { Random(42).nextBytes(it) })
        val bytes = TorrentBuilder().path(root).pieceSize(64 * 1024).flags(TorrentBuilder.V1_ONLY)
            .addTracker("https://tracker.example.org/$passkey/announce", 0)
            .addTracker("udp://backup.example.net:6969/announce?passkey=$passkey", 1)
            .setPrivate(true).generate().entry().bencode()
        return bytes to requireNotNull(root.parentFile)
    }

    @Test fun thePrivateDefinitionShowsHostsAndPrivacyButNeverThePasskey() {
        val (torrent, save) = privateTorrent()
        val engine = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0")).also { it.start(); engines += it }
        val hash = (engine.addStopped(torrent, save) as LocalAddResult.AddedStopped).status.infoHash
        val review = MetainfoReview.of(engine.exportTorrentFile(hash), hash)
        assertTrue(review is MetainfoReview.Reviewed)
        val p = (review as MetainfoReview.Reviewed).preview
        assertTrue(p.isPrivate)
        assertEquals(2, p.fileCount)
        assertEquals(400L * 1024, p.sizeBytes)
        val lines = metainfoReviewLines(review)
        val all = lines.joinToString("\n")
        assertFalse("no passkey in any line", all.contains(passkey, ignoreCase = true))
        assertFalse("no tracker path", all.contains("/announce"))
        assertFalse("no scheme or port", all.contains("udp://") || all.contains("https://") || all.contains("6969"))
        assertTrue(lines.contains("Trackers: 2 addresses on 2 hosts: tracker.example.org, backup.example.net."))
        assertTrue(lines.any { it.startsWith("Private: yes.") })
        assertTrue(lines.contains("Info hash (v1): $hash"))
        assertTrue(lines.contains("Piece size 64.0 KiB, 7 pieces."))
        assertEquals("This review shared, saved and changed nothing.", lines.last())
        assertTrue("still stopped: nothing was started or announced", requireNotNull(engine.status(hash)).stopped)
        assertEquals(MetainfoReview.NotAvailable, MetainfoReview.of(engine.exportTorrentFile("00".repeat(20)), "00".repeat(20)))
        println("CHUNKS_METAINFO_REVIEW: private=${p.isPrivate} hosts=${p.trackerHosts.size} passkey_shown=false")
    }

    @Test fun anotherTransfersDefinitionIsNeverShownAsThisOne() {
        val (torrent, _) = privateTorrent()
        assertEquals(MetainfoReview.IdentityMismatch, MetainfoReview.of(torrent, "ff".repeat(20)))
        assertEquals(MetainfoReview.Unsupported, MetainfoReview.of("not bencode".toByteArray(), "ff".repeat(20)))
        assertEquals(listOf("No complete .torrent definition is held for this transfer yet. " +
            "A magnet shows one once its metadata arrives."), metainfoReviewLines(MetainfoReview.of(null, "ff".repeat(20))))
    }

    @Test fun aPublicTrackerlessDefinitionSaysSo() {
        val root = File(temp.newFolder("pub"), "one.bin").apply { writeBytes(ByteArray(20_000).also { Random(5).nextBytes(it) }) }
        val bytes = TorrentBuilder().path(root).pieceSize(16 * 1024).flags(TorrentBuilder.V1_ONLY).generate().entry().bencode()
        val hash = io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.preview(bytes).infoHashV1
        val lines = metainfoReviewLines(MetainfoReview.of(bytes, hash))
        assertTrue(lines.contains("Trackers: none in the definition."))
        assertTrue(lines.any { it.startsWith("Private: no.") })
        assertTrue(lines.contains("1 file, ${io.github.gamesbyian.chunks.model.Units.bytes(20_000)} in total."))
        assertTrue(lines.contains("Piece size 16.0 KiB, 2 pieces."))
    }
}
