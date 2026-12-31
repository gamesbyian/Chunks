package io.github.gamesbyian.chunks

import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ApplicationProvider
import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsServer
import io.github.gamesbyian.chunks.rpc.Aria2Rpc
import io.github.gamesbyian.chunks.rpc.BiglyBtRpc
import io.github.gamesbyian.chunks.rpc.BitCometInventory
import io.github.gamesbyian.chunks.rpc.ClientAccount
import io.github.gamesbyian.chunks.rpc.ClientTrust
import io.github.gamesbyian.chunks.rpc.ClientTrustLookup
import io.github.gamesbyian.chunks.rpc.ClientTrustSource
import io.github.gamesbyian.chunks.rpc.ClientTrusts
import io.github.gamesbyian.chunks.rpc.DelugeReadOnlyRpc
import io.github.gamesbyian.chunks.rpc.QBittorrentClient
import io.github.gamesbyian.chunks.rpc.RTorrentRemote
import io.github.gamesbyian.chunks.rpc.RemoteCredentials
import io.github.gamesbyian.chunks.rpc.RuTorrentDirectoryListing
import io.github.gamesbyian.chunks.rpc.TransmissionClient
import io.github.gamesbyian.chunks.rpc.TransportFailure
import io.github.gamesbyian.chunks.rpc.TransportFailure.Stage
import java.io.File
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.security.KeyStore
import java.security.cert.X509Certificate
import java.util.Collections
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w480dp-h1800dp")
class PrivateCertificateTest {
    @get:Rule val temp = TemporaryFolder()
    @get:Rule val rule = createComposeRule()
    private val context get() = ApplicationProvider.getApplicationContext<android.content.Context>()
    private val store by lazy { PrivateCertificateStore(context) }
    private val here = "san=ip:127.0.0.1"

    @After fun clean() { store.accounts().forEach(store::remove); ClientTrusts.source = ClientTrustSource { ClientTrustLookup.None } }

    private fun keytool(vararg args: String) {
        val made = ProcessBuilder(File(System.getProperty("java.home"), "bin/keytool").path, *args,
            "-storetype", "PKCS12", "-storepass", "changeit").redirectErrorStream(true).start()
        val said = made.inputStream.bufferedReader().readText()
        assertEquals(said, 0, made.waitFor())
    }
    private fun File.keys() = KeyStore.getInstance("PKCS12").apply { inputStream().use { load(it, "changeit".toCharArray()) } }
    private fun File.shown() = keys().getCertificate("s") as X509Certificate

    private fun made(name: String, vararg ext: String, start: String = "-1d", key: Array<String> = arrayOf("-keyalg", "EC", "-groupname", "secp256r1")) =
        File(temp.root, "$name.p12").also { file -> keytool("-genkeypair", "-alias", "s", *key, "-dname", "CN=$name", "-startdate", start,
            "-validity", "3", "-keystore", file.path, *ext.flatMap { listOf("-ext", it) }.toTypedArray()) }

    /** A server certificate for [ext], issued by [ca]. */
    private fun issued(ca: File, name: String, ext: String): File {
        val server = made(name, ext)
        val request = File(temp.root, "$name.csr"); val certificate = File(temp.root, "$name.crt"); val root = File(temp.root, "$name-ca.crt")
        keytool("-certreq", "-alias", "s", "-keystore", server.path, "-file", request.path)
        keytool("-gencert", "-alias", "s", "-keystore", ca.path, "-infile", request.path, "-outfile", certificate.path, "-ext", ext, "-startdate", "-1d", "-validity", "3")
        keytool("-exportcert", "-alias", "s", "-keystore", ca.path, "-file", root.path)
        keytool("-importcert", "-noprompt", "-alias", "root", "-keystore", server.path, "-file", root.path)
        keytool("-importcert", "-noprompt", "-alias", "s", "-keystore", server.path, "-file", certificate.path)
        return server
    }

    private val asked = Collections.synchronizedList(mutableListOf<String>())

