package io.github.gamesbyian.chunks.rpc

import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsServer
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.security.KeyStore
import java.security.cert.X509Certificate
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ScopedTransmissionHeadersTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun validatesTheAllowedFieldsAndTheirExactScope() {
        val endpoint = "https://host.example/alice/rpc"
        fun headers(vararg fields: Pair<String, String>) = ScopedTransmissionHeaders.of(endpoint, "alice", fields.toList())
        assertNull(headers("Authorization" to "value"))
        assertNull(headers("X-HTTP-Method-Override" to "GET"))
        assertNull(headers("Host" to "another.example"))
        assertNull(headers("X-API-Key" to "value\r\nInjected: yes"))
        assertNull(headers("X-API-Key" to "a", "x-api-key" to "b"))
        assertNull(headers("CF-Access-Client-Id" to "id-without-secret"))
        assertNull(headers("X-API-Key" to "x".repeat(513)))
        assertNull(ScopedTransmissionHeaders.of("http://127.0.0.1/rpc", "alice", listOf("X-API-Key" to "value")))
        assertFalse(headers("X-API-Key" to "fixture-secret").toString().contains("fixture-secret"))
    }

    @Test fun httpsRequiresTheProxyTokenForReadsAndWritesAndNeverForwardsToAnotherMount() = runBlocking {
        val key = File(temp.root, "localhost.p12")
        val keytool = File(System.getProperty("java.home"), "bin/keytool").path
        val process = ProcessBuilder(keytool, "-genkeypair", "-alias", "fixture", "-keyalg", "RSA", "-keysize", "2048",
            "-dname", "CN=127.0.0.1", "-ext", "SAN=ip:127.0.0.1", "-validity", "2",
            "-storetype", "PKCS12", "-keystore", key.path, "-storepass", "changeit", "-keypass", "changeit")
            .redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().use { it.readText() }
        assertEquals(output, 0, process.waitFor())
        val password = "changeit".toCharArray()
        val keys = KeyStore.getInstance("PKCS12").apply { key.inputStream().use { load(it, password) } }
        val tls = SSLContext.getInstance("TLS").apply {
            init(KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).run { init(keys, password); keyManagers }, null, null)
        }
        val address = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
        val requests = AtomicInteger()
        val starts = AtomicInteger()
        val outside = AtomicInteger()
        val redirect = AtomicBoolean()
        val server = HttpsServer.create(InetSocketAddress(address, 0), 0).apply {
            httpsConfigurator = HttpsConfigurator(tls)
            createContext("/account/rpc") { request ->
                request.use {
                    requests.incrementAndGet()
                    val method = JSONObject(request.requestBody.bufferedReader().readText()).getString("method")
                    when {
                        request.requestHeaders.getFirst("X-API-Key") != "fixture-secret" -> request.sendResponseHeaders(403, -1)
                        redirect.get() -> {
                            request.responseHeaders.set("Location", "/other/rpc")
                            request.sendResponseHeaders(307, -1)
                        }
                        else -> {
                            if (method == "torrent-start") starts.incrementAndGet()
                            val body = """{"result":"success","arguments":{"version":"4.0.6","download-dir":"/data"}}""".toByteArray()
                            request.sendResponseHeaders(200, body.size.toLong())
                            request.responseBody.write(body)
                        }
                    }
                }
            }
            createContext("/other/rpc") { request ->
                request.use { outside.incrementAndGet(); request.sendResponseHeaders(500, -1) }
            }
            start()
        }
        val previous = ClientTrusts.source
        try {
            val endpoint = "https://127.0.0.1:${server.address.port}/account/rpc"
            val certificate = keys.getCertificate("fixture") as X509Certificate
            val account = ClientAccount.of(endpoint, "alice")
            val pin = ClientTrust.pinned(listOf(ClientTrust.certificateDigest(certificate)))
            ClientTrusts.source = ClientTrustSource {
                if (it == account) ClientTrustLookup.Saved(pin) else ClientTrustLookup.None
            }
            val ordinary = RemoteCredentials(endpoint, "alice", "fixture-login")
            val scoped = requireNotNull(ScopedTransmissionHeaders.of(endpoint, "alice", listOf("X-API-Key" to "fixture-secret")))
            val secured = ordinary.copy(transmissionHeaders = scoped)
            assertTrue(runCatching { TransmissionClient(ordinary).session() }.isFailure)
            val wrong = ScopedTransmissionHeaders.of(endpoint, "alice", listOf("X-API-Key" to "wrong"))
            assertTrue(runCatching { TransmissionClient(ordinary.copy(transmissionHeaders = wrong)).session() }.isFailure)
            val client = TransmissionClient(secured)
            assertEquals("4.0.6", client.session().version)
            client.setStarted("b".repeat(40), true)
            assertEquals(1, starts.get())
            val before = requests.get()
            assertTrue(runCatching { TransmissionClient(secured.copy(username = "other")).session() }.isFailure)
            assertEquals(before, requests.get())
            assertTrue(runCatching { TransmissionClient(secured.copy(endpoint = endpoint.replace("/account/", "/other/"))).session() }.isFailure)
            redirect.set(true)
            assertTrue(runCatching { client.session() }.isFailure)
            assertEquals(0, outside.get())
        } finally {
            ClientTrusts.source = previous
            server.stop(0)
        }
    }
}
