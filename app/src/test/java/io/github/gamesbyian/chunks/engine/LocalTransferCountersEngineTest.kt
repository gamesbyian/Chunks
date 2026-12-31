package io.github.gamesbyian.chunks.engine
import io.github.gamesbyian.chunks.localTrafficRatio

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.Random
import java.util.concurrent.atomic.AtomicLong
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.libtorrent4j.TorrentBuilder

/**
 * O221 (NATIVE-ENGINE-CAPABILITIES): the per-transfer counters are the native engine's own and mean
 * what Details says. A hand-written BitTorrent peer serves random bytes for every requested block, so
 * hash-failed bytes are produced on purpose; an honest seed then completes the transfer, and payload,
 * overhead, failed and all-time counts are checked against the bytes actually exchanged.
 */
class LocalTransferCountersEngineTest {
    @get:Rule val temp = TemporaryFolder()
    private val engines = ArrayList<LocalTorrentEngine>()
    private val closers = ArrayList<AutoCloseable>()

    @Before fun native() = DesktopLibtorrent.ensureLoaded()
    @After fun stop() {
        engines.forEach { runCatching { it.close() } }
        closers.forEach { runCatching { it.close() } }
    }

    private fun engine() = LocalTorrentEngine(LocalEngineConfig(
        listenInterfaces = "127.0.0.1:0", allowMultipleConnectionsPerIp = true
    )).also { it.start(); engines += it }