    private fun <T> serving(keys: File, port: Int = 0, relay: String? = null, use: (Int) -> T): T {
        val tls = SSLContext.getInstance("TLS").apply { init(KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
            init(keys.keys(), "changeit".toCharArray()) }.keyManagers, null, null) }
        val server = HttpsServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 0)
        server.httpsConfigurator = HttpsConfigurator(tls)
        server.createContext("/") { exchange ->
            asked += exchange.requestURI.path
            val body = exchange.requestBody.readBytes()
            if (relay == null) { exchange.sendResponseHeaders(404, -1); exchange.close(); return@createContext }
            val onward = URI(relay).toURL().openConnection() as HttpURLConnection
            onward.requestMethod = exchange.requestMethod
            for (name in listOf("Authorization", "X-Transmission-Session-Id", "Content-Type"))
                exchange.requestHeaders.getFirst(name)?.let { onward.setRequestProperty(name, it) }
            if (body.isNotEmpty()) { onward.doOutput = true; onward.outputStream.use { it.write(body) } }
            val status = onward.responseCode
            for (name in listOf("WWW-Authenticate", "X-Transmission-Session-Id", "Content-Type"))
                onward.getHeaderField(name)?.let { exchange.responseHeaders.add(name, it) }
            val reply = (if (status < 400) onward.inputStream else onward.errorStream)?.readBytes() ?: ByteArray(0)
            exchange.sendResponseHeaders(status, if (reply.isEmpty()) -1 else reply.size.toLong())
            if (reply.isNotEmpty()) exchange.responseBody.write(reply)
            exchange.close()
        }
        server.start()
        return try { use(server.address.port) } finally { server.stop(0) }
    }

    private fun account(port: Int, name: String = "user") = requireNotNull(ClientAccount.of("https://127.0.0.1:$port/x", name))
    private fun pin(certificate: X509Certificate) = ClientTrust.pinned(listOf(ClientTrust.certificateDigest(certificate)))
    private fun stage(port: Int, name: String = "user"): Stage? = runBlocking {
        runCatching { TransmissionClient(RemoteCredentials("https://127.0.0.1:$port/transmission/rpc", name, "pw")).torrents() }
            .exceptionOrNull()?.let(TransportFailure::stageOf)
    }

    @Test fun onlyTheEditedAccountsCertificateObservationIsRetired() {
        val first = account(1)
        val other = account(2)
        val trust = ClientTrust.pinned(listOf("a".repeat(64)))
        assertTrue(store.save(first, trust))
        val current = store.lookup(first)
        val record = store.record(first)
        val mark = requireNotNull(store.saveNew(other, trust))

        assertSame(current, store.lookup(first))
        assertTrue(store.removeOwn(other, mark))
        assertSame(current, store.lookup(first))
        assertEquals(record, store.record(first))

        assertTrue(store.save(first, trust))
        assertNotSame(current, store.lookup(first))
        assertEquals(record, store.record(first))
        context.getSharedPreferences("chunks_client_certificates_v1", 0).edit()
            .putInt("${first.origin}\n${first.name}", 1).commit()
        assertEquals(ClientTrustLookup.Unreadable, store.lookup(first))
        assertThrows(ClassCastException::class.java) { store.record(first) }
    }

    @Test fun everyClientUsesOnlyItsOwnAccountsChoiceAndStopsWhenItIsRemoved() = serving(made("box", here)) { port ->
        ClientTrusts.source = store
        val root = "https://127.0.0.1:$port"
        fun login(path: String, name: String = "user") = RemoteCredentials(root + path, name, "pw")
        val clients = mapOf<String, suspend () -> Any?>(
            "transmission" to { TransmissionClient(login("/transmission/rpc")).torrents() },
            "qbittorrent" to { QBittorrentClient(login("/qb/")).torrents() },
            "biglybt" to { BiglyBtRpc(login("/transmission/rpc")).inspect() },
            "deluge" to { DelugeReadOnlyRpc(login("/json", ""), "a".repeat(32)).registeredDaemonIds() },
            "aria2" to { Aria2Rpc("$root/jsonrpc", "secret").inspect() },
            "bitcomet" to { BitCometInventory.inspect(login("/")) },
            "rtorrent" to { RTorrentRemote(login("/RPC2")).call("system.client_version") },
            "rutorrent" to { RuTorrentDirectoryListing.read(URI("$root/rutorrent/plugins/httprpc/action.php"), login("/x"), "/") })
        fun reached(): Set<String> = clients.filter { (_, call) -> asked.clear(); runBlocking { runCatching { call() } }; asked.isNotEmpty() }.keys
        assertEquals("a self-signed server is refused by default", emptySet<String>(), reached())
        val shown = File(temp.root, "box.p12").shown()
        assertTrue(store.save(account(port), pin(shown)))
        assertEquals("accounts without a name keep their own choice", clients.keys - setOf("deluge", "aria2"), reached())
        assertTrue(store.save(account(port, ""), ClientTrust.pinned(listOf(ClientTrust.keyDigest(shown)))))
        assertEquals(clients.keys, reached())
        assertEquals("another account at the same server", Stage.TLS_CERTIFICATE, stage(port, "other"))
        assertTrue(store.remove(account(port))); assertTrue(store.remove(account(port, "")))
        assertEquals("a removed choice ends reused connections too", emptySet<String>(), reached())
    }

    /** The desktop runtime reports a wrong host name as a plain IOException, Android as a certificate failure. */
    private val refused = setOf(Stage.TLS_CERTIFICATE, Stage.UNKNOWN)

    @Test fun aChangedWrongNamedOrExpiredCertificateIsRefusedWithoutARequest() {
        ClientTrusts.source = store
        val port = java.net.ServerSocket(0).use { it.localPort }
        val first = made("first", here); val second = made("second", here)
        store.save(account(port), pin(first.shown()))
        serving(first, port) { stage(port) }
        assertTrue(asked.isNotEmpty()); asked.clear()
        serving(second, port) { assertEquals(Stage.TLS_CHANGED, stage(port)) }
        for (bad in listOf(made("elsewhere", "san=dns:other.test"), made("old", here, start = "-9d"))) {
            store.save(account(port), pin(bad.shown()))
            serving(bad, port) { assertTrue(bad.name, stage(port) in refused) }
        }
        context.getSharedPreferences("chunks_client_certificates_v1", 0).edit().putString("https://127.0.0.1:$port\nuser", "{").commit()
        serving(first, port) { assertEquals("a damaged choice is not ignored", Stage.TLS, stage(port)) }
        assertEquals(emptyList<String>(), asked)
    }

    @Test fun anImportedAuthorityVouchesOnlyForItsOwnCertificatesAndNames() {
        ClientTrusts.source = store
        val ca = made("ca", "bc:c=ca:true"); val other = made("other-ca", "bc:c=ca:true")
        val trust = ClientTrust.authorityFile(ca.shown().encoded)
        for ((server, expected) in listOf(issued(ca, "good", here) to null, issued(ca, "named", "san=dns:other.test") to Stage.TLS_CERTIFICATE,
            issued(other, "foreign", here) to Stage.TLS_CERTIFICATE)) serving(server) { port ->
            store.save(account(port), trust); asked.clear()
            val stage = stage(port)
            if (expected != null) assertTrue(server.name, stage in refused)
            assertEquals(server.name, expected == null, asked.isNotEmpty())
        }
        assertThrows(IllegalArgumentException::class.java) { ClientTrust.authorityFile(made("leaf", here).shown().encoded) }
        assertThrows(IllegalArgumentException::class.java) { ClientTrust.authorityFile(made("past", "bc:c=ca:true", start = "-9d").shown().encoded) }
        assertThrows(IllegalArgumentException::class.java) { ClientTrust.authorityFile("-----BEGIN PRIVATE KEY-----".toByteArray()) }
        assertThrows(IllegalArgumentException::class.java) { ClientTrust.authorityFile(ByteArray(10)) }
    }

    @Test fun aReviewSendsNoRequestAndARenewalKeepsBothUntilReplaced() {
        val now = made("now", here); val next = made("next", here)
        val port = java.net.ServerSocket(0).use { it.localPort }
        val target = account(port)
        serving(now, port) {
            val first = PrivateCertificate.review(target, pin(now.shown()), null, ClientTrusts::check)
            assertEquals(pin(now.shown()), first.trust)
            val wrong = assertThrows(Exception::class.java) { PrivateCertificate.review(target, pin(next.shown()), null, ClientTrusts::check) }
            assertTrue(PrivateCertificate.problem(wrong), PrivateCertificate.problem(wrong).contains("does not match that fingerprint"))
            val both = PrivateCertificate.review(target, pin(next.shown()), first.trust, ClientTrusts::check)
            assertEquals(pin(next.shown()).pins + pin(now.shown()).pins, both.trust.pins)
            assertTrue(both.text, both.text.contains("not in use yet"))
        }
        serving(next, port) {
            val saved = ClientTrust.pinned(pin(next.shown()).pins + pin(now.shown()).pins)
            assertEquals("the old one ends", pin(next.shown()), PrivateCertificate.review(target, pin(next.shown()), saved, ClientTrusts::check).trust)
        }
        assertEquals("nothing but the handshake", emptyList<String>(), asked)
    }

    @Test fun fingerprintsAndAddressesAreReadExactly() {
        val hex = "0f".repeat(32)
        for (text in listOf(hex, hex.uppercase().chunked(2).joinToString(":"), "sha256 Fingerprint=" + hex.chunked(2).joinToString(":"),
            "sha256/" + java.util.Base64.getEncoder().encodeToString(ByteArray(32) { 15 }))) assertEquals(text, hex, ClientTrust.fingerprint(text))
        for (text in listOf("", hex.dropLast(1), hex + "0", "zz" + hex.drop(2), "sha256/AAAA")) assertNull(text, ClientTrust.fingerprint(text))
        assertEquals(ClientAccount("https://box.test:443", "a"), ClientAccount.of("Box.test/rutorrent", "a"))
        assertEquals("https://box.test:8443", ClientAccount.of("https://box.test:8443", "a")?.origin)
        for (bad in listOf("http://box.test", "https://u:p@box.test", "", "https://")) assertNull(bad, ClientAccount.of(bad, "a"))
    }

    @Test fun thePersonChecksThenAcceptsThenRemoves() {
        val hex = "0f".repeat(32)
        val store = PrivateCertificateStore.shared(context)
        val target = requireNotNull(ClientAccount.of("box.test", "me"))
        rule.setContent { PrivateCertificateForm(target, true) { _, trust -> ClientTrusts.Seen("CN=box.test", 0, trust.pins.first()) } }
        rule.onNodeWithText("Nothing saved.", substring = true).assertExists()
        rule.onNodeWithTag("$PRIVATE_CERTIFICATE_TAG.check").assertIsNotEnabled()
        rule.onNodeWithTag("$PRIVATE_CERTIFICATE_TAG.pin").performTextInput(hex)
        rule.onNodeWithTag("$PRIVATE_CERTIFICATE_TAG.check").performClick()
        rule.waitUntil(5_000) { rule.onAllNodesWithTagCount("$PRIVATE_CERTIFICATE_TAG.accept") == 1 }
        assertEquals("a check alone saves nothing", ClientTrustLookup.None, store.lookup(target))
        rule.onNodeWithTag("$PRIVATE_CERTIFICATE_TAG.accept").performClick()
        rule.waitUntil(5_000) { store.lookup(target) == ClientTrustLookup.Saved(ClientTrust.pinned(listOf(hex))) }
        rule.waitUntil(5_000) { runCatching { rule.onNodeWithText("Remove for box.test:443 (me)").assertExists() }.isSuccess }
        rule.onNodeWithText("Remove for box.test:443 (me)").performClick()
        rule.waitUntil(5_000) { store.lookup(target) == ClientTrustLookup.None }
    }

    private fun androidx.compose.ui.test.junit4.ComposeContentTestRule.onAllNodesWithTagCount(tag: String) =
        onAllNodes(androidx.compose.ui.test.hasTestTag(tag)).fetchSemanticsNodes().size

    @Test fun aRealTransmissionIsReadThroughAPinnedCertificate() {
        fun env(name: String) = System.getenv("CHUNKS_INTEROP_TRANSMISSION_$name").orEmpty()
        assumeTrue("Needs the local clients", env("URL").isNotBlank())
        ClientTrusts.source = store
        val keys = made("real", here)
        serving(keys, relay = env("URL")) { port ->
            store.save(account(port, env("USER")), pin(keys.shown()))
            val read = runBlocking { TransmissionClient(RemoteCredentials("https://127.0.0.1:$port/transmission/rpc", env("USER"), env("PASS"))).torrents() }
            println("CHUNKS_PRIVATE_CERTIFICATE: transmission=read jobs=${read.size}")
        }
    }
}
