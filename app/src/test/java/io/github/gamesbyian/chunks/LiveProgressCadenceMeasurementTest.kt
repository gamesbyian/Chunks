package io.github.gamesbyian.chunks

import androidx.compose.ui.test.junit4.v2.createComposeRule
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.github.gamesbyian.chunks.model.EnvironmentAvailability
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.EnvironmentTransferSnapshot
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import io.github.gamesbyian.chunks.rpc.DelugeClient
import io.github.gamesbyian.chunks.rpc.QBittorrentClient
import io.github.gamesbyian.chunks.rpc.RTorrentRemote
import io.github.gamesbyian.chunks.rpc.RemoteCredentials
import io.github.gamesbyian.chunks.rpc.TorrentClient
import io.github.gamesbyian.chunks.rpc.TransmissionClient
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Real adapters over real loopback HTTP, drawn in real time: how long after a client could answer the screen shows it,
 * how often, and what each client is actually asked. A download that grows by the clock stands in for the torrent.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LiveProgressCadenceMeasurementTest {
    @get:Rule val rule = createComposeRule()
    private val pool = Executors.newCachedThreadPool()
    private val servers = CopyOnWriteArrayList<HttpServer>()
    private val requests = ConcurrentHashMap<String, CopyOnWriteArrayList<String>>()
    private val active = ConcurrentHashMap<String, AtomicInteger>()
    private val overlaps = AtomicInteger()
    private val began = System.nanoTime()
    private val hashes = listOf("a".repeat(40), "b".repeat(40))
    private val size = 100_000_000L
    /** One millionth of the size for every millisecond: the drawn value itself says when it was read. */
    private fun done() = 100_000L + (System.nanoTime() - began) / 1_000_000 * 100L

    @After fun stop() { servers.forEach { it.stop(0) }; pool.shutdownNow() }

    private fun serve(name: String, latency: Long = 0, reply: (HttpExchange, String) -> String?): String {
        val seen = requests.getOrPut(name) { CopyOnWriteArrayList() }
        val busy = active.getOrPut(name) { AtomicInteger() }
        val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        server.executor = pool
        server.createContext("/") { exchange ->
            if (busy.incrementAndGet() > 1) overlaps.incrementAndGet()
            try {
                val body = exchange.requestBody.readBytes().decodeToString()
                seen += exchange.requestURI.toString() + "\n" + body
                Thread.sleep(latency)
                val answer = reply(exchange, body)
                busy.decrementAndGet()
                val bytes = answer.orEmpty().toByteArray()
                if (answer != null) exchange.sendResponseHeaders(200, if (bytes.isEmpty()) -1 else bytes.size.toLong())
                if (bytes.isNotEmpty()) exchange.responseBody.use { it.write(bytes) }
                exchange.close()
            } catch (_: java.io.IOException) { }
        }
        server.start()
        servers += server
        return "http://127.0.0.1:${server.address.port}"
    }

    private fun qbittorrent(name: String, latency: Long = 0) = QBittorrentClient(RemoteCredentials(serve(name, latency) { exchange, _ ->
        when (exchange.requestURI.path.substringAfter("/api/v2/")) {
            "auth/login" -> { exchange.responseHeaders.add("Set-Cookie", "SID=fictional-session-000123; path=/"); "Ok." }
            "torrents/info" -> hashes.joinToString(",", "[", "]") {
                """{"hash":"$it","name":"Fixture","state":"downloading","save_path":"/d","size":$size,"total_size":$size,"completed":${done()},"dlspeed":100000,"upspeed":5}""" }
            else -> "v5.1.4"
        }
    } + "/", "fixture", "disposable"))

    private fun transmission() = TransmissionClient(RemoteCredentials(serve("Transmission") { exchange, body ->
        if (exchange.requestHeaders.getFirst("X-Transmission-Session-Id") == null) {
            exchange.responseHeaders.add("X-Transmission-Session-Id", "fixture-token")
            exchange.sendResponseHeaders(409, -1)
            null
        } else when (JSONObject(body).getString("method")) {
            "torrent-get" -> """{"result":"success","arguments":{"torrents":[${hashes.withIndex().joinToString(",") { (id, hash) ->
                """{"id":${id + 1},"hashString":"$hash","name":"Fixture","status":4,"totalSize":$size,"sizeWhenDone":$size,"leftUntilDone":${size - done()},
                    "haveValid":${done()},"haveUnchecked":0,"percentDone":0.5,"rateDownload":100000,"rateUpload":5,"error":0,"errorString":"","downloadDir":"/d"}""" }}]}}"""
            else -> """{"result":"success","arguments":{"version":"4.1.5","units":{"speed-bytes":1000}}}"""
        }
    } + "/transmission/rpc", "", ""))

    private fun deluge(): DelugeClient {
        val host = "aaaa0000aaaa0000aaaa0000aaaa0000"
        val methods = """["core.get_torrents_status","core.get_torrent_status"]"""
        return DelugeClient(RemoteCredentials(serve("Deluge") { exchange, body ->
            val call = JSONObject(body)
            val result = when (call.getString("method")) {
                "auth.login" -> { exchange.responseHeaders.add("Set-Cookie", "_session_id=fakeSessionIdentifier1234567890; Path=/json"); "true" }
                "web.get_hosts" -> """[["$host","127.0.0.1",58846,"fixture"]]"""
                "web.get_host_status" -> """["$host","Connected","2.1.1"]"""
                "web.connect", "daemon.get_method_list" -> methods
                "core.get_torrents_status" -> hashes.joinToString(",", "{", "}") {
                    """"$it":{"name":"Fixture","state":"Downloading","total_size":$size,"total_wanted":$size,"total_done":${done()},
                        "download_payload_rate":100000,"upload_payload_rate":5,"save_path":"/d"}""" }
                else -> "\"2.1.1\""
            }
            """{"id":${call.getInt("id")},"error":null,"result":$result}"""
        } + "/json", "", "pw"), host)
    }

    private fun rtorrent() = RTorrentRemote(RemoteCredentials(serve("rTorrent") { _, body ->
        val fields = Regex("<name>methodName</name><value><string>(d\\.[^<]+)</string>").findAll(body).map { it.groupValues[1] }.toList()
        val asked = Regex("<value><string>([a-f0-9]{40})</string>", RegexOption.IGNORE_CASE).findAll(body).map { it.groupValues[1] }.toList()
        "<methodResponse><params><param><value><array><data>" + fields.zip(asked).joinToString("") { (field, hash) ->
            val value = when (field) {
                "d.hash" -> "<string>$hash</string>"
                "d.completed_bytes" -> "<i8>${done()}</i8>"
                "d.state" -> "<i8>1</i8>"
                "d.down.rate" -> "<i8>100000</i8>"
                else -> "<i8>5</i8>"
            }
            "<value><array><data><value>$value</value></data></array></value>"
        } + "</data></array></value></param></params></methodResponse>"
    } + "/RPC2", "", ""))

    private fun reader(client: TorrentClient) = LiveProgressReader("owner") { LiveProgressRead { wanted -> client.liveProgress(wanted).map {
        LiveNumbers(it.hash, it.completedBytes, it.downloadBytesPerSecond, it.uploadBytesPerSecond, true) } } }

    @Test fun everyClientIsDrawnAboutOnceASecondFromOneBatchedRequest() {
        val rtorrent = rtorrent()
        val readers = linkedMapOf(
            "qBittorrent" to reader(qbittorrent("qBittorrent")),
            "Transmission" to reader(transmission()),
            "Deluge" to reader(deluge()),
            "rTorrent" to LiveProgressReader("owner") { LiveProgressRead(rtorrent::readLiveProgress) },
            "Slow (700 ms)" to reader(qbittorrent("Slow (700 ms)", latency = 700)),
            "Failing" to reader(QBittorrentClient(RemoteCredentials(serve("Failing") { exchange, _ ->
                exchange.sendResponseHeaders(503, -1); null } + "/", "fixture", "disposable"))))
        val names = readers.keys.toList()
        val ids = names.mapIndexed { index, _ -> EnvironmentId("$index".repeat(64)) }
        val sources = ids.map { id -> EnvironmentTransferSnapshot(id, EnvironmentAvailability.LIVE, true, 1L, hashes.map {
            UnifiedTransferObservation(UnifiedTransferKey.of(id, it), "Name", "Name", size, 1_000, true, 1L, 0L, 1, completedPayloadBytes = 100_000L) }) }
        val drawn = names.map { mutableListOf<Pair<Long, Int>>() }
        val rereads = ConcurrentHashMap<EnvironmentId, Int>()
        rule.mainClock.autoAdvance = false
        rule.setContent {
            val shown = rememberLiveProgress(sources, ids.zip(readers.values).toMap(), RemoteInventoryRefresh.ADAPTIVE) { rereads.merge(it, 1, Int::plus) }
            shown.forEachIndexed { index, source ->
                val ppm = requireNotNull(source.transfers.first().progressPpm)
                val at = (System.nanoTime() - began) / 1_000_000
                if (drawn[index].lastOrNull()?.second != ppm) drawn[index] += at to ppm
            }
        }
        val start = System.nanoTime()
        var frame = 0L
        while (frame < 15_000) {
            val now = (System.nanoTime() - start) / 1_000_000
            if (now - frame >= 16) { rule.mainClock.advanceTimeBy(now - frame, ignoreFrameDuration = true); rule.waitForIdle(); frame = now }
            else Thread.sleep(4)
        }
        names.forEachIndexed { index, name ->
            val seen = drawn[index].drop(1)
            val gaps = seen.zipWithNext { a, b -> b.first - a.first }.sorted()
            // ppm = 1000 + milliseconds since the start, so the drawn number carries the time it was read.
            val ages = seen.map { (at, ppm) -> at - (ppm - 1_000) }.sorted()
            println("CHUNKS_LIVE_PROGRESS: $name updates=${seen.size} gap_ms_median=${gaps.getOrNull(gaps.size / 2)} gap_ms_max=${gaps.lastOrNull()} " +
                "read_to_draw_ms_median=${ages.getOrNull(ages.size / 2)} read_to_draw_ms_max=${ages.lastOrNull()} requests=${requests[name]?.size} rereads=${rereads[ids[index]] ?: 0}")
            if (index < 4) assertTrue("$name drew $gaps", seen.size >= 10 && gaps[gaps.size / 2] in 900..1_300)
        }
        assertEquals("never two requests to one client at once", 0, overlaps.get())
        assertTrue("a slow client rests twice as long as it takes", drawn[4].size in 4..8)
        assertEquals("a failing client keeps its last known value", 1, drawn[5].size)
        assertEquals(1, rereads[ids[5]])

        fun reads(name: String, word: String) = requests.getValue(name).filter { word in it }
        assertTrue(reads("qBittorrent", "torrents/info").all { "hashes=${hashes[0]}%7C${hashes[1]}" in it })
        assertEquals("one sign-in serves every read", 1, reads("qBittorrent", "auth/login").size)
        assertTrue(reads("Transmission", "torrent-get").all { hashes[0] in it && hashes[1] in it })
        assertTrue(reads("Deluge", "core.get_torrents_status").all { hashes[0] in it && hashes[1] in it })
        assertEquals(1, reads("Deluge", "auth.login").size)
        assertTrue(requests.getValue("rTorrent").all { "system.multicall" in it && hashes[0] in it.lowercase() && hashes[1] in it.lowercase() })
    }
}
