package io.github.gamesbyian.chunks.rpc

import java.net.URLDecoder
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** F04.11 qBittorrent wire: banPeers takes one exact address; unban rewrites banned_IPs keeping every other line. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class QBittorrentPeerBanWireTest {
    private class Wire(var banned: String) : QBittorrentReadOnlyRpc.Wire {
        val writes = ArrayList<Pair<String, String>>()
        var peersReply = """{"peers":{}}"""
        override suspend fun exchange(request: QBittorrentReadOnlyRpc.Request): QBittorrentReadOnlyRpc.Response {
            val path = request.url.path.substringAfter("/api/v2/")
            val body = request.body?.toString(Charsets.UTF_8).orEmpty()
            val text = when (path) {
                "auth/login" -> return QBittorrentReadOnlyRpc.Response(200, "Ok.",
                    mapOf("Set-Cookie" to listOf("SID=fictional-session-000123")))
                "app/preferences" -> JSONObject().put("banned_IPs", banned).put("listen_port", 1).toString()
                "transfer/banPeers", "app/setPreferences" -> { writes += path to URLDecoder.decode(body, "UTF-8"); "" }
                "sync/torrentPeers" -> peersReply
                else -> error("Unexpected qBittorrent RPC $path")
            }
            return QBittorrentReadOnlyRpc.Response(200, text)
        }
    }

    private fun client(wire: Wire) = QBittorrentClient(RemoteCredentials("http://127.0.0.1/", "fixture", "disposable"), wire)

    @Test fun banSendsOneBracketedExactAddress(): Unit = runBlocking {
        val wire = Wire("")
        client(wire).banPeerAddress("2001:db8:0:0:0:0:0:5")
        client(wire).banPeerAddress("203.0.113.9")
        assertEquals(listOf("transfer/banPeers" to "peers=[2001:db8:0:0:0:0:0:5]:1",
            "transfer/banPeers" to "peers=203.0.113.9:1"), wire.writes)
        assertThrows(IllegalArgumentException::class.java) { runBlocking { client(wire).banPeerAddress("203.0.113.0/24") } }
        assertThrows("only the canonical form is sent", IllegalArgumentException::class.java) {
            runBlocking { client(wire).banPeerAddress("2001:db8::5") } }
        assertEquals(2, wire.writes.size)
    }

    @Test fun unbanRewritesTheListWithoutOnlyThatAddress(): Unit = runBlocking {
        val wire = Wire("10.1.2.3\n2001:db8::5\n198.51.100.0/24")
        val qb = client(wire)
        assertEquals("a range line is not one address", setOf("10.1.2.3", "2001:db8:0:0:0:0:0:5"), qb.bannedPeerAddresses())
        qb.unbanPeerAddress("2001:db8:0:0:0:0:0:5")
        val (path, body) = wire.writes.single()
        assertEquals("app/setPreferences", path)
        assertEquals("every other line is kept exactly", "10.1.2.3\n198.51.100.0/24",
            JSONObject(body.removePrefix("json=")).getString("banned_IPs"))
        wire.writes.clear()
        qb.unbanPeerAddress("203.0.113.9")
        assertTrue("an absent address writes nothing", wire.writes.isEmpty())
    }

    @Test fun peersAreReadAsExactAddressesAndAMalformedReplyIsAnError(): Unit = runBlocking {
        val wire = Wire("")
        wire.peersReply = """{"peers":{"a":{"ip":"203.0.113.9","port":6881,"client":"Fixture 1.0","dl_speed":10,
            "up_speed":2048,"flags":"I D"},"b":{"ip":"not-an-address","port":0,"flags":"d"}}}"""
        val peers = client(wire).connectedPeers("ab".repeat(20)).sortedBy { it.client }
        assertNull("a non-literal is shown but never bannable", peers[0].address)
        assertEquals(false, peers[0].incoming)
        assertEquals("203.0.113.9", peers[1].address)
        assertEquals(6881, peers[1].port)
        assertEquals(true, peers[1].incoming)
        assertEquals(2048L, peers[1].upBytesPerSecond)
        wire.peersReply = """{"rid":1}"""
        assertThrows(java.io.IOException::class.java) { runBlocking { client(wire).connectedPeers("ab".repeat(20)) } }
    }
}
