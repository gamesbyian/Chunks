package io.github.gamesbyian.chunks.rpc

import com.sun.net.httpserver.HttpServer
import io.github.gamesbyian.chunks.model.SwarmHealthFacts
import java.net.InetAddress
import java.net.InetSocketAddress
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * F08.11 rTorrent: guarded peer counts plus the largest scrape of enabled, scraped, non-DHT trackers; never t.url.
 * Unsupported getters are unknown; malformed or a changed identity is an error, never zero.
 */
class RTorrentSwarmHealthTest {
    private val hash = "dd".repeat(20)
    private fun num(n: Long) = "<value><i8>$n</i8></value>"
    private fun str(s: String) = "<value><string>$s</string></value>"
    private fun rows(vararg row: String) = "<value><array><data>" +
        row.joinToString("") { "<value><array><data>$it</data></array></value>" } + "</data></array></value>"
    private fun fault(code: Int, reason: String) = """<methodResponse><fault><value><struct>
        <member><name>faultCode</name><value><int>$code</int></value></member>
        <member><name>faultString</name><value><string>$reason</string></value></member>
        </struct></value></fault></methodResponse>"""
    private fun tracker(type: Long, enabled: Long, seeds: Long, leechers: Long, at: Long) =
        num(type) + num(enabled) + num(seeds) + num(leechers) + num(at)

    private fun withServer(user: String = "", handler: (String, String) -> String,
        block: suspend (RTorrentRemote, MutableList<String>) -> Unit) = runBlocking {
        val methods = java.util.Collections.synchronizedList(mutableListOf<String>())
        val server = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)
        server.createContext("/RPC2") { exchange ->
            val request = exchange.requestBody.bufferedReader().use { it.readText() }
            val method = Regex("<methodName>([^<]+)</methodName>").find(request)?.groupValues?.get(1).orEmpty()
            methods += method
            if (user.isNotEmpty() && exchange.requestHeaders.getFirst("Authorization") == null) {
                exchange.responseHeaders.add("WWW-Authenticate", "Basic realm=\"Fixture\"")
                exchange.sendResponseHeaders(401, -1); exchange.close(); return@createContext
            }
            val raw = handler(method, request)
            val body = (if (raw.startsWith("<methodResponse>")) raw
                else "<methodResponse><params><param>$raw</param></params></methodResponse>").toByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        try { block(RTorrentRemote(RemoteCredentials("http://127.0.0.1:${server.address.port}/RPC2", user, "pw")), methods) }
        finally { server.stop(0) }
    }

    private fun normal(method: String, request: String): String = when (method) {
        "d.hash" -> str(hash)
        "d.peers_connected" -> num(5)
        "d.peers_complete" -> num(2)
        "d.peers_not_connected" -> num(7)
        "t.multicall" -> {
            assertTrue(request.contains(hash))
            assertFalse("no tracker address is requested", request.contains("t.url"))
            rows(tracker(1, 1, 30, 4, 1_700_000_000), tracker(2, 1, 12, 9, 1_700_000_000),
                tracker(1, 0, 99, 99, 1_700_000_000), tracker(1, 1, 0, 0, 0), tracker(3, 1, 500, 500, 1_700_000_000))
        }
        else -> throw AssertionError("Unexpected RPC $method")
    }

    @Test fun countsComeFromTheGuardedHashAndTheLargestRealScrape() = withServer(handler = ::normal) { remote, methods ->
        assertEquals("DHT, a disabled tracker and a never-scraped tracker are not measurements",
            SwarmHealthFacts("rTorrent", 5, 2, 30, 9, 12, null), remote.readSwarmHealth(hash))
        assertEquals(listOf("d.hash", "d.peers_connected", "d.peers_complete", "d.peers_not_connected", "t.multicall", "d.hash"),
            methods.toList())
        val adapter = RTorrentClientAdapter(remote)
        assertTrue(adapter.reportsSwarmHealth)
    }

    @Test fun noScrapedTrackerLeavesTrackerCountsUnknownNotZero() = withServer(handler = { method, request ->
        if (method == "t.multicall") rows(tracker(1, 1, 0, 0, 0)) else normal(method, request)
    }) { remote, _ ->
        val facts = requireNotNull(remote.readSwarmHealth(hash))
        assertNull(facts.trackerReportedSeeds)
        assertNull(facts.trackerReportedLeechers)
    }

    @Test fun aMissingGetterIsUnknownAndOtherFaultsAreErrors() {
        withServer(handler = { method, request ->
            if (method == "d.peers_not_connected" || method == "t.multicall") fault(-506, "Method '$method' not defined")
            else normal(method, request)
        }) { remote, _ ->
            assertEquals(SwarmHealthFacts("rTorrent", 5, 2, null, null, null, null), remote.readSwarmHealth(hash))
        }
        withServer(handler = { method, request ->
            if (method == "d.peers_complete") fault(-501, "Could not find info-hash.") else normal(method, request)
        }) { remote, _ -> assertTrue(runCatching { remote.readSwarmHealth(hash) }.isFailure) }
        withServer(handler = { method, request ->
            if (method == "t.multicall") rows(num(1) + num(1) + num(-1) + num(0) + num(5)) else normal(method, request)
        }) { remote, _ -> assertTrue("a negative scrape is malformed", runCatching { remote.readSwarmHealth(hash) }.isFailure) }
        var guards = 0
        withServer(handler = { method, request ->
            if (method == "d.hash") str(if (++guards == 1) hash else "ee".repeat(20)) else normal(method, request)
        }) { remote, _ -> assertTrue("a changed identity is an error", runCatching { remote.readSwarmHealth(hash) }.isFailure) }
    }

    @Test fun everyCallIsAReadBehindAnAuthenticatedGateway() = withServer(user = "alice", handler = ::normal) { remote, methods ->
        assertEquals(5, remote.readSwarmHealth(hash)?.connectedPeers)
        assertFalse("no write preauthorization probe", methods.contains("system.client_version"))
        assertEquals("each read answers its own challenge once", 12, methods.size)
    }
}
