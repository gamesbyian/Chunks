package io.github.gamesbyian.chunks

import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.gamesbyian.chunks.rpc.ClientAccount
import io.github.gamesbyian.chunks.rpc.ClientRoute
import io.github.gamesbyian.chunks.rpc.ClientRouteLookup
import io.github.gamesbyian.chunks.rpc.ClientRouteSource
import io.github.gamesbyian.chunks.rpc.ClientTrust
import io.github.gamesbyian.chunks.rpc.ClientTrustLookup
import io.github.gamesbyian.chunks.rpc.ClientTrustSource
import io.github.gamesbyian.chunks.rpc.ClientTrusts
import io.github.gamesbyian.chunks.rpc.ProxySignIn
import io.github.gamesbyian.chunks.rpc.ProxySignInLookup
import io.github.gamesbyian.chunks.rpc.ProxySignInSource
import io.github.gamesbyian.chunks.rpc.ProxySignIns
import io.github.gamesbyian.chunks.rpc.RemoteCredentials
import io.github.gamesbyian.chunks.rpc.TransmissionClient
import java.io.IOException
import java.net.Authenticator
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.KeyStore
import java.security.cert.X509Certificate
import java.util.Base64
import java.util.Collections
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import kotlin.concurrent.thread
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** O072 on Android, whose own HTTP stack makes the tunnel: a remote client is reached through its proxy and never around it. */
@RunWith(AndroidJUnit4::class)
class InstalledClientProxyTest {
    /** A throwaway certificate for 127.0.0.1 made for this test; its key protects nothing. */
    private val keys = KeyStore.getInstance("PKCS12").apply { load(Base64.getDecoder().decode(KEYS).inputStream(), "changeit".toCharArray()) }
    private val trust = ClientTrust.pinned(listOf(ClientTrust.certificateDigest(keys.getCertificate("s") as X509Certificate)))
    private val asked = Collections.synchronizedList(mutableListOf<String>())