    private fun waitFor(timeoutMs: Long = 60_000, what: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition()) {
            if (System.currentTimeMillis() > deadline) fail("Timed out waiting for $what")
            Thread.sleep(50)
        }
    }

    /**
     * A BitTorrent peer (BEP 3 wire protocol only, no extensions) that claims every piece and answers
     * each block request with random bytes. Returns its address and the block bytes it has sent.
     */
    private fun garbagePeer(pieces: Int): Pair<InetSocketAddress, AtomicLong> {
        val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        closers += server
        val sent = AtomicLong()
        Thread {
            // libtorrent first tries an encrypted (MSE) handshake and falls back to plaintext when the
            // peer drops it; this peer speaks plaintext only, so it drops any other opening.
            repeat(4) {
                try {
                    server.accept().use { socket ->
                        val input = DataInputStream(socket.getInputStream())
                        val output = DataOutputStream(socket.getOutputStream())
                        val handshake = ByteArray(68).also { input.readFully(it) }
                        if (handshake[0].toInt() != 19 ||
                            String(handshake, 1, 19, Charsets.ISO_8859_1) != "BitTorrent protocol") return@use
                        output.write(handshake, 0, 20) // pstrlen and "BitTorrent protocol"
                        output.write(ByteArray(8)) // no extensions
                        output.write(handshake, 28, 20) // the leecher's infohash
                        output.write(ByteArray(20).also { Random(9).nextBytes(it) }) // own peer id
                        val bitfield = ByteArray((pieces + 7) / 8)
                        for (piece in 0 until pieces)
                            bitfield[piece / 8] = (bitfield[piece / 8].toInt() or (0x80 ushr (piece % 8))).toByte()
                        output.writeInt(1 + bitfield.size); output.writeByte(5); output.write(bitfield)
                        output.writeInt(1); output.writeByte(1) // unchoke
                        output.flush()
                        val random = Random(11)
                        while (true) {
                            val length = input.readInt()
                            if (length == 0) continue
                            val id = input.readUnsignedByte()
                            val body = ByteArray(length - 1).also { input.readFully(it) }
                            if (id != 6) continue
                            val request = DataInputStream(body.inputStream())
                            val index = request.readInt(); val begin = request.readInt(); val size = request.readInt()
                            output.writeInt(9 + size); output.writeByte(7); output.writeInt(index); output.writeInt(begin)
                            output.write(ByteArray(size).also { random.nextBytes(it) })
                            output.flush()
                            sent.addAndGet(size.toLong())
                        }
                    }
                } catch (_: Exception) {
                    // A dropped opening, or the leecher disconnecting (and banning) this peer after a failed piece.
                }
                if (sent.get() > 0) return@Thread
            }
        }.apply { isDaemon = true; start() }
        return InetSocketAddress(InetAddress.getLoopbackAddress(), server.localPort) to sent
    }

    @Test fun handshakeOnlyTrafficProducesDisconnectEventsAndNoPayloadRate() = runBlocking {
        val seed = engine()
        val file = temp.newFile("sample.bin").apply { writeBytes(ByteArray(65536)) }
        val meta = TorrentBuilder().path(file).pieceSize(16384).flags(TorrentBuilder.V1_ONLY)
            .generate().entry().bencode()
        val hash = (seed.addStopped(meta, file.parentFile) as LocalAddResult.AddedStopped).status.infoHash
        assertEquals(LocalCommandOutcome.VERIFIED, seed.resume(hash).outcome)
        waitFor(what = "local interval seed") { seed.status(hash)?.state == LocalTransferState.SEEDING }
        val protocol = byteArrayOf(19) + "BitTorrent protocol".toByteArray(Charsets.US_ASCII)
        val id = hash.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val address = InetSocketAddress("127.0.0.1", seed.listenPort())
        val source = requireNotNull(seed.sessionStatistics)
        val report = async(start = CoroutineStart.UNDISPATCHED) { source.measure() }
        var completed = 0
        kotlinx.coroutines.withContext(Dispatchers.IO) {
            while (!report.isCompleted && completed < 60) {
                java.net.Socket().use { socket ->
                    socket.connect(address, 2000)
                    socket.soTimeout = 2000
                    socket.getOutputStream().write(protocol + ByteArray(8) + id + ByteArray(20) { it.toByte() })
                    val reply = ByteArray(68).also { DataInputStream(socket.getInputStream()).readFully(it) }
                    assertArrayEquals(id, reply.copyOfRange(28, 48))
                }
                completed++
                delay(80)
            }
        }
        val rows = requireNotNull(report.await()).lines().toList()
        assertEquals(78, rows.size)
        assertEquals(57, rows.indexOf(LocalSessionStatistics.REQUEST_HEADING))
        assertEquals(32, rows.indexOf(LocalSessionStatistics.TRANSPORT_HEADING))
        assertTrue(rows.joinToString("\n", postfix = "\n").toByteArray().size <= 8192)
        assertFalse(rows.any { "unavailable" in it || hash in it || "127.0.0.1" in it })
        assertTrue(rows.contains("Received payload bytes · 0 B/s"))
        assertTrue(rows.contains("Sent payload bytes · 0 B/s"))
        assertTrue(rows.contains("Block requests sent · 0"))
        val events = rows.single { it.startsWith("Peer disconnections · ") }.substringAfterLast(" · ").toInt()
        assertTrue(events in 1..completed)
        val incoming = rows.single { it.startsWith("Incoming connections · ") }.substringAfterLast(" · ").toInt()
        assertTrue(incoming in 1..completed)
        val sent = rows.single { it.startsWith("Sent bytes including protocol · ") }
        assertTrue(sent.substringAfterLast(" · ").removeSuffix(" B/s").toLong() > 0)
    }

    @Test fun failedPayloadAndOverheadCountsMatchTheBytesActuallyExchanged() {
        val pieceSize = 16 * 1024
        val size = 4 * pieceSize
        val root = File(temp.newFolder("seed"), "Counted").apply { mkdirs() }
        val payload = ByteArray(size).also { Random(5).nextBytes(it) }
        File(root, "data.bin").writeBytes(payload)
        val torrent = TorrentBuilder().path(root).pieceSize(pieceSize).flags(TorrentBuilder.V1_ONLY)
            .generate().entry().bencode()

        val leecher = engine()
        val target = temp.newFolder("leech")
        val hash = (leecher.addStopped(torrent, target) as LocalAddResult.AddedStopped).status.infoHash
        assertEquals(LocalCommandOutcome.VERIFIED, leecher.resume(hash).outcome)
        val (badAddress, badSent) = garbagePeer(pieces = 4)
        assertTrue(leecher.connectPeer(hash, badAddress))
        waitFor(what = "a hash-failed piece") { (leecher.transferCounters(hash)?.failedBytes ?: 0) >= pieceSize }
        val afterBad = requireNotNull(leecher.transferCounters(hash))
        assertEquals("no garbage is counted as file progress", 0L, requireNotNull(leecher.status(hash)).doneBytes)
        assertTrue("failed bytes are whole pieces the peer really sent: $afterBad, sent=${badSent.get()}",
            afterBad.failedBytes % pieceSize == 0L && afterBad.failedBytes <= badSent.get())

        val seeder = engine()
        val seed = (seeder.addStopped(torrent, root.parentFile) as LocalAddResult.AddedStopped).status.infoHash
        assertEquals(LocalCommandOutcome.VERIFIED, seeder.resume(seed).outcome)
        waitFor(what = "the seed") { seeder.status(seed)?.state == LocalTransferState.SEEDING }
        assertTrue(leecher.connectPeer(hash, InetSocketAddress("127.0.0.1", seeder.listenPort())))
        waitFor(what = "completion") { leecher.status(hash)?.progressPpm == 1_000_000 }
        assertTrue(leecher.flushCompletedForLibraryRead(hash, timeoutMs = 20_000L))
        assertArrayEquals(payload, File(target, "Counted/data.bin").readBytes())

        // libtorrent folds each connection's bytes into the transfer's totals on its one-second tick; on
        // loopback the seed can finish before that tick, so wait (bounded) for the same inequality.
        waitFor(what = "the received totals to include the seed's blocks") {
            leecher.transferCounters(hash)!!.let { it.sincePayloadReceived >= size + it.failedBytes }
        }
        val leech = requireNotNull(leecher.transferCounters(hash))
        assertTrue("received file data counts every accepted block plus the discarded ones: $leech",
            leech.sincePayloadReceived >= size + leech.failedBytes)
        assertTrue("payload never exceeds everything received from peers", leech.sinceReceived >= leech.sincePayloadReceived)
        assertTrue("protocol overhead is real and separate: $leech", leech.sinceReceivedOverhead > 0)
        assertEquals("the leecher served no file data", 0L, leech.sincePayloadSent)
        // libtorrent folds a run's payload into the all-time total on its one-second tick.
        waitFor(what = "the all-time total to include this run") {
            leecher.transferCounters(hash)!!.let { it.allTimePayloadReceived >= it.sincePayloadReceived }
        }
        waitFor(what = "the seeder's upload count") { (seeder.transferCounters(seed)?.sincePayloadSent ?: 0) >= size }
        waitFor(what = "native seed time") {
            val time = requireNotNull(seeder.transferCounters(seed))
            listOf(time.activeSeconds, time.finishedSeconds, time.seedingSeconds).all { it != null && it > 0 }
        }
        val sent = requireNotNull(seeder.transferCounters(seed))
        assertTrue("the seed sent at most the pieces the leecher still needed plus redundancy: $sent",
            sent.sincePayloadSent in size.toLong()..(size.toLong() + leech.redundantBytes))
        assertEquals(0L, sent.failedBytes)
        assertEquals("a seed downloads nothing", 0L, sent.sincePayloadReceived)

        // Each session has one job. Compare the separate session stats alert
        // with the known wire fixture after the real payload has been flushed.
        val rows = kotlinx.coroutines.runBlocking { requireNotNull(leecher.sessionStatistics?.read()).lines().toList() }
        fun counter(label: String) = rows.single { it.startsWith("$label · ") }.substringAfter(" · ").toLong()
        val failed = counter("Failed hash check bytes")
        assertTrue("Session failure bytes must have arrived on the wire", failed in pieceSize.toLong()..badSent.get())
        assertTrue(counter("Received payload bytes") >= size + failed)
        assertTrue(counter("Received bytes including protocol") > counter("Received payload bytes"))
        assertTrue(rows.none { "data.bin" in it || "Counted" in it || hash in it || "127.0.0.1" in it })
    }

    @Test fun ratioHandlesSeedOnlyTinyAndLargeTotals() {
        assertTrue(localTrafficRatio(123, 0).text.contains("unavailable"))
        assertTrue(localTrafficRatio(1, 8000).text.contains("less than 0.001"))
        assertTrue(localTrafficRatio(Long.MAX_VALUE, Long.MAX_VALUE).text.contains("1.000"))
        assertTrue(localTrafficRatio(1, 4).text.contains("0.250"))
    }

    @Test fun anUnknownTransferHasNoCounters() {
        assertEquals(null, engine().transferCounters("0".repeat(40)))
    }
}
