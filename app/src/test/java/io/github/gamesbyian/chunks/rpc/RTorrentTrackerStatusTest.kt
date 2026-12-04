package io.github.gamesbyian.chunks.rpc

import com.sun.net.httpserver.HttpServer
import io.github.gamesbyian.chunks.model.RemoteTrackerStatus.Outcome
import io.github.gamesbyian.chunks.model.TrackerFacts
import java.net.InetAddress
import java.net.InetSocketAddress
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** F08.12 rTorrent: one guarded t.multicall of announce outcomes, never t.url; DHT skipped; malformed is an error. */
class RTorrentTrackerStatusTest {
    private val hash = "dd".repeat(20)
    private fun num(n: Long) = "<value><i8>$n</i8></value>"
    private fun str(s: String) = "<value><string>$s</string></value>"
    private fun rows(vararg row: String) = "<value><array><data>" +
        row.joinToString("") { "<value><array><data>$it</data></array></value>" } + "</data></array></value>"
    private fun fault(code: Int, reason: String) = """<methodResponse><fault><value><struct>
        <member><name>faultCode</name><value><int>$code</int></value></member>
        <member><name>faultString</name><value><string>$reason</string></value></member>
        </struct></value></fault></methodResponse>"""

    private fun withServer(handler: (String, String) -> String, block: suspend (RTorrentRemote, MutableList<String>) -> Unit) =
        runBlocking {
            val methods = mutableListOf<String>()
            val server = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)
            server.createContext("/RPC2") { exchange ->
                val request = exchange.requestBody.bufferedReader().use { it.readText() }
                val method = Regex("<methodName>([^<]+)</methodName>").find(request)?.groupValues?.get(1).orEmpty()
                synchronized(methods) { methods.add(method) }
                val raw = handler(method, request)
                val body = (if (raw.startsWith("<methodResponse>")) raw
                    else "<methodResponse><params><param>$raw</param></params></methodResponse>").toByteArray()
                exchange.sendResponseHeaders(200, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            }
            server.start()
            try { block(RTorrentRemote(RemoteCredentials("http://127.0.0.1:${server.address.port}/RPC2", "", "")), methods) }
            finally { server.stop(0) }
        }

    private fun tracker(type: Long, enabled: Long, busy: Long, success: Long, failed: Long) =
        num(type) + num(enabled) + num(busy) + num(success) + num(failed)

    @Test fun outcomesAreCountedForTheGuardedHashWithoutReadingAnyUrl() = withServer({ method, request ->
        when (method) {
            "d.hash" -> str(hash)
            "t.multicall" -> {
                assertTrue(request.contains(hash))
                assertFalse("no tracker address is requested", request.contains("t.url"))
                rows(tracker(1, 1, 0, 1_700_000_100, 1_700_000_000), tracker(2, 1, 0, 1_700_000_000, 1_700_000_100),
                    tracker(1, 1, 1, 0, 0), tracker(2, 0, 0, 0, 0), tracker(3, 1, 0, 1_700_000_100, 0))
            }
            else -> throw AssertionError("Unexpected RPC $method")
        }
    }) { remote, methods ->
        assertEquals("DHT is not a tracker", TrackerFacts(4, 1, 1, 1), remote.readTrackerStatus(hash))
        assertEquals(listOf("d.hash", "t.multicall", "d.hash"), methods)
        assertTrue(RTorrentClientAdapter(remote).reportsTrackerStatus)
    }

    @Test fun checkTrackersIsAReadNotAWriteBehindAnAuthenticatedGateway(): Unit = runBlocking {
        // A read answers its own 401 challenge and retries; a write would first be preauthorized (an extra
        // probe or HEAD) and pass the write-owner fence. Check trackers must take the read path.
        val methods = java.util.Collections.synchronizedList(mutableListOf<String>())
        var heads = 0
        val server = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)
        server.createContext("/RPC2") { exchange ->
            if (exchange.requestMethod == "HEAD") { heads++; exchange.sendResponseHeaders(405, -1); exchange.close(); return@createContext }
            val request = exchange.requestBody.bufferedReader().use { it.readText() }
            methods += Regex("<methodName>([^<]+)</methodName>").find(request)?.groupValues?.get(1).orEmpty()
            if (exchange.requestHeaders.getFirst("Authorization") == null) {
                exchange.responseHeaders.add("WWW-Authenticate", "Basic realm=\"Fixture\"")
                exchange.sendResponseHeaders(401, -1); exchange.close(); return@createContext
            }
            val raw = if (request.contains("<methodName>d.hash</methodName>")) str(hash)
                else rows(tracker(1, 1, 0, 1_700_000_100, 1_700_000_000))
            val body = "<methodResponse><params><param>$raw</param></params></methodResponse>".toByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            val remote = RTorrentRemote(RemoteCredentials("http://127.0.0.1:${server.address.port}/RPC2", "alice", "secret"))
            assertEquals(TrackerFacts(1, 1, 0, 0), remote.readTrackerStatus(hash))
            assertEquals(listOf("d.hash", "d.hash", "t.multicall", "t.multicall", "d.hash", "d.hash"), methods.toList())
            assertEquals("no write preauthorization", 0, heads)
        } finally { server.stop(0) }
    }

    @Test fun theLaterOfSuccessAndFailureDecides() {
        assertEquals(Outcome.NOT_CONTACTED, rTorrentTrackerOutcome(false, 0, 0))
        assertEquals(Outcome.WORKING, rTorrentTrackerOutcome(false, 20, 10))
        assertEquals(Outcome.FAILING, rTorrentTrackerOutcome(false, 10, 20))
        assertEquals(Outcome.FAILING, rTorrentTrackerOutcome(false, 0, 20))
        assertEquals(Outcome.UPDATING, rTorrentTrackerOutcome(true, 20, 10))
    }

    @Test fun aMissingTrackerGetterIsUnknownNotZero() = withServer({ method, _ ->
        when (method) {
            "d.hash" -> str(hash)
            else -> fault(-506, "Method 't.success_time_last' not defined")
        }
    }) { remote, _ -> assertNull(remote.readTrackerStatus(hash)) }

    @Test fun malformedRowsAndOtherFaultsAreErrors() {
        for (reply in listOf(rows(tracker(4, 1, 0, 0, 0)), rows(num(1) + num(1)), rows(tracker(1, 2, 0, 0, 0)),
            rows(tracker(1, 1, 0, -1, 0)), rows(str("1") + num(1) + num(0) + num(0) + num(0)))) {
            withServer({ method, _ -> if (method == "d.hash") str(hash) else reply }) { remote, _ ->
                val failure = runCatching { remote.readTrackerStatus(hash) }.exceptionOrNull()
                assertTrue("a malformed reply is an error: $reply", failure != null && failure !is kotlinx.coroutines.CancellationException)
            }
        }
        withServer({ method, _ -> if (method == "d.hash") str(hash) else fault(-501, "Could not find info-hash.") }) { remote, _ ->
            assertTrue(runCatching { remote.readTrackerStatus(hash) }.exceptionOrNull() is RpcFault)
        }
        withServer({ method, _ -> if (method == "d.hash") str("ee".repeat(20)) else rows() }) { remote, methods ->
            assertTrue("a different identity is refused before any tracker read",
                runCatching { remote.readTrackerStatus(hash) }.isFailure)
            assertEquals(listOf("d.hash"), methods)
        }
    }
}
