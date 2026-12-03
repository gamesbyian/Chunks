package io.github.gamesbyian.chunks.rpc

import com.sun.net.httpserver.HttpServer
import io.github.gamesbyian.chunks.model.RemotePeerDirections
import java.net.InetAddress
import java.net.InetSocketAddress
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** F08.07 rTorrent: one guarded p.multicall of direction and address; unsupported is unknown, malformed is an error. */
class RTorrentPeerDirectionsTest {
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

    @Test fun peerDirectionsIsAReadNotAWriteBehindAnAuthenticatedGateway(): Unit = runBlocking {
        // A read answers its own 401 challenge and retries; a write would first be preauthorized with an extra
        // system.client_version probe and pass the write-owner fence.
        val methods = java.util.Collections.synchronizedList(mutableListOf<String>())
        val server = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)
        server.createContext("/RPC2") { exchange ->
            val request = exchange.requestBody.bufferedReader().use { it.readText() }
            methods += Regex("<methodName>([^<]+)</methodName>").find(request)?.groupValues?.get(1).orEmpty()
            if (exchange.requestHeaders.getFirst("Authorization") == null) {
                exchange.responseHeaders.add("WWW-Authenticate", "Basic realm=\"Fixture\"")
                exchange.sendResponseHeaders(401, -1); exchange.close(); return@createContext
            }
            val raw = if (request.contains("<methodName>d.hash</methodName>")) str(hash) else rows(num(1) + str("8.8.8.8"))
            val body = "<methodResponse><params><param>$raw</param></params></methodResponse>".toByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            val remote = RTorrentRemote(RemoteCredentials("http://127.0.0.1:${server.address.port}/RPC2", "alice", "secret"))
            assertEquals(1, remote.readPeerDirections(hash)?.incomingFromPublic)
            assertEquals(listOf("d.hash", "d.hash", "p.multicall", "p.multicall", "d.hash", "d.hash"), methods.toList())
            // Any other peer field (here a disconnect command) keeps the write path: preauthorized, never replayed.
            methods.clear()
            remote.call("p.multicall", listOf(hash, "", "p.is_incoming=", "p.disconnect="))
            assertEquals(listOf("system.client_version", "p.multicall"), methods.toList())
        } finally { server.stop(0) }
    }

    @Test fun directionAndLocalityAreCountedForTheGuardedHash() = withServer({ method, request ->
        when (method) {
            "d.hash" -> str(hash)
            "p.multicall" -> {
                assertTrue(request.contains(hash))
                assertTrue(request.contains("p.is_incoming=") && request.contains("p.address="))
                rows(num(1) + str("8.8.8.8"), num(1) + str("10.1.2.3"), num(0) + str("1.1.1.1"), num(1) + str(""))
            }
            else -> throw AssertionError("Unexpected RPC $method")
        }
    }) { remote, methods ->
        assertEquals(RemotePeerDirections(4, 1, 1, 1, 0), remote.readPeerDirections(hash))
        assertEquals(listOf("d.hash", "p.multicall", "d.hash"), methods)
        assertTrue(RTorrentClientAdapter(remote).reportsPeerDirections)
    }

    @Test fun aMissingPeerGetterIsUnknownNotZero() = withServer({ method, _ ->
        when (method) {
            "d.hash" -> str(hash)
            else -> fault(-506, "Method 'p.is_incoming' not defined")
        }
    }) { remote, _ -> assertNull(remote.readPeerDirections(hash)) }

    @Test fun malformedRowsAndOtherFaultsAreErrors() {
        for (reply in listOf(rows(num(2) + str("8.8.8.8")), rows(num(1)), rows(str("1") + str("8.8.8.8")))) {
            withServer({ method, _ -> if (method == "d.hash") str(hash) else reply }) { remote, _ ->
                val failure = runCatching { remote.readPeerDirections(hash) }.exceptionOrNull()
                assertTrue("a malformed reply is an error: $reply", failure != null && failure !is kotlinx.coroutines.CancellationException)
            }
        }
        withServer({ method, _ -> if (method == "d.hash") str(hash) else fault(-501, "Could not find info-hash.") }) { remote, _ ->
            assertTrue(runCatching { remote.readPeerDirections(hash) }.exceptionOrNull() is RpcFault)
        }
        withServer({ method, _ -> if (method == "d.hash") str("ee".repeat(20)) else rows() }) { remote, methods ->
            assertTrue("a different identity is refused before any peer read",
                runCatching { remote.readPeerDirections(hash) }.isFailure)
            assertEquals(listOf("d.hash"), methods)
        }
    }
}
