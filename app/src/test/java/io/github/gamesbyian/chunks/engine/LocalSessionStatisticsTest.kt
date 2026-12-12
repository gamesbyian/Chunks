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
                val rows = requireNotNull(source.read())
                assertEquals(32, rows.size)
                assertEquals(29, rows.count { it.substringAfterLast(" · ").toLongOrNull() != null })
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
            "net.recv_failed_bytes" to -1L, "secret.example" to 654321L))
        assertTrue(rows.contains("Received payload bytes · 50"))
        assertTrue(rows.contains("Failed hash check bytes · unavailable"))
        assertTrue(rows.contains("Queued disk jobs · unavailable"))
        assertFalse(rows.any { "secret" in it || "654321" in it })
    }
}
