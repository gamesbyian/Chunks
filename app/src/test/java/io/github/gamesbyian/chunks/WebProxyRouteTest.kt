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