    /** Answers every request with 404 and keeps its first line. */
    private fun <T> serving(use: (Int) -> T): T {
        val tls = SSLContext.getInstance("TLS").apply { init(KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
            .apply { init(keys, "changeit".toCharArray()) }.keyManagers, null, null) }
        val server = tls.serverSocketFactory.createServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        thread(isDaemon = true) { while (true) { val client = try { server.accept() } catch (_: IOException) { break }
            thread(isDaemon = true) { client.use { try {
                val head = StringBuilder()
                while (!head.endsWith("\r\n\r\n")) { val next = it.getInputStream().read(); if (next < 0) return@use; head.append(next.toChar()) }
                asked += head.toString()
                it.getOutputStream().apply { write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray()); flush() }
            } catch (_: IOException) { } } } } }
        return try { use(server.localPort) } finally { server.close() }
    }

    @Test fun aServerWithAProxyIsReachedOnlyThroughItOnAndroid() {
        val source = ClientTrusts.source; val routes = ClientTrusts.routes
        try {
            for (socks in listOf(false, true)) TunnelProxy(socks).use { proxy -> serving { port ->
                val account = requireNotNull(ClientAccount.of("https://127.0.0.1:$port/x", "user"))
                ClientTrusts.source = ClientTrustSource { ClientTrustLookup.Saved(trust) }
                val route = requireNotNull(ClientRoute.parse("${if (socks) "socks5" else "http"}://127.0.0.1:${proxy.port}"))
                fun ask() = runBlocking { runCatching {
                    TransmissionClient(RemoteCredentials("https://127.0.0.1:$port/transmission/rpc", "user", "secret-pw")).torrents() } }

                asked.clear()
                assertEquals("CN=proxied-server", ClientTrusts.check(account, route))
                assertTrue("a check sends no request", asked.isEmpty())
                assertEquals(listOf(port), proxy.targets.toList())

                ClientTrusts.routes = ClientRouteSource { if (it == account.origin) ClientRouteLookup.Saved(route) else ClientRouteLookup.None }
                ask()
                assertTrue("the request arrived", asked.isNotEmpty())
                assertTrue("through the proxy", proxy.targets.size > 1 && proxy.targets.all { it == port })
                assertTrue("without the login", proxy.heard.none { "authorization" in it.lowercase() || "secret" in it || "transmission" in it })

                // Neither a refusing, a missing nor an unreadable proxy falls back to a direct connection.
                TunnelProxy(socks, refuse = true).use { closed ->
                    asked.clear()
                    val blocked = route.copy(port = closed.port)
                    ClientTrusts.routes = ClientRouteSource { ClientRouteLookup.Saved(blocked) }
                    assertTrue(ask().isFailure)
                    assertTrue("the refusing proxy was asked", closed.targets.isNotEmpty())
                    closed.close()
                    assertTrue(ask().isFailure)
                    ClientTrusts.routes = ClientRouteSource { ClientRouteLookup.Unreadable }
                    assertTrue(ask().isFailure)
                    assertTrue("$asked", asked.isEmpty())
                }
            } }
        } finally {
            ClientTrusts.source = source
            ClientTrusts.routes = routes
        }
    }

    /** The platform's own stack asks for the sign-in, so this also proves that nothing but the proxy receives it. */
    @Test fun aProxySignInReachesOnlyThatProxyOnAndroid() {
        val source = ClientTrusts.source; val signIns = ProxySignIns.source
        Authenticator.setDefault(ProxySignIns.authenticator)
        try {
            ClientTrusts.source = ClientTrustSource { ClientTrustLookup.Saved(trust) }
            for (socks in listOf(false, true)) TunnelProxy(socks, login = "gate:pa ss:wörd").use { proxy -> serving { port ->
                val account = requireNotNull(ClientAccount.of("https://127.0.0.1:$port/x", "user"))
                val route = requireNotNull(ClientRoute.parse("${if (socks) "socks5" else "http"}://127.0.0.1:${proxy.port}"))
                fun saved(password: String) = ProxySignInSource {
                    if (it == route.text) ProxySignInLookup.Saved(requireNotNull(ProxySignIn.of("gate", password))) else ProxySignInLookup.None }

                ProxySignIns.source = ProxySignInSource { ProxySignInLookup.None }
                assertTrue(runCatching { ClientTrusts.check(account, route) }.isFailure)
                assertTrue("nothing was offered", proxy.logins.none { "gate" in it })
                ProxySignIns.source = ProxySignInSource { ProxySignInLookup.Unreadable }
                assertTrue(runCatching { ClientTrusts.check(account, route) }.isFailure)
                proxy.logins.clear()

                ProxySignIns.source = saved("wrong")
                assertTrue(runCatching { ClientTrusts.check(account, route) }.isFailure)
                assertTrue("a refused password is not repeated without end", proxy.logins.size in 1..8)
                assertTrue(proxy.targets.isEmpty())

                ProxySignIns.source = saved("pa ss:wörd")
                assertEquals("CN=proxied-server", ClientTrusts.check(account, route))
                assertEquals("gate:pa ss:wörd", proxy.logins.last())
                assertTrue("the server heard nothing", asked.none { "proxy-auth" in it.lowercase() })

                // A login prompt from a server, or from another proxy, is never answered.
                assertEquals(null, ProxySignIns.answer(false, false, "127.0.0.1", InetAddress.getByName("127.0.0.1"), proxy.port))
                assertEquals(null, ProxySignIns.answer(!socks, socks, "127.0.0.1", InetAddress.getByName("127.0.0.1"), proxy.port))
                assertEquals(null, ProxySignIns.answer(socks, !socks, "127.0.0.1", InetAddress.getByName("127.0.0.1"), port))
            } }
        } finally {
            Authenticator.setDefault(null)
            ClientTrusts.source = source
            ProxySignIns.source = signIns
        }
    }

    /** O088: certificate tools write notes around a PEM block, and Android 15's own reader refuses such a file. */
    @Test fun aPrivateAuthorityIsReadFromAnAnnotatedFileOnAndroid() {
        val root = io.github.gamesbyian.chunks.engine.SslTorrentFixture.ROOT
        val read = ClientTrust.authorityFile("Certificate:\n    Issuer: example\n$root\nnotes\n".toByteArray())
        assertEquals(ClientTrust.authorityFile(root.toByteArray()).authority, read.authority)
    }
}

/** A minimal proxy that only tunnels, recording each requested target and everything it was sent before the tunnel. */
private class TunnelProxy(private val socks: Boolean, private val refuse: Boolean = false, private val login: String? = null) : AutoCloseable {
    private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    val port get() = server.localPort
    val targets: MutableList<Int> = Collections.synchronizedList(mutableListOf<Int>())
    val heard: MutableList<String> = Collections.synchronizedList(mutableListOf<String>())
    /** Each name:password this proxy was given. */
    val logins: MutableList<String> = Collections.synchronizedList(mutableListOf<String>())

    init { thread(isDaemon = true) { while (true) { val client = try { server.accept() } catch (_: IOException) { break }
        thread(isDaemon = true) { client.use { try { serve(it) } catch (_: IOException) { } } } } } }

