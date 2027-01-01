package io.github.gamesbyian.chunks.rpc

import java.net.InetAddress
import java.net.ServerSocket
import java.net.URI
import java.util.Collections
import kotlin.concurrent.thread
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** A server or proxy that ends the connection after each reply, without saying so. */
class ClosedConnectionReadTest {
    /** Answers one request per connection; [answers] false reads the request and hangs up. */
    private class OneReply(private val version: String = "1.0", private val answers: (Int) -> Boolean) : AutoCloseable {
        private val socket = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        val seen: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val origin = "http://127.0.0.1:${socket.localPort}"
        private val server = thread(isDaemon = true) {
            while (true) {
                val client = try { socket.accept() } catch (_: java.io.IOException) { return@thread }
                client.use {
                    it.soTimeout = 5_000
                    val input = it.getInputStream().buffered()
                    val head = StringBuilder()
                    while (!head.endsWith("\r\n\r\n")) head.append(input.read().also { b -> if (b < 0) return@use }.toChar())
                    val length = Regex("(?i)content-length: (\\d+)").find(head)?.groupValues?.get(1)?.toInt() ?: 0
                    repeat(length) { input.read() }
                    seen += head.lineSequence().first().substringBefore(" HTTP")
                    if (answers(seen.size)) it.getOutputStream().write(
                        "HTTP/$version 200 OK\r\nSet-Cookie: SID=fixture-session\r\nContent-Length: 3\r\n\r\nOk.".toByteArray())
                }
            }
        }
        override fun close() { socket.close(); server.join(5_000) }
    }

    private suspend fun send(server: OneReply, method: String, path: String) = QBittorrentReadOnlyRpc.HttpWire.exchange(
        QBittorrentReadOnlyRpc.Request(URI("${server.origin}$path"), method,
            if (method == "POST") "a=b".toByteArray() else null, server.origin, null))

    @Test fun readsAfterALoginSucceedThoughEveryConnectionIsClosed(): Unit = runBlocking {
        OneReply { true }.use { server ->
            assertEquals(200, send(server, "POST", "/login").status)
            repeat(3) { assertEquals("Ok.", send(server, "GET", "/read$it").body) }
            assertEquals(listOf("POST /login", "GET /read0", "GET /read1", "GET /read2"), server.seen.toList())
        }
    }

    /** Clients that read by POST, and every write: nothing was sent on the ended connection, so each is still sent once. */
    @Test fun postsGoOnANewConnectionWhenTheKeptOneHasEnded(): Unit = runBlocking {
        for (version in listOf("1.0", "1.1")) OneReply(version) { true }.use { server ->
            repeat(4) {
                assertEquals("Ok.", send(server, "POST", "/call$it").body)
                // HTTP/1.1 promises to keep the connection; the server ends it a moment later all the same.
                if (version == "1.1") kotlinx.coroutines.delay(200)
            }
            assertEquals(List(4) { "POST /call$it" }, server.seen.toList())
        }
    }

    @Test fun aLostReplyOnANewConnectionIsReportedAndNeverRepeated(): Unit = runBlocking {
        for (method in listOf("GET", "POST")) OneReply { false }.use { server ->
            val failure = runCatching { send(server, method, "/lost") }.exceptionOrNull()
            assertTrue("$failure", failure is TransportFailure)
            assertEquals(listOf("$method /lost"), server.seen.toList())
        }
    }
}
