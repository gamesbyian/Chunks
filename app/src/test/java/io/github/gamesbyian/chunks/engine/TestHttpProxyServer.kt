package io.github.gamesbyian.chunks.engine

import java.io.BufferedInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * A minimal HTTP proxy for engine tests: `CONNECT host:port` tunnels and absolute-URI plain requests, with optional
 * Basic sign-in. Outgoing sockets leave from [outbound], so a peer or tracker can tell proxied connections from
 * direct ones. [requests] records the request line target of each accepted request.
 */
class TestHttpProxyServer(
    listen: String,
    private val outbound: String,
    private val user: String? = null,
    private val password: String? = null
) : AutoCloseable {
    private val server = ServerSocket().apply { reuseAddress = true; bind(InetSocketAddress(listen, 0)) }
    val port: Int get() = server.localPort
    val connects = CopyOnWriteArrayList<String>()
    val requests = CopyOnWriteArrayList<String>()
    val refusedAuth = AtomicInteger()
    private val sockets = CopyOnWriteArrayList<Socket>()
    @Volatile private var open = true

    init {
        thread(isDaemon = true, name = "test-http-proxy") {
            while (open) {
                val client = try { server.accept() } catch (_: Exception) { break }
                sockets += client
                thread(isDaemon = true) { runCatching { handle(client) }; runCatching { client.close() } }
            }
        }
    }

    private fun readHead(input: InputStream): List<String>? {
        val bytes = java.io.ByteArrayOutputStream()
        var last4 = 0
        while (true) {
            val b = input.read(); if (b < 0) return null
            bytes.write(b); last4 = (last4 shl 8) or b
            if (last4 == 0x0d0a0d0a) break
            if (bytes.size() > 16_384) return null
        }
        return bytes.toString(Charsets.ISO_8859_1).split("\r\n").filter { it.isNotEmpty() }
    }

    private fun handle(client: Socket) {
        val input = BufferedInputStream(client.getInputStream()); val output = client.getOutputStream()
        val head = readHead(input) ?: return
        val (method, target) = head.first().split(' ').let { it[0] to it[1] }
        if (user != null) {
            val wanted = "Basic " + Base64.getEncoder().encodeToString("$user:$password".toByteArray())
            val given = head.drop(1).firstOrNull { it.startsWith("Proxy-Authorization:", ignoreCase = true) }
                ?.substringAfter(':')?.trim()
            if (given != wanted) {
                refusedAuth.incrementAndGet()
                output.write("HTTP/1.1 407 Proxy Authentication Required\r\nProxy-Authenticate: Basic realm=\"t\"\r\nContent-Length: 0\r\n\r\n".toByteArray())
                output.flush(); return
            }
        }
        requests += "$method $target"
        if (target == "*") {
            // A question about the proxy itself: answered here, nothing is connected upstream.
            output.write("HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n".toByteArray()); output.flush(); return
        }
        if (method == "CONNECT") {
            val host = target.substringBeforeLast(':').removePrefix("[").removeSuffix("]")
            val port = target.substringAfterLast(':').toInt()
            connects += "$host:$port"
            val upstream = try {
                Socket().apply { bind(InetSocketAddress(outbound, 0)); connect(InetSocketAddress(host, port), 5_000) }
            } catch (_: Exception) { output.write("HTTP/1.1 502 Bad Gateway\r\n\r\n".toByteArray()); return }
            sockets += upstream
            output.write("HTTP/1.1 200 Connection established\r\n\r\n".toByteArray()); output.flush()
            relay(input, output, upstream)
        } else {
            val uri = URI(target)
            val upstream = try {
                Socket().apply { bind(InetSocketAddress(outbound, 0)); connect(InetSocketAddress(uri.host, if (uri.port > 0) uri.port else 80), 5_000) }
            } catch (_: Exception) { output.write("HTTP/1.1 502 Bad Gateway\r\n\r\n".toByteArray()); return }
            sockets += upstream
            val path = (uri.rawPath ?: "/") + (uri.rawQuery?.let { "?$it" } ?: "")
            val headers = head.drop(1).filterNot { it.startsWith("Proxy-", ignoreCase = true) || it.startsWith("Connection:", ignoreCase = true) }
            upstream.getOutputStream().write(("$method $path HTTP/1.1\r\n" + headers.joinToString("") { "$it\r\n" } +
                "Connection: close\r\n\r\n").toByteArray(Charsets.ISO_8859_1))
            upstream.getOutputStream().flush()
            relay(input, output, upstream)
        }
    }

    private fun relay(input: InputStream, output: OutputStream, upstream: Socket) {
        val a = thread(isDaemon = true) { pump(input, upstream.getOutputStream()); runCatching { upstream.shutdownOutput() } }
        pump(upstream.getInputStream(), output)
        a.join(2_000); upstream.close()
    }

    private fun pump(from: InputStream, to: OutputStream) {
        val buffer = ByteArray(16 * 1024)
        try { while (true) { val n = from.read(buffer); if (n < 0) break; to.write(buffer, 0, n); to.flush() } } catch (_: Exception) { }
    }

    override fun close() {
        open = false
        runCatching { server.close() }
        sockets.forEach { runCatching { it.close() } }
    }
}
