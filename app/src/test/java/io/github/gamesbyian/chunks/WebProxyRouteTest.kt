package io.github.gamesbyian.chunks

import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.UnknownHostException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class WebProxyRouteTest {
    @Test fun socksHandshakeCarriesOnlyNumericPinsAndRefusesSignInAndMalformedReplies() {
        val loopback = InetAddress.getByName("127.0.0.1")
        ServerSocket(0, 1, loopback).use { proxy ->
            proxy.soTimeout = 5000
            val config = "socks5://127.0.0.1:${proxy.localPort}\nfeeds.example=93.184.216.34"
            val route = WebProxyRoute.parse(config)
            assertEquals("SOCKS5", route.protocol)
            assertThrows(UnknownHostException::class.java) { route.resolve("other.example") }
            for (prefix in listOf("socks5h://", "socks5://user:pass@", "http://", "SOCKS4://")) {
                assertThrows(IllegalArgumentException::class.java) { WebProxyRoute.parse(config.replace("socks5://", prefix)) }
            }
            val origin = route.resolve("feeds.example").single()
            for ((mode, port) in listOf("pass" to 443, "name" to 22, "auth" to 443, "denied" to 443,
                "bad" to 443, "short" to 22)) {
                val witness = FutureTask {
                    proxy.accept().use { socket ->
                        socket.soTimeout = 5000
                        val input = java.io.DataInputStream(socket.getInputStream())
                        val out = socket.getOutputStream()
                        fun read(n: Int) = ByteArray(n).also { input.readFully(it) }
                        assertArrayEquals(byteArrayOf(5, 1, 0), read(3))
                        if (mode == "auth") out.write(byteArrayOf(5, 2))
                        else {
                            out.write(byteArrayOf(5, 0))
                            assertArrayEquals(byteArrayOf(5, 1, 0, 1, 93, -72, -40, 34,
                                (port ushr 8).toByte(), port.toByte()), read(10))
                            when (mode) {
                                "denied" -> out.write(byteArrayOf(5, 2))
                                "bad" -> out.write(byteArrayOf(5, 0, 0, 7))
                                "short" -> out.write(byteArrayOf(5, 0, 0, 1, 1))
                                else -> {
                                    val bound = if (mode == "name") byteArrayOf(3, 1, 65)
                                        else byteArrayOf(1, 127, 0, 0, 1)
                                    out.write(byteArrayOf(5, 0, 0) + bound + byteArrayOf(0, 22, 42))
                                    assertEquals(71, input.read())
                                }
                            }
                        }
                        socket.shutdownOutput()
                        assertEquals(-1, input.read())
                    }
                }
                Thread(witness).start()
                PinnedTorrentSocketFactory(setOf(origin), port, route).createSocket().use { client ->
                    client.soTimeout = 3900
                    val destination = java.net.InetSocketAddress(origin, port)
                    if (mode == "pass" || mode == "name") {
                        client.connect(destination, 5000)
                        assertEquals(3900, client.soTimeout)
                        assertEquals(42, client.getInputStream().read())
                        client.getOutputStream().write(71)
                    } else assertThrows(IOException::class.java) { client.connect(destination, 5000) }
                }
                witness.get(6, TimeUnit.SECONDS)
            }
        }
    }

    @Test fun proxySeesOnlyNumericDestinationAndRefusalCannotRetryDirect() {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { proxy ->
            proxy.soTimeout = 5000
            val config = "127.0.0.1:${proxy.localPort}\nfeeds.example=93.184.216.34"
            val route = WebProxyRoute.parse(config)
            assertThrows(UnknownHostException::class.java) { route.resolve("redirect.example") }
            assertThrows(IllegalArgumentException::class.java) {
                WebProxyRoute.parse(config.replace("93.184.216.34", "127.0.0.1"))
            }
            for (code in listOf(200, 407)) {
                val witness = FutureTask {
                    proxy.accept().use { socket ->
                        socket.soTimeout = 5000
                        val reader = socket.getInputStream().bufferedReader()
                        val lines = generateSequence { reader.readLine() }.takeWhile { it.isNotEmpty() }.toList()
                        socket.getOutputStream().write("HTTP/1.1 $code Result\r\n\r\n".toByteArray())
                        assertEquals(-1, reader.read())
                        lines
                    }
                }
                Thread(witness).start()
                if (code == 200) route.probe() else assertThrows(IOException::class.java) { route.probe() }
                assertEquals(listOf("CONNECT 93.184.216.34:443 HTTP/1.1", "Host: 93.184.216.34:443"),
                    witness.get(6, TimeUnit.SECONDS))
            }
        }
    }
}
