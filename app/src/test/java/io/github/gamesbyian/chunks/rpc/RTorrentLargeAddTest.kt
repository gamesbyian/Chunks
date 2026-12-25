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
import org.junit.Assume.assumeTrue
import org.junit.Test

/** rTorrent refuses a request over its own size limit, so a larger .torrent file is refused before any write. */
class RTorrentLargeAddTest {
    private fun torrent(pieces: Int, name: String = "a"): ByteArray =
        ("d8:announce18:http://t.example/a4:infod6:lengthi${pieces * 16_384L}e4:name${name.length}:$name" +
            "12:piece lengthi16384e6:pieces${pieces * 20}:").toByteArray() + ByteArray(pieces * 20) { 'x'.code.toByte() } + "ee".toByteArray()

    private fun methods(limit: Long?, webServerLimit: Boolean = false, block: suspend (RTorrentRemote) -> Unit): List<String> = runBlocking {
        val seen = Collections.synchronizedList(mutableListOf<String>())
        val server = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)
        server.createContext("/RPC2") { exchange ->
            val request = exchange.requestBody.bufferedReader().use { it.readText() }
            val method = Regex("<methodName>([^<]+)</methodName>").find(request)?.groupValues?.get(1).orEmpty()
            seen += method
            if (webServerLimit && method.startsWith("load.")) {
                exchange.sendResponseHeaders(413, -1); exchange.close(); return@createContext
            }
            val value = when (method) {
                "d.multicall2" -> "<array><data></data></array>"
                "network.xmlrpc.size_limit" -> limit?.let { "<i8>$it</i8>" }
                "load.raw_verbose", "load.raw_start" -> "<i4>0</i4>"
                else -> null
            }
            val body = (value?.let { "<?xml version=\"1.0\"?><methodResponse><params><param><value>$it</value></param></params></methodResponse>" }
                ?: """<?xml version="1.0"?><methodResponse><fault><value><struct><member><name>faultCode</name>
                    <value><int>-501</int></value></member><member><name>faultString</name><value><string>Could not find info-hash.</string>
                    </value></member></struct></value></fault></methodResponse>""").toByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        try { block(RTorrentRemote(RemoteCredentials("http://127.0.0.1:${server.address.port}/RPC2", "", "pw"))) }
        finally { server.stop(0) }
        seen.toList()
    }

    @Test fun aFileOverTheLimitIsNeverSent() {
        val large = torrent(25_000)
        listOf<suspend (RTorrentRemote) -> Unit>({ it.loadStoppedTorrentBytes(large, "/srv") }, { it.loadStartedTorrentBytes(large, "/srv") })
            .forEach { add ->
                val seen = methods(524_288) { remote ->
                    val refused = assertThrows(RTorrentRequestTooLargeException::class.java) { runBlocking { add(remote) } }
                    assertTrue(refused.message!!.contains(AdvancedSetting.LARGEST_REQUEST))
                }
                assertFalse(seen.any { it.startsWith("load.") })
            }
    }

    @Test fun aWebServersOwnLimitIsAKnownRefusal() {
        listOf<suspend (RTorrentRemote) -> Unit>({ it.loadStoppedTorrentBytes(torrent(25_000), "/srv") },
            { it.loadStartedTorrentBytes(torrent(25_000), "/srv") }).forEach { add ->
            val seen = methods(5_000_000, webServerLimit = true) { remote ->
                val refused = assertThrows(RTorrentRequestTooLargeException::class.java) { runBlocking { add(remote) } }
                assertTrue(refused.message!!.contains("web server"))
            }
            assertEquals(1, seen.count { it.startsWith("load.") })
        }
    }

    @Test fun aHigherLimitOrNoReportStillSendsOnce() = listOf(5_000_000L, null).forEach { limit ->
        assertEquals(1, methods(limit) { it.loadStoppedTorrentBytes(torrent(25_000), "/srv") }.count { it == "load.raw_verbose" })
    }

    @Test fun anOrdinaryFileIsNotAskedAbout() =
        assertFalse("network.xmlrpc.size_limit" in methods(1) { it.loadStoppedTorrentBytes(torrent(10), "/srv") })

    /** Real rTorrent: refused at its default, added after the setting is raised, both read back. */
    @Test fun raisingTheLimitLetsRealRTorrentAddTheFile() {
        val url = System.getenv("CHUNKS_INTEROP_RTORRENT_URL")
        assumeTrue(url != null)
        runBlocking {
            val remote = RTorrentRemote(RemoteCredentials(url, System.getenv("CHUNKS_INTEROP_RTORRENT_USER"),
                System.getenv("CHUNKS_INTEROP_RTORRENT_PASS")))
            val client = RTorrentClientAdapter(remote)
            val setting = AdvancedSetting.rTorrent.single { it.shape is AdvancedSetting.Number && it.label == AdvancedSetting.LARGEST_REQUEST }
            val before = client.advancedValues()!!.values.getValue(setting.key)
            // Above rTorrent's default and below the 1 MiB default of a web server such as nginx.
            val file = torrent(28_000, "large-${System.nanoTime()}")
            val hash = TorrentMetainfoReader.preview(file).infoHashV1
            val place = System.getenv("CHUNKS_INTEROP_RTORRENT_PAYLOAD_DIR")
            try {
                client.setAdvanced(setting, 524_288L)
                assertThrows(RTorrentRequestTooLargeException::class.java) { runBlocking { remote.loadStoppedTorrentBytes(file, place) } }
                assertFalse(remote.listTransfers("main").any { it.hash.equals(hash, true) })
                client.setAdvanced(setting, 4_000_000L)
                assertEquals(4_000_000L, client.advancedValues()!!.values[setting.key])
                assertTrue(remote.loadStoppedTorrentBytes(file, place) is RemoteAddOutcome.VerifiedStopped)
                client.remove(hash, deleteData = false)
            } finally {
                client.setAdvanced(setting, before)
            }
        }
    }
}
