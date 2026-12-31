package io.github.gamesbyian.chunks.rpc

import com.sun.net.httpserver.HttpServer
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class Aria2HttpTransportTest {
    @Test fun cancellingTheHeldReplyJoinsItsSocketAndNeverRepeatsTheCommand() = runBlocking {
        val server = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val requests = AtomicInteger()
        val baseline = ClientRpcHttp.inFlight
        server.createContext("/jsonrpc") { exchange ->
            exchange.use {
                requests.incrementAndGet()
                it.requestBody.use { body -> body.readBytes() }
                entered.countDown()
                release.await(10, TimeUnit.SECONDS)
                it.sendResponseHeaders(400, -1)
            }
        }
        server.start()
        val endpoint = URI.create("http://127.0.0.1:${server.address.port}/jsonrpc")
        try {
            val request = launch { Aria2Rpc.HttpWire.exchange(endpoint, "{}".encodeToByteArray()) }
            assertTrue(withContext(Dispatchers.IO) { entered.await(5, TimeUnit.SECONDS) })
            withTimeout(2_000) { request.cancelAndJoin() }
            assertEquals(baseline, ClientRpcHttp.inFlight)
            assertEquals(1, requests.get())
        } finally {
            release.countDown()
            server.stop(0)
        }
    }

    @Test fun anHttpErrorKeepsTheAria2Envelope() = runBlocking {
        val server = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)
        val json = """{"jsonrpc":"2.0","error":{"code":1},"id":"fixture"}"""
        server.createContext("/jsonrpc") { exchange ->
            exchange.use {
                it.requestBody.use { body -> body.readBytes() }
                val bytes = json.encodeToByteArray()
                it.sendResponseHeaders(400, bytes.size.toLong())
                it.responseBody.use { body -> body.write(bytes) }
            }
        }
        server.start()
        try {
            val endpoint = URI.create("http://127.0.0.1:${server.address.port}/jsonrpc")
            val reply = Aria2Rpc.HttpWire.exchange(endpoint, "{}".encodeToByteArray())
            assertEquals(400, reply.status)
            assertEquals(json, reply.body)
        } finally { server.stop(0) }
    }
}
