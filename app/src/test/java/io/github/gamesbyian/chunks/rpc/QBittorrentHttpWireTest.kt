package io.github.gamesbyian.chunks.rpc

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.net.URI
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class QBittorrentHttpWireTest {
    @Test fun cancellingAnExactGetClosesItsWorkerWithoutReplay() = runBlocking {
        val entered = CompletableDeferred<List<String?>>()
        val release = CountDownLatch(1)
        val requests = AtomicInteger()
        val workers = Executors.newCachedThreadPool()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            executor = workers
            createContext("/exact/api/v2/torrents/info") { request ->
                try {
                    requests.incrementAndGet()
                    request.sendResponseHeaders(200, 4)
                    request.responseBody.write(1)
                    request.responseBody.flush()
                    entered.complete(listOf(request.requestMethod, request.requestURI.rawQuery,
                        request.requestHeaders.getFirst("Cookie"), request.requestHeaders.getFirst("Origin"),
                        request.requestHeaders.getFirst("Referer")))
                    release.await(10, TimeUnit.SECONDS)
                } finally {
                    request.close()
                }
            }
            start()
        }
        try {
            val origin = "http://127.0.0.1:${server.address.port}"
            val uri = URI("$origin/exact/api/v2/torrents/info?category=New%20folder")
            val call = launch {
                QBittorrentReadOnlyRpc.HttpWire.exchange(
                    QBittorrentReadOnlyRpc.Request(uri, "GET", null, origin, "SID=fixture-session"))
            }
            assertEquals(listOf("GET", "category=New%20folder", "SID=fixture-session", null, null),
                withTimeout(5_000) { entered.await() })
            withTimeout(5_000) { call.cancelAndJoin() }
            assertTrue(call.isCancelled)
            assertEquals(0, ClientRpcHttp.inFlight)
            assertEquals(1, requests.get())
        } finally {
            release.countDown()
            server.stop(0)
            workers.shutdownNow()
        }
    }

    @Test fun readKeepsExactBytesAndDoesNotFollowRedirectOrRetryAfter() = runBlocking {
        val payload = byteArrayOf(0, -1, 65, 13)
        val busy = AtomicInteger()
        val unexpected = AtomicInteger()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/export") { request ->
                request.responseHeaders.add("Set-Cookie", "SID=fixture-session")
                request.sendResponseHeaders(200, payload.size.toLong())
                request.responseBody.use { it.write(payload) }
            }
            createContext("/busy") { request ->
                busy.incrementAndGet()
                request.responseHeaders.add("Retry-After", "0")
                request.sendResponseHeaders(503, -1)
                request.close()
            }
            createContext("/redirect") { request ->
                request.responseHeaders.add("Location", "/unreviewed")
                request.sendResponseHeaders(302, -1)
                request.close()
            }
            createContext("/unreviewed") { request ->
                unexpected.incrementAndGet()
                request.sendResponseHeaders(200, -1)
                request.close()
            }
            start()
        }
        try {
            val origin = "http://127.0.0.1:${server.address.port}"
            suspend fun read(path: String) = QBittorrentReadOnlyRpc.HttpWire.exchange(
                QBittorrentReadOnlyRpc.Request(URI("$origin/$path"), "GET", null, origin, null, maxResponseBytes = payload.size))
            val export = read("export")
            assertArrayEquals(payload, export.raw)
            assertEquals(listOf("SID=fixture-session"), export.header("Set-Cookie"))
            assertEquals(503, read("busy").status)
            assertEquals(302, read("redirect").status)
            assertEquals(1, busy.get())
            assertEquals(0, unexpected.get())
        } finally {
            server.stop(0)
        }
    }
}
