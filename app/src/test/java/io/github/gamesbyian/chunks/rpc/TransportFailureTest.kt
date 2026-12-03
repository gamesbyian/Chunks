package io.github.gamesbyian.chunks.rpc

import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsServer
import io.github.gamesbyian.chunks.RemoteProtocolConnect
import io.github.gamesbyian.chunks.rpc.TransportFailure.Stage
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NoRouteToHostException
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.KeyStore
import java.security.cert.CertPathValidatorException
import java.security.cert.CertificateException
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * F08.12 connection stage: a failed exchange says WHERE it failed (DNS, refused, timeout, TLS certificate...) without
 * carrying the underlying message, which can name a host or certificate subject. Real sockets and a real TLS server.
 */
class TransportFailureTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun eachStageIsClassifiedFromTheExceptionClassAndItsCauses() {
        assertEquals(Stage.DNS, TransportFailure.stageOf(UnknownHostException("private-box.example")))
        assertEquals(Stage.REFUSED, TransportFailure.stageOf(IOException("x", ConnectException("refused"))))
        assertEquals(Stage.TIMEOUT, TransportFailure.stageOf(SocketTimeoutException()))
        assertEquals(Stage.NO_ROUTE, TransportFailure.stageOf(NoRouteToHostException()))
        // Android's untrusted-certificate chain: handshake -> CertificateException -> CertPathValidatorException.
        assertEquals(Stage.TLS_CERTIFICATE, TransportFailure.stageOf(SSLHandshakeException("handshake").apply {
            initCause(CertificateException("Trust anchor", CertPathValidatorException("Trust anchor for certification path not found")))
        }))
        assertEquals(Stage.TLS_CERTIFICATE, TransportFailure.stageOf(SSLPeerUnverifiedException("Hostname not verified")))
        assertEquals("a TLS failure with no certificate cause", Stage.TLS, TransportFailure.stageOf(SSLException("protocol")))
        assertEquals("a reset during TLS is a TLS failure", Stage.TLS,
            TransportFailure.stageOf(SSLException("closed", java.net.SocketException("reset"))))
        assertEquals(Stage.CONNECTION_LOST, TransportFailure.stageOf(EOFException()))
        assertEquals(Stage.UNKNOWN, TransportFailure.stageOf(IOException("other")))
        assertEquals(Stage.UNKNOWN, TransportFailure.stageOf(IllegalStateException()))
        val wrapped = TransportFailure.wrap("qBittorrent connection failed", UnknownHostException("private-box.example"))
        assertEquals("qBittorrent connection failed", wrapped.message)
        assertNull("the underlying exception, and its message, is not kept", wrapped.cause)
        assertEquals(Stage.DNS, TransportFailure.stageOf(IOException("outer", wrapped)))
        assertFalse(RemoteProtocolConnect.explain(wrapped).contains("private-box"))
    }

    private fun closedPort(): Int = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }

    @Test fun aClosedPortIsReportedAsRefusedByEveryProtocolClient(): Unit = runBlocking {
        val port = closedPort()
        val credentials = RemoteCredentials("http://127.0.0.1:$port/", "user", "secret-password")
        val clients = listOf(QBittorrentClient(credentials), TransmissionClient(
            RemoteCredentials("http://127.0.0.1:$port/transmission/rpc", "user", "secret-password")),
            DelugeClient(RemoteCredentials("http://127.0.0.1:$port/json", "", "secret-password"), "unselected"))
        for (client in clients) {
            val failure = runCatching { client.torrents() }.exceptionOrNull()
            assertEquals("${client.kind}: $failure", Stage.REFUSED, TransportFailure.stageOf(requireNotNull(failure)))
            val text = RemoteProtocolConnect.explain(failure)
            assertTrue(text, text.startsWith("The host was found but did not accept the connection on that port."))
            assertFalse("no address or credential in the explanation", text.contains("127.0.0.1") ||
                text.contains("$port") || text.contains("secret"))
            assertEquals(Stage.REFUSED.explanation, io.github.gamesbyian.chunks.readableFailure(failure as Exception))
        }
        // The read-only connection probes classify the same way.
        val probes = listOf<suspend () -> Unit>(
            { QBittorrentReadOnlyRpc(credentials).inspect() },
            { TransmissionReadOnlyRpc(RemoteCredentials("http://127.0.0.1:$port/transmission/rpc", "u", "p")).inspect() },
            { DelugeReadOnlyRpc(RemoteCredentials("http://127.0.0.1:$port/json", "", "p"), "unselected").inspect() })
        for ((index, probe) in probes.withIndex()) {
            val failure = runCatching { probe() }.exceptionOrNull()
            assertEquals("probe $index: $failure", Stage.REFUSED, TransportFailure.stageOf(requireNotNull(failure)))
            assertTrue("probe $index: $failure", failure is TransportFailure)
        }
    }

    @Test fun rTorrentConnectionAdviceLeadsWithTheStageFromARealTransport(): Unit = runBlocking {
        val port = closedPort()
        var probes = 0
        val failure = runCatching {
            RemoteSmartConnect.connect("http://127.0.0.1:$port/RPC2", "user", "secret-password") {
                probes++; RTorrentRemote(it).call("system.client_version")
            }
        }.exceptionOrNull() as RemoteSmartConnect.ConnectionFailed
        assertEquals(RemoteSmartConnect.Category.NETWORK, failure.category)
        assertEquals(Stage.REFUSED, failure.stage)
        assertEquals("discovery stops at the first unreachable address", 1, probes)
        val advice = RemoteSmartConnect.repairAdvice(failure, "http://127.0.0.1:$port/RPC2")
        assertEquals(Stage.REFUSED.explanation, advice.first())
        assertTrue("the generic advice remains", advice.size > 1)
        // An unclassified failure and a non-transport category add nothing.
        assertNull(RemoteSmartConnect.ConnectionFailed(RemoteSmartConnect.Category.NETWORK, 1).stage)
        assertEquals(RemoteSmartConnect.repairAdvice(RemoteSmartConnect.ConnectionFailed(
                RemoteSmartConnect.Category.AUTH, 1), "x"),
            RemoteSmartConnect.repairAdvice(RemoteSmartConnect.ConnectionFailed(
                RemoteSmartConnect.Category.AUTH, 1, stage = Stage.DNS), "x"))
    }

    @Test fun aHostThatNeverAnswersIsReportedAsATimeout(): Unit = runBlocking {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { silent ->
            val accepted = ArrayList<java.net.Socket>()
            val acceptor = Thread { runCatching { while (true) accepted += silent.accept() } }.apply { isDaemon = true; start() }
            val failure = runCatching {
                QBittorrentClient(RemoteCredentials("http://127.0.0.1:${silent.localPort}/", "user", "pw")).torrents()
            }.exceptionOrNull()
            assertEquals("$failure", Stage.TIMEOUT, TransportFailure.stageOf(requireNotNull(failure)))
            accepted.forEach { it.close() }
            acceptor.interrupt()
        }
    }

    @Test fun anUntrustedCertificateIsReportedAsATlsCertificateFailureWithoutFallback(): Unit = runBlocking {
        val store = File(temp.root, "self-signed.p12")
        val keytool = File(System.getProperty("java.home"), "bin/keytool").path
        val made = ProcessBuilder(keytool, "-genkeypair", "-alias", "s", "-keyalg", "RSA", "-keysize", "2048",
            "-dname", "CN=untrusted.test", "-validity", "2", "-storetype", "PKCS12", "-keystore", store.path,
            "-storepass", "changeit", "-keypass", "changeit").redirectErrorStream(true).start()
        assertEquals(0, made.waitFor())
        val keys = KeyStore.getInstance("PKCS12").apply { store.inputStream().use { load(it, "changeit".toCharArray()) } }
        val context = SSLContext.getInstance("TLS").apply {
            init(KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
                init(keys, "changeit".toCharArray()) }.keyManagers, null, null)
        }
        var plaintextRequests = 0
        val server = HttpsServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0).apply {
            httpsConfigurator = HttpsConfigurator(context)
            createContext("/") { exchange -> plaintextRequests++; exchange.sendResponseHeaders(200, -1); exchange.close() }
            start()
        }
        try {
            val failure = runCatching {
                QBittorrentClient(RemoteCredentials("https://127.0.0.1:${server.address.port}/", "user", "pw")).torrents()
            }.exceptionOrNull()
            assertEquals("$failure", Stage.TLS_CERTIFICATE, TransportFailure.stageOf(requireNotNull(failure)))
            assertEquals("no request ever reached the untrusted server", 0, plaintextRequests)
            assertTrue(RemoteProtocolConnect.explain(failure).contains("does not fall back to an insecure connection"))
            val rTorrent = runCatching {
                RemoteSmartConnect.connect("https://127.0.0.1:${server.address.port}/RPC2", "user", "pw") {
                    RTorrentRemote(it).call("system.client_version")
                }
            }.exceptionOrNull() as RemoteSmartConnect.ConnectionFailed
            assertEquals(RemoteSmartConnect.Category.TLS, rTorrent.category)
            assertEquals(Stage.TLS_CERTIFICATE, rTorrent.stage)
            assertEquals(0, plaintextRequests)
        } finally { server.stop(0) }
    }
}
