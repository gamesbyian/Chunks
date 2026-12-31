package io.github.gamesbyian.chunks

import com.sun.net.httpserver.HttpServer
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import io.github.gamesbyian.chunks.rpc.RTorrentRemote
import io.github.gamesbyian.chunks.rpc.RemoteCredentials
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * What a slow ruTorrent answer costs between Remove and a usable "Remove + data". Every answer here takes 250 ms and asks
 * for a sign-in first, so the read needs four of them, one after another.
 */
class RemovalCheckLatencyTest {
    private val row = UnifiedTransferObservation(UnifiedTransferKey.of(EnvironmentId("box"), "a1".repeat(20)), "Show", "Show",
        1L, 0, false, 0L, 0L, null, reportedSaveFolder = "/d")

    private fun client(check: suspend kotlinx.coroutines.CoroutineScope.(() -> RTorrentRemote, AtomicInteger) -> Unit) = runBlocking {
        val asked = AtomicInteger()
        val pool = Executors.newCachedThreadPool()
        val server = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)
        server.executor = pool
        server.createContext("/rutorrent/plugins/erasedata/") { exchange ->
            asked.incrementAndGet()
            Thread.sleep(250)
            if (exchange.requestHeaders.getFirst("Authorization") == null) {
                exchange.responseHeaders.add("WWW-Authenticate", "Basic realm=\"box\"")
                exchange.sendResponseHeaders(401, -1)
            } else if (exchange.requestMethod == "HEAD") exchange.sendResponseHeaders(200, -1)
            else {
                val script = ("rTorrentStub.prototype.removewithdata = function() { this.content = 'mode=removewithdata';" +
                    " this.mountPoint = 'plugins/erasedata/action.php'; }").toByteArray()
                exchange.sendResponseHeaders(200, script.size.toLong())
                exchange.responseBody.use { it.write(script) }
            }
            exchange.close()
        }
        server.start()
        try {
            check({ RTorrentRemote(RemoteCredentials(
                "http://127.0.0.1:${server.address.port}/rutorrent/plugins/httprpc/action.php", "ann", "secret")) }, asked)
        } finally { server.stop(0); pool.shutdownNow() }
    }

    private fun target(remote: RTorrentRemote) =
        RemovalTarget(TypedRemoveTarget("Seedbox", { error("unused") }) { true }, rtorrent = remote)

    private inline fun timed(work: () -> Unit): Long { val start = System.nanoTime(); work(); return (System.nanoTime() - start) / 1_000_000 }

    @Test fun readingWhenTheActionsShowTakesTheWaitOutOfTheTapOnRemove() = client { connect, asked ->
        // Before: the read began with the tap on Remove, and again with every later one.
        val before = timed { assertTrue(connect().discoverDeleteDataCapability(force = true).actionable) }
        assertEquals(4, asked.get())
        val again = connect()
        asked.set(0)
        // Now it begins when the swipe shows Remove. A second passes before the person taps it and looks at the choice.
        val read = async { fileDeletionProblem(row, target(again)) }
        delay(1_100)
        val after = timed { assertNull(read.await()) }
        assertEquals(4, asked.get())
        val repeated = timed { assertNull(fileDeletionProblem(row, target(again))) }
        assertEquals("a positive answer lives on for a moment", 4, asked.get())
        println("CHUNKS_REMOVE_WAIT before=${before}ms after=${after}ms repeated=${repeated}ms")
        assertTrue("before $before", before >= 1_000)
        assertTrue("after $after, repeated $repeated", after < 300 && repeated < 300)
    }
}
