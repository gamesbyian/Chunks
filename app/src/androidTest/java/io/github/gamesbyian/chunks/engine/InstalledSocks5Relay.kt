package io.github.gamesbyian.chunks.engine

import java.io.DataInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/**
 * A minimal SOCKS5 CONNECT relay for engine tests: no authentication or username/password, IPv4 and domain
 * targets. Outgoing relay sockets leave from [outbound], so a peer can tell proxied connections from direct ones.
 */
internal class InstalledSocks5Relay(
    listen: String,
    private val outbound: String,
    private val fixturePort: Int,
    private val user: String? = null,
    private val password: String? = null
) : AutoCloseable {
    private val server = ServerSocket().apply { reuseAddress = true; bind(InetSocketAddress(listen, 0)) }
    val port: Int get() = server.localPort
    val connects = CopyOnWriteArrayList<String>()
    val refusedAuth = java.util.concurrent.atomic.AtomicInteger()
    private val sockets = CopyOnWriteArrayList<Socket>()
    @Volatile private var open = true

    init {
        thread(isDaemon = true, name = "test-socks5") {
            while (open) {
                val client = try { server.accept() } catch (_: Exception) { break }
                sockets += client
                thread(isDaemon = true) { runCatching { handle(client) }; runCatching { client.close() } }
            }
        }
    }

    private fun handle(client: Socket) {
        val input = DataInputStream(client.getInputStream()); val output = client.getOutputStream()
        require(input.readUnsignedByte() == 5)
        val methods = ByteArray(input.readUnsignedByte()).also(input::readFully).map { it.toInt() and 255 }
        if (user != null) {
            if (2 !in methods) { output.write(byteArrayOf(5, 0xff.toByte())); return }
            output.write(byteArrayOf(5, 2))
            require(input.readUnsignedByte() == 1)
            val u = String(ByteArray(input.readUnsignedByte()).also(input::readFully))
            val p = String(ByteArray(input.readUnsignedByte()).also(input::readFully))
            if (u != user || p != password) { refusedAuth.incrementAndGet(); output.write(byteArrayOf(1, 1)); return }
            output.write(byteArrayOf(1, 0))
        } else {
            if (0 !in methods) { output.write(byteArrayOf(5, 0xff.toByte())); return }
            output.write(byteArrayOf(5, 0))
        }
        require(input.readUnsignedByte() == 5)
        val command = input.readUnsignedByte(); input.readUnsignedByte()
        val host = when (input.readUnsignedByte()) {
            1 -> InetAddress.getByAddress(ByteArray(4).also(input::readFully)).hostAddress
            3 -> String(ByteArray(input.readUnsignedByte()).also(input::readFully))
            4 -> InetAddress.getByAddress(ByteArray(16).also(input::readFully)).hostAddress
            else -> return
        }
        val port = input.readUnsignedShort()
        if (command != 1) { output.write(byteArrayOf(5, 7, 0, 1, 0, 0, 0, 0, 0, 0)); return }
        if (host != "127.0.0.2" || port != fixturePort) {
            output.write(byteArrayOf(5, 2, 0, 1, 0, 0, 0, 0, 0, 0))
            return
        }
        connects += "$host:$port"
        val target = try {
            Socket().apply { bind(InetSocketAddress(outbound, 0)); connect(InetSocketAddress(host, port), 5_000) }
        } catch (_: Exception) { output.write(byteArrayOf(5, 5, 0, 1, 0, 0, 0, 0, 0, 0)); return }
        sockets += target
        output.write(byteArrayOf(5, 0, 0, 1, 0, 0, 0, 0, 0, 0)); output.flush()
        val a = thread(isDaemon = true) { pump(client.getInputStream(), target.getOutputStream()); runCatching { target.shutdownOutput() } }
        pump(target.getInputStream(), output); runCatching { client.shutdownOutput() }
        a.join(); target.close()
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
