package io.github.gamesbyian.chunks.rpc

import com.sun.net.httpserver.HttpServer
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.Collections
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** rTorrent with DHT disabled acknowledges a load without trackers and drops it, so it is refused before any write. */
class RTorrentTrackerlessAddTest {
    private val hash = "ab".repeat(20)
    private val info = "d6:lengthi1e4:name1:a12:piece lengthi16384e6:pieces20:" + "x".repeat(20) + "e"

    private fun fault() = """<?xml version="1.0"?><methodResponse><fault><value><struct><member><name>faultCode</name>
        <value><int>-501</int></value></member><member><name>faultString</name><value><string>Could not find info-hash.</string>
        </value></member></struct></value></fault></methodResponse>"""

    private fun methods(dht: String?, block: suspend (RTorrentRemote) -> Unit): List<String> = runBlocking {
        val seen = Collections.synchronizedList(mutableListOf<String>())
        val server = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)
        server.createContext("/RPC2") { exchange ->
            val request = exchange.requestBody.bufferedReader().use { it.readText() }
            val method = Regex("<methodName>([^<]+)</methodName>").find(request)?.groupValues?.get(1).orEmpty()
            seen += method
            val value = when (method) {
                "d.multicall2" -> "<array><data></data></array>"
                "dht.statistics" -> dht?.let { "<struct><member><name>dht</name><value><string>$it</string></value></member></struct>" }
                "load.verbose", "load.start", "load.raw_verbose", "load.raw_start" -> "<i4>0</i4>"
                else -> null
            }
            val body = (value?.let { "<?xml version=\"1.0\"?><methodResponse><params><param><value>$it</value></param></params></methodResponse>" }
                ?: fault()).toByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        try { block(RTorrentRemote(RemoteCredentials("http://127.0.0.1:${server.address.port}/RPC2", "", "pw"))) }
        finally { server.stop(0) }
        seen.toList()
    }

    private fun magnet(trackers: String = "") = StoppedRemoteAddPlan.fromMagnet("magnet:?xt=urn:btih:$hash$trackers", "/srv")

    @Test fun nothingIsSentWhenDhtIsDisabledAndNoTrackerIsNamed() {
        val bare = "d4:info${info}e".toByteArray()
        listOf<suspend (RTorrentRemote) -> Unit>({ it.loadStopped(magnet()) }, { it.loadStarted(magnet()) },
            { it.loadStoppedTorrentBytes(bare, "/srv") }, { it.loadStartedTorrentBytes(bare, "/srv") }
        ).forEach { add ->
            val seen = methods("disable") { remote ->
                assertThrows(RTorrentNeedsTrackerException::class.java) { runBlocking { add(remote) } }
            }
            assertTrue("dht.statistics" in seen)
            assertFalse(seen.any { it.startsWith("load.") })
        }
    }

    @Test fun anotherModeOrNoReportStillSendsOnce() = listOf("off", "auto", null).forEach { mode ->
        assertEquals(1, methods(mode) { it.loadStopped(magnet()) }.count { it == "load.verbose" })
    }

    @Test fun aNamedTrackerNeedsNoDhtRead() {
        val seen = methods("disable") {
            it.loadStopped(magnet("&tr=http%3A%2F%2Ft.example%2Fa"))
            it.loadStoppedTorrentBytes("d8:announce18:http://t.example/a4:info${info}e".toByteArray(), "/srv")
        }
        assertFalse("dht.statistics" in seen)
        assertEquals(1, seen.count { it == "load.verbose" })
        assertEquals(1, seen.count { it == "load.raw_verbose" })
    }

    @Test fun trackerEntriesAreRecognised() {
        assertTrue(magnet("&tr.1=udp%3A%2F%2Ft.example%3A1").namesTracker)
        assertFalse(magnet("&tr=&dn=str=1").namesTracker)
        assertFalse(TorrentMetainfoReader.namesTracker("d13:announce-listle4:info${info}e".toByteArray()))
    }
}
