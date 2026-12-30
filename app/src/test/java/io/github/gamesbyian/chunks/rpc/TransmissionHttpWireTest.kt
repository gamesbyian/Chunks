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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TransmissionHttpWireTest {
    private val authorization = "Basic Zml4dHVyZTpmaXh0dXJl"
    private val session = "fixture-session"
    private val payload = """{"method":"torrent-start","arguments":{"ids":["1"]}}"""

    @Test fun cancellingTheDispatchedPostRetiresItsSocketWithoutReplay() = runBlocking {
        val entered = CompletableDeferred<List<String?>>()
        val release = CountDownLatch(1)
        val seen = AtomicInteger()
        val workers = Executors.newCachedThreadPool()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            executor = workers
            createContext("/exact/rpc") { request ->
                try {
                    seen.incrementAndGet()
                    entered.complete(listOf(request.requestMethod, request.requestURI.rawPath,
                        request.requestHeaders.getFirst("Authorization"), request.requestHeaders.getFirst("X-Transmission-Session-Id"),
                        request.requestBody.use { body -> body.bufferedReader().readText() }))
                    release.await(10, TimeUnit.SECONDS)
                    // An already accepted request may execute after the client cancels.
                } finally {
                    request.close()
                }
            }
            start()
        }
        try {
            val endpoint = URI("http://127.0.0.1:" + server.address.port + "/exact/rpc")
            val call = launch {
                TransmissionReadOnlyRpc.HttpWire.exchange(
                    TransmissionReadOnlyRpc.Request(endpoint, payload.toByteArray(), authorization, session))
            }
            assertEquals(listOf("POST", "/exact/rpc", authorization, session, payload),
                withTimeout(5_000) { entered.await() })
            withTimeout(5_000) { call.cancelAndJoin() }
            assertTrue(call.isCancelled)
            assertEquals(0, ClientJsonPost.inFlight)
            assertEquals(1, seen.get())
        } finally {
            release.countDown()
            server.stop(0)
            workers.shutdownNow()
        }
    }
}
