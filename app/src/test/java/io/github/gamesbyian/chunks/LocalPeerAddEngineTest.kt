package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import io.github.gamesbyian.chunks.engine.DesktopLibtorrent
import io.github.gamesbyian.chunks.engine.LocalAddResult
import io.github.gamesbyian.chunks.engine.LocalEngineConfig
import io.github.gamesbyian.chunks.engine.LocalFolderOwner
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** F04.11: two real engines with no tracker, DHT or discovery meet only through the exact address the person typed. */
class LocalPeerAddEngineTest {
    @get:Rule val temp = TemporaryFolder()
    private val engines = ArrayList<LocalTorrentEngine>()
    @Before fun native() = DesktopLibtorrent.ensureLoaded()
    @After fun stop() { engines.forEach { runCatching { it.close() } } }

    private fun engine(address: String) = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "$address:0",
        allowMultipleConnectionsPerIp = true)).also { it.start(); engines += it }

    private fun torrent(private: Boolean) = ByteArray(256 * 1024) { (it * 31).toByte() }.let { bytes ->
        TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request("peer-$private.bin",
            listOf(TorrentMetainfoBuilder.Entry(listOf("peer-$private.bin"), bytes.size.toLong()) { bytes.inputStream() }),
            pieceLength = 16 * 1024, private = private)).torrent
    }

    private fun start(engine: LocalTorrentEngine, torrent: ByteArray, folder: File): LocalFolderOwner {
        val hash = (engine.addStopped(torrent, folder) as LocalAddResult.AddedStopped).status.infoHash
        engine.resume(hash)
        val row = requireNotNull(engine.status(hash))
        return LocalFolderOwner(requireNotNull(engine.readVerifiedInfohashes(hash)).identity,
            requireNotNull(row.nativeReviewToken), requireNotNull(row.savePath))
    }

    @Test fun onlyTheExactReviewedPublicTransferIsConnected(): Unit = runBlocking {
        val here = engine("127.0.0.1")
        val there = engine("127.0.0.2")
        val public = torrent(private = false)
        val owner = start(here, public, temp.newFolder("here"))
        start(there, public, temp.newFolder("there"))
        val said = addLocalPeer(here, owner, "127.0.0.2", there.listenPort(), 500)
        assertEquals("Chunks is connected to 127.0.0.2 for this transfer.", said)
        assertTrue(addLocalPeer(here, owner, "127.0.0.2", there.listenPort(), 1).startsWith("Chunks is already connected"))
        assertNull("another registration", here.addReviewedPeer(owner.copy(token = "stale"), "127.0.0.2", there.listenPort()))
        val hidden = start(here, torrent(private = true), temp.newFolder("private"))
        assertTrue(addLocalPeer(here, hidden, "127.0.0.2", there.listenPort(), 1).startsWith("This torrent is private"))
        assertTrue(addLocalPeer(here, owner, "127.0.0.3", 9, 20).contains("has not connected"))
    }
}