    private fun serve(client: Socket) {
        val input = client.getInputStream(); val output = client.getOutputStream()
        fun read() = input.read().also { if (it < 0) throw IOException("closed") }
        val target = if (socks) {
            check(read() == 5); val methods = List(read()) { read() }
            if (login == null) output.write(byteArrayOf(5, 0))
            else {
                if (2 !in methods) { output.write(byteArrayOf(5, -1)); return }
                output.write(byteArrayOf(5, 2)); check(read() == 1)
                fun part() = String(ByteArray(read()) { read().toByte() })
                val given = part() + ":" + part()
                logins += given
                output.write(byteArrayOf(1, if (given == login) 0 else 1))
                if (given != login) return
            }
            check(read() == 5 && read() == 1); read()
            when (read()) { 1 -> repeat(4) { read() }; 3 -> repeat(read()) { read() }; else -> repeat(16) { read() } }
            read() * 256 + read()
        } else {
            fun head() = StringBuilder().apply { while (!endsWith("\r\n\r\n")) append(read().toChar()) }.toString().also { heard += it }
            var head = head()
            while (login != null) {
                val given = Regex("Proxy-Authorization: Basic (\\S+)", RegexOption.IGNORE_CASE).find(head)?.groupValues?.get(1)
                    ?.let { String(Base64.getDecoder().decode(it)) }
                if (given != null) logins += given
                if (given == login) break
                output.write("HTTP/1.1 407 Sign in\r\nProxy-Authenticate: Basic realm=\"gate\"\r\nContent-Length: 0\r\n\r\n".toByteArray())
                output.flush()
                head = head()
            }
            head.toString().substringBefore(" HTTP/").substringAfterLast(':').toInt()
        }
        targets += target
        output.write(if (socks) byteArrayOf(5, if (refuse) 2 else 0, 0, 1, 0, 0, 0, 0, 0, 0)
            else "HTTP/1.1 ${if (refuse) "403 Forbidden" else "200 OK"}\r\n\r\n".toByteArray())
        output.flush()
        if (refuse) return
        Socket("127.0.0.1", target).use { onward ->
            val back = thread(isDaemon = true) { try { onward.getInputStream().copyTo(output) } catch (_: IOException) { }; client.close() }
            try { input.copyTo(onward.getOutputStream()) } catch (_: IOException) { }
            onward.close(); back.join(2_000)
        }
    }
    override fun close() = server.close()
}

private const val KEYS =
    "MIIDXgIBAzCCAxcGCSqGSIb3DQEHAaCCAwgEggMEMIIDADCB1QYJKoZIhvcNAQcBoIHHBIHEMIHBMIG+BgsqhkiG9w0BDAoBAqB3MHUwKQYKKo" +
    "ZIhvcNAQwBAzAbBBTINpZuAL7OlgTje6Irt16sEPVjVwIDAMNQBEhrp97N+IHTFE23vantahI99Tk95H1jKHV5ju7yy2RmwJz4e4VJic5g51lq" +
    "hs6fIprEBdCtQm5z3OnA54bPhSagmImTFOXeNHoxNjARBgkqhkiG9w0BCRQxBB4CAHMwIQYJKoZIhvcNAQkVMRQEElRpbWUgMTc5ODA2MDY2Mj" +
    "k2MzCCAiQGCSqGSIb3DQEHBqCCAhUwggIRAgEAMIICCgYJKoZIhvcNAQcBMCkGCiqGSIb3DQEMAQYwGwQUZr9qCj4Y8QL0pv9e0+D9TRXR2nUC" +
    "AwDDUICCAdCG8XdZIBqCuvdWY1XuSWDm75Smv1PKH4YshuY25Q4SIl6DUM4LWNbUVo96cR0cje0fx21bUaU+U8dfHb9E4efCrG8xJBS63BjWDn" +
    "54sS0cmJXD58vmzwj67yfb5jgy2gWGY/lsJnyZ1/E6cX6qaYzYn9pK3bMq3ru2v9UdbBQnGThu7SLioC84SlDPJJtQ4sERkamB4Vomq1p2s7FZ" +
    "stKNmzSltf3y64AUxVxx0imwsck+/KpVRrELVfI8QNEjBEZmgnKSAfXrihgFdV3AYwbqUbNw8LGx2usbBg1wuWSZtfIh4YyfhyHd8johZOqGX/" +
    "IQ6FOIGCKAcavhVEoHTkE4w5CdTvEWWCp1apkAFAk37emHgwnkSuxmKkcvjPA7Nd2x89eabYMgRLatGq6BZmyL9A/GCFk/w3fAVgJZM/M89kWR" +
    "irUW56dinIe5i7HQleF4gYMb4JM8HZ2SL41/4EVt57OuKNowXnQt43hDKHai/gdci/PY90naNn9sKDfYKj3w+SjtcdqUpcvZe/QD1JtnuJxXV3" +
    "94+rHPOddAJAWNQldmVbaSHPSodQV4l62GnlyFoGmLBPewlVjhybicLEnZKmITK/R9PfxfU5nqsSyUjzA+MCEwCQYFKw4DAhoFAAQUt4QM8NCv" +
    "wvsZZuZcSWywlbgIsfsEFMh4JMkX51JwpcQPYfPeYXZfSeJXAgMBhqA="
