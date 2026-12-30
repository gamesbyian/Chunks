package io.github.gamesbyian.chunks.engine

import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import java.io.File
import java.net.InetSocketAddress
import kotlin.random.Random
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * F03.14 with real libtorrent: three files whose pieces cross both boundaries, the middle one skipped. A real seeder
 * serves the two selected files; libtorrent verifies their boundary pieces whole, so the skipped file shows progress,
 * and the read names exactly which files share which pieces. Reading changes no priority.
 */
class LocalSharedPiecesEngineTest {
    @get:Rule val temp = TemporaryFolder()
    private val engines = ArrayList<LocalTorrentEngine>()

    @Before fun native() = DesktopLibtorrent.ensureLoaded()
    @After fun stop() { engines.forEach { runCatching { it.close() } } }

    private fun engine(address: String) = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "$address:0",
        allowMultipleConnectionsPerIp = true, minReconnectSeconds = 1)).also { it.start(); engines += it }

    private fun wait(timeoutMs: Long, condition: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) { if (condition()) return; Thread.sleep(100) }
        throw AssertionError("Timed out")
    }

    @Test fun aSkippedMiddleFileSharesItsEdgePiecesWithBothSelectedNeighbours() {
        val payload = linkedMapOf("a.bin" to Random(1).nextBytes(100 * 1024 + 7), "b.bin" to Random(2).nextBytes(50 * 1024 + 3),
            "c.bin" to Random(3).nextBytes(80 * 1024 + 11))
        val src = temp.newFolder("src")
        payload.forEach { (n, b) -> File(src, "Set/$n").apply { parentFile!!.mkdirs() }.writeBytes(b) }
        val torrent = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request("Set",
            payload.map { (n, b) -> TorrentMetainfoBuilder.Entry(listOf(n), b.size.toLong()) { b.inputStream() } },
            pieceLength = 16 * 1024)).torrent
        val seeder = engine("127.0.0.2")
        val seedHash = (seeder.addStopped(torrent, src) as LocalAddResult.AddedStopped).status.infoHash
        seeder.resume(seedHash)
        wait(30_000) { seeder.status(seedHash)?.state == LocalTransferState.SEEDING }

        val device = engine("127.0.0.1")
        val place = temp.newFolder("dl")
        val hash = (device.addStopped(torrent, place, listOf(InetSocketAddress("127.0.0.2", seeder.listenPort())))
            as LocalAddResult.AddedStopped).status.infoHash
        val files = requireNotNull(device.files(hash))
        fun index(name: String) = files.single { it.path.endsWith(name) }.index
        val (a, b, c) = listOf(index("a.bin"), index("b.bin"), index("c.bin"))
        val before = requireNotNull(device.readSharedPieces(hash))
        assertTrue("nothing downloaded yet: a.bin misses its own pieces too", before.values.all { it.waitingOnShared == 0 })
        assertEquals(LocalCommandOutcome.VERIFIED, device.setFileWanted(hash, files.single { it.index == b }, false))
        val priorities = requireNotNull(device.piecePriorityValues(hash))
        device.resume(hash)
        wait(60_000) {
            val f = device.files(hash) ?: return@wait false
            f.single { it.index == a }.let { it.doneBytes == it.sizeBytes } && f.single { it.index == c }.let { it.doneBytes == it.sizeBytes }
        }

        val notes = requireNotNull(device.readSharedPieces(hash))
        assertEquals("both of b.bin's edge pieces also hold selected bytes", 2, notes.getValue(b).withSelected)
        assertEquals(listOf(b), notes.getValue(a).skippedNeighbours.toList())
        assertEquals(listOf(b), notes.getValue(c).skippedNeighbours.toList())
        assertTrue(notes.values.all { it.waitingOnShared == 0 })
        val skippedDone = requireNotNull(device.files(hash)).single { it.index == b }.doneBytes
        assertTrue("the skipped file shows the shared bytes as progress: $skippedDone", skippedDone in 1 until payload.getValue("b.bin").size)
        assertEquals("reading changed no priority", priorities, device.piecePriorityValues(hash))
        assertArrayEquals(payload.getValue("a.bin"), File(place, "Set/a.bin").readBytes())
        assertArrayEquals(payload.getValue("c.bin"), File(place, "Set/c.bin").readBytes())
        println("CHUNKS_LOCAL_SHARED_PIECES: skipped_shares=${notes.getValue(b).withSelected} skipped_progress=$skippedDone " +
            "neighbours_named=true priorities_unchanged=true")
    }
}
