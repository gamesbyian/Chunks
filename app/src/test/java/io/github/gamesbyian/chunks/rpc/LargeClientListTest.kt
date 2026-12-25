package io.github.gamesbyian.chunks.rpc

import com.sun.net.httpserver.HttpServer
import java.net.InetAddress
import java.net.InetSocketAddress
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** One loopback HTTP reply that lists 10,000 transfers with ordinary field sizes. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LargeClientListTest {
    @Test fun aListOfTenThousandTransfersIsReadInFull() = runBlocking {
        val count = 10_000
        val magnet = "magnet:?xt=urn:btih:" + "&tr=https%3A%2F%2Ftracker.example%2Fannounce".repeat(12)
        val list = (1..count).joinToString(",", "[", "]") { """{"hash":"${"%040x".format(it)}","name":"Transfer $it",
            "state":"stalledUP","size":100,"total_size":100,"completed":100,"dlspeed":0,"upspeed":4,
            "magnet_uri":"$magnet","save_path":"/srv/downloads"}""" }.toByteArray()
        assertTrue(list.size > QBittorrentReadOnlyRpc.MAX_BODY)
        val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        server.createContext("/") { exchange ->
            exchange.requestBody.readBytes()
            val login = exchange.requestURI.path.endsWith("/auth/login")
            if (login) exchange.responseHeaders.add("Set-Cookie", "SID=safeSessionIdentifier0123456789; path=/; HttpOnly")
            val body = if (login) "Ok.".toByteArray() else list
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            val rows = QBittorrentClient(RemoteCredentials("http://127.0.0.1:${server.address.port}/", "alice", "disposable")).torrents()
            assertEquals(count, rows.distinctBy { it.hash }.size)
        } finally { server.stop(0) }
    }
}
