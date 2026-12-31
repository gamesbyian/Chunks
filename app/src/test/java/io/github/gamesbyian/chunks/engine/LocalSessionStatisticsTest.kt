package io.github.gamesbyian.chunks.engine

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class LocalSessionStatisticsTest {
    @Test fun nextActualSessionAlertResolvesEveryNamedMetric() = runBlocking {
        DesktopLibtorrent.ensureLoaded()
        LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0")).use { engine ->
            assertNull(engine.sessionStatistics)
            engine.start()
            val source = requireNotNull(engine.sessionStatistics)
            repeat(2) {
                val rows = requireNotNull(source.read()).lines().toList()
                assertEquals(46, rows.size)
                assertEquals(43, rows.count { it.substringAfterLast(" · ").toLongOrNull() != null })
                assertTrue(rows.sumOf { it.length + 1 } <= 8192)
                assertFalse(rows.any { it.contains("unavailable") })
                assertTrue(rows.contains("Received payload bytes · 0"))
                assertTrue(rows.contains("Connected peers · 0"))
                assertFalse(rows.any { it.contains("127.0.0.1") })
            }
        }
    }

    @Test fun cancellationConcurrentReadAndCloseNeverReuseAnOldSample() = runBlocking {
        DesktopLibtorrent.ensureLoaded()
        val source = LocalSessionStatistics()
        source.deliver { error("No collection without an observer") }
        val cancelled = async(start = CoroutineStart.UNDISPATCHED) { source.read() }
        assertNull(source.read())
        cancelled.cancel()
        cancelled.join()
        source.deliver { error("Cancelled observer") }
        val next = async(start = CoroutineStart.UNDISPATCHED) { source.read() }
        source.close()
        assertNull(next.await())
        assertNull(source.read())
    }

    @Test fun missingInvalidAndUnrequestedValuesStayOutOfTheReport() {
        val rows = LocalSessionStatistics.report(mapOf("net.recv_payload_bytes" to 50L,
            "net.recv_failed_bytes" to -1L, "secret.example" to 654321L)).lines().toList()
        assertTrue(rows.contains("Received payload bytes · 50"))
        assertTrue(rows.contains("Failed hash check bytes · unavailable"))
        assertTrue(rows.contains("Queued disk jobs · unavailable"))
        assertFalse(rows.any { "secret" in it || "654321" in it })
    }

    @Test fun intervalSeparatesRatesFromEventCountsAndRefusesUnreliableDeltas() {
        val first = LocalSessionStatistics.Frame(1_000, 0, mapOf(
            "net.recv_payload_bytes" to 70L, "peer.disconnected_peers" to 9L, "utp.utp_packets_in" to 11L,
            "ses.num_outgoing_request" to 22L, "ses.waste_piece_end_game" to 50L,
            "peer.transport_timeout_peers" to 1L, "disk.num_read_ops" to 4L, "net.sent_bytes" to 0L))
        fun last(ms: Long, observedMs: Long) = LocalSessionStatistics.Frame(ms, observedMs * 1_000_000, mapOf(
            "net.recv_payload_bytes" to 222L, "peer.disconnected_peers" to 15L, "utp.utp_packets_in" to 25L,
            "ses.num_outgoing_request" to 39L, "ses.waste_piece_end_game" to 53L,
            "peer.transport_timeout_peers" to 8L, "disk.num_read_ops" to 0L, "net.sent_bytes" to Long.MAX_VALUE, "private" to 1234567L))
        val report = requireNotNull(LocalSessionStatistics.interval(first, last(2_500, 1_500)))
        assertEquals(listOf(LocalSessionStatistics.Section.RATES, LocalSessionStatistics.Section.CONNECTIONS,
            LocalSessionStatistics.Section.BLOCKS), report.groups.map { it.section })
        val rows = report.lines().toList()
        assertEquals(78, rows.size)
        assertEquals(57, rows.indexOf(LocalSessionStatistics.REQUEST_HEADING))
        assertEquals(32, rows.indexOf(LocalSessionStatistics.TRANSPORT_HEADING))
        assertTrue(rows.joinToString("\n", postfix = "\n").toByteArray().size <= 8192)
        assertTrue(rows.contains("Received payload bytes · 101 B/s"))
        assertTrue(rows.contains("Peer disconnections · 6"))
        assertTrue(rows.contains("Block requests sent · 17"))
        assertTrue(rows.contains("Redundant bytes in endgame · 3"))
        assertTrue(rows.contains("Disk read operations · unavailable"))
        assertTrue(rows.contains("Sent bytes including protocol · unavailable"))
        assertTrue(rows.contains("Transport timeouts · 7"))
        assertTrue(rows.contains("TCP errors · unavailable"))
        assertTrue(rows.contains("µTP packets received · 14"))
        assertTrue(rows.contains("µTP timeouts · unavailable"))
        assertFalse(rows.any { "private" in it || "1234567" in it })
        assertNull(LocalSessionStatistics.interval(first, last(999, 1_500)))
        assertNull(LocalSessionStatistics.interval(first, last(2_500, 20)))
        assertNull(LocalSessionStatistics.interval(first, last(8_000, 7_000)))
    }

    @Test fun closingAfterFirstAlertWithholdsTheMeasurement() = runBlocking {
        DesktopLibtorrent.ensureLoaded()
        val source = LocalSessionStatistics()
        val read = async(start = CoroutineStart.UNDISPATCHED) { source.measure() }
        source.deliver(1_000L) { 0L }
        assertFalse(read.isCompleted)
        assertNull(source.read())
        source.close()
        assertNull(read.await())
        source.deliver(2_000L) { error("Late value") }
    }
}
