package io.github.gamesbyian.chunks

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsServer
import io.github.gamesbyian.chunks.discovery.FeedSubscription
import io.github.gamesbyian.chunks.discovery.FeedSubscriptionStore
import io.github.gamesbyian.chunks.model.RemoteBackendKind
import io.github.gamesbyian.chunks.rpc.ClientAccount
import io.github.gamesbyian.chunks.rpc.ClientTrust
import io.github.gamesbyian.chunks.rpc.ClientTrustLookup
import io.github.gamesbyian.chunks.rpc.ClientTrustSource
import io.github.gamesbyian.chunks.rpc.ClientTrusts
import io.github.gamesbyian.chunks.rpc.RemoteCredentials
import io.github.gamesbyian.chunks.storage.LocalOpenSsh
import java.io.File
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.nio.ByteBuffer
import java.security.KeyStore
import java.security.cert.X509Certificate
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** O087/O098: the owner-approved encrypted recovery file. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w480dp-h1800dp")
class RecoveryFileTest {
    @get:Rule val temp = TemporaryFolder()
    @get:Rule val rule = createComposeRule()
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val certificates by lazy { PrivateCertificateStore(context) }
    private val passphrase = "correct horse battery"

    private class Keys : SealingKeys {
        private var key: SecretKey? = null
        var opens = 0
            private set
        override fun encryptionKey() = key ?: SecretKeySpec(ByteArray(32) { 7 }, "AES").also { key = it }
        override fun decryptionKey() = key.also { opens++ }
        override fun erase() { key = null }
    }

    /** One device's stores. A new one after [forgetDevice] is another phone. */
    private inner class Device {
        val clientKeys = Keys()
        val clients = RememberedRemoteProfileRoster(context, clientKeys)
        val others = RememberedRemoteProtocolProfiles(context, Keys())
        val restored = RestoredServerSignIns(context, Keys())
        private val feedKeys = HashMap<String, Keys>()
        val sources = FeedSubscriptionStore(context, Keys()) { feedKeys.getOrPut(it) { Keys() } }
        val signIns = RecoverySignIns(context, clients, others, restored, sources, certificates)
    }

    private fun forgetDevice() {
        listOf(RememberedRemoteProfileRoster.PREFS, RememberedRemoteProtocolProfiles.PREFS, "chunks_restored_server_sign_ins",
            FeedSubscriptionStore.PREFS).forEach { context.getSharedPreferences(it, Context.MODE_PRIVATE).edit().clear().commit() }
        certificates.accounts().forEach(certificates::remove)
        StandingFolderDeliveries.restart(); RemoteStandingCopies.restart()
    }

    @Before fun start() { forgetDevice(); LocalFolderDeliveries.keys = Keys(); ClientTrusts.source = certificates }
    @After fun stop() { forgetDevice(); ClientTrusts.source = ClientTrustSource { ClientTrustLookup.None }
        LocalFolderDeliveries.open = { place, password -> SftpSession(place, password) } }

    private fun client(kind: RemoteBackendKind = RemoteBackendKind.TRANSMISSION, address: String = "https://box.example/transmission/rpc",
                       user: String = "alice", certificate: String? = null) =
        RecoveryFile.Client(kind, "Home box", RemoteCredentials(address, user, "p\u00e4ss\tword"), null, certificate)

    @Test fun reviewOpensTheSavedRosterOnceForEveryImportedConnection() {
        val device = Device()
        val saved = client(RemoteBackendKind.RTORRENT, "https://saved.example/RPC2", "alice")
        val other = client(RemoteBackendKind.RTORRENT, "https://saved.example/RPC2/", "bob")
        val absent = client(RemoteBackendKind.RTORRENT, "https://other.example/RPC2", "alice")
        assertTrue(device.clients.saveVerified(saved.credentials, saved.label))
        val before = device.clientKeys.opens

        val compared = device.signIns.compare(RecoveryFile.Contents(listOf(other, absent, saved), emptyList(), emptyList()))
        assertEquals(setOf(saved), compared.saved)
        assertEquals(setOf(other), compared.otherClientAtAddress)
        assertEquals(1, device.clientKeys.opens - before)
    }

    private fun contents() = RecoveryFile.Contents(
        listOf(client(), RecoveryFile.Client(RemoteBackendKind.DELUGE, "Deluge", RemoteCredentials("https://box.example/json", "", "x"), "a".repeat(32), null)),
        listOf(RecoveryFile.Server(requireNotNull(WebDavReadRoutes.route("https://dav.example/files/", "bob")), "dav secret")),
        listOf(RecoveryFile.Source("Indexer", "https://indexer.example/api", FeedSubscription.Kind.TORZNAB, "key123", null, null),
            RecoveryFile.Source("Feed", "https://feed.example/rss", FeedSubscription.Kind.FEED, null, null, RecoveryFile.Header("X-Api-Key", "abc", 9L))))

    @Test fun theFileOpensOnlyWithItsPassphraseAndHoldsNothingReadable() {
        val made = RecoveryFile.seal(contents(), passphrase)
        assertEquals(contents(), RecoveryFile.open(made, passphrase))
        val readable = String(made, Charsets.ISO_8859_1)
        for (secret in listOf("alice", "box.example", "dav", "key123", "Deluge")) assertFalse(secret, secret in readable)
        val wrong = assertThrows(RecoveryFile.Refused::class.java) { RecoveryFile.open(made, passphrase + "x") }
        assertEquals(RecoveryFile.WRONG_OR_DAMAGED, wrong.message)
        val again = RecoveryFile.seal(contents(), passphrase)
        assertFalse("a new salt and nonce each time", made.copyOf(49).contentEquals(again.copyOf(49)))
        // Composed and decomposed typing of one passphrase are the same passphrase.
        val accented = RecoveryFile.seal(contents(), "caf\u00e9 caf\u00e9 caf\u00e9")
        assertEquals(contents(), RecoveryFile.open(accented, "cafe\u0301 cafe\u0301 cafe\u0301"))
    }

    @Test fun anyChangedByteAndAnyWeakOrHugeKeyWorkIsRefused() {
        val made = RecoveryFile.seal(contents(), passphrase)
        fun changed(at: Int) = made.clone().also { it[at] = (it[at].toInt() xor 1).toByte() }
        for (at in listOf(0, 16, 21, 36, 37, 48, 49, made.size - 1))
            assertThrows("byte $at", RecoveryFile.Refused::class.java) { RecoveryFile.open(changed(at), passphrase) }
        fun rounds(count: Int) = made.clone().also { ByteBuffer.wrap(it).putInt(17, count) }
        for (count in listOf(1, 599_999, 5_000_001, Int.MAX_VALUE, -1)) assertEquals(RecoveryFile.NOT_RECOVERY, RecoveryFile.problem(rounds(count)))
        assertEquals("the rounds are authenticated too", RecoveryFile.WRONG_OR_DAMAGED,
            assertThrows(RecoveryFile.Refused::class.java) { RecoveryFile.open(rounds(600_001), passphrase) }.message)
        assertEquals(RecoveryFile.OTHER_VERSION, RecoveryFile.problem(made.clone().also { it[16] = 2 }))
        assertEquals(RecoveryFile.TOO_LARGE, RecoveryFile.problem(ByteArray(RecoveryFile.MAX_BYTES + 1)))
        assertEquals(RecoveryFile.NOT_RECOVERY, RecoveryFile.problem(ByteArray(0)))
        assertNull(RecoveryFile.problem(made))
    }

    @Test fun passphrasesAreLongAndTypedTwice() {
        assertNotNull(RecoveryFile.passphraseProblem("short", "short"))
        assertNotNull(RecoveryFile.passphraseProblem(passphrase, "$passphrase "))
        assertNull(RecoveryFile.passphraseProblem(passphrase, passphrase))
    }

    @Test fun onlyTheUsableSignInsOfThisDeviceAreOffered() {
        val device = Device()
        assertTrue(device.clients.saveVerified(RemoteCredentials("https://seed.example/RPC2", "carol", "pw"), "Seedbox"))
        assertTrue(device.clients.saveVerified(RemoteCredentials("http://127.0.0.1/RPC2", "carol", "pw"), "Not HTTPS"))
        val route = requireNotNull(WebDavReadRoutes.route("https://dav.example/files/", "bob"))
        assertTrue(StandingFolderDeliveries.add(context, StandingFolderDeliveries.Standing(route, null, false, false), "dav secret"))
        val cookie = DownloadSignIn("https://club.example", DownloadSignIn.Kind.COOKIE, "session", "abc")
        assertTrue(device.sources.add("Club", "https://club.example/rss", signIn = cookie) is FeedSubscriptionStore.Saved.Persisted)
        assertTrue(device.sources.add("Open", "https://open.example/rss") is FeedSubscriptionStore.Saved.Persisted)
        val found = device.signIns.available()
        assertEquals(listOf("Seedbox"), found.contents.clients.map { it.label })
        assertEquals(listOf(RecoveryFile.Server(route, "dav secret")), found.contents.servers)
        assertEquals("a web cookie stays here", listOf("Open"), found.contents.sources.map { it.label })
        assertEquals(2, found.omitted)
        assertTrue(StandingFolderDeliveries.remove(context, StandingFolderDeliveries.rules.orEmpty().single().id))
    }

    @Test fun aSavedSignInIsNeverReplacedAndAFailedOneLeavesNothing() = runBlocking {
        val device = Device()
        val here = RemoteCredentials("https://seed.example/RPC2", "carol", "the newer password")
        assertTrue(device.clients.saveVerified(here, "Mine"))
        val old = RecoveryFile.Client(RemoteBackendKind.RTORRENT, "Old", here.copy(password = "old"), null, null)
        assertEquals(RecoverySignIns.Conflict.SAVED, device.signIns.conflict(old))
        assertEquals(RecoverySignIns.Outcome(false, RecoverySignIns.ALREADY), device.signIns.restore(old))
        assertEquals(here, device.clients.list().single().credentials)
        assertEquals(RecoverySignIns.Conflict.SAME_ADDRESS, device.signIns.conflict(old.copy(credentials = here.copy(username = "dave"))))

        val pin = """{"pins":["${"ab".repeat(32)}"]}"""
        val dead = client(address = "https://127.0.0.1:9/transmission/rpc", certificate = pin)
        assertFalse(device.signIns.restore(dead).saved)
        assertTrue(device.others.list().isEmpty())
        assertEquals("the certificate choice went with it", ClientTrustLookup.None,
            certificates.lookup(requireNotNull(ClientAccount.of(dead.credentials.endpoint, "alice"))))

        val feed = contents().sources
        for (source in feed) assertTrue(device.signIns.restore(source).saved)
        for (source in feed) assertFalse(device.signIns.restore(source).saved)
        assertEquals(feed, device.signIns.available().contents.sources)
    }

    @Test fun aLateOrChangedRestoreSavesNothingAndKeepsWhatIsNewer() = runBlocking {
        val device = Device()
        assertEquals(RecoverySignIns.Outcome(false, RecoverySignIns.CLOSED), device.signIns.restore(client()) { false })
        assertEquals(RecoverySignIns.Outcome(false, RecoverySignIns.CLOSED), device.signIns.restore(contents().servers.single()) { false })
        assertEquals(RecoverySignIns.Outcome(false, RecoverySignIns.CLOSED), device.signIns.restore(contents().sources.first()) { false })
        assertTrue(device.sources.list().isEmpty())

        // The temporary certificate choice is taken back only while it is still this one's.
        val account = requireNotNull(ClientAccount.of("https://box.example/transmission/rpc", "alice"))
        val trust = ClientTrust.pinned(listOf("ab".repeat(32)))
        val mark = requireNotNull(certificates.saveNew(account, trust))
        assertNull("an existing choice is never replaced", certificates.saveNew(account, ClientTrust.pinned(listOf("cd".repeat(32)))))
        assertTrue(certificates.save(account, trust))
        assertFalse(certificates.removeOwn(account, mark))
        assertEquals(ClientTrustLookup.Saved(trust), certificates.lookup(account))
        assertTrue(certificates.remove(account))
        assertTrue(certificates.removeOwn(account, requireNotNull(certificates.saveNew(account, trust))))
        assertEquals(ClientTrustLookup.None, certificates.lookup(account))

        // Forget takes exactly the sign-in that was shown.
        val server = contents().servers.single()
        assertTrue(device.restored.add(server))
        assertFalse(device.restored.forget(server.copy(password = "older")))
        assertEquals(listOf(server), device.restored.list())
        assertTrue(device.restored.forget(server))
    }

    @Test fun aRestoredFolderSignInIsCheckedOnARealServerAndKeptEncrypted() = runBlocking {
        LocalOpenSsh(temp.newFolder("ssh")).use { ssh ->
            val folder = temp.newFolder("remote")
            LocalFolderDeliveries.open = { place, password -> SftpSession(place, password) { _, _ -> ssh.login } }
            fun server(path: String) = RecoveryFile.Server(SftpReadRoutes.encode(requireNotNull(
                io.github.gamesbyian.chunks.storage.SftpReadPlace.of("127.0.0.1:${ssh.port}", ssh.user, ssh.pin, path))), "sftp secret")
            val device = Device()
            ssh.untilReady { runBlocking { device.signIns.restore(server(folder.path)) }.takeIf { it.saved || it.text == RecoverySignIns.ALREADY } }
            assertFalse(device.signIns.restore(server(folder.path + "/missing")).saved)
            assertEquals(listOf(server(folder.path)), device.restored.list())
            assertFalse(context.getSharedPreferences("chunks_restored_server_sign_ins", 0).all.toString().contains("sftp secret"))
            assertTrue(device.restored.forget(server(folder.path)))
            assertEquals(emptyList<RecoveryFile.Server>(), device.restored.list())
        }
    }

    @Test fun aRestoredWebDavSignInIsCheckedOnARealServer() = runBlocking {
        val key = System.getenv("CHUNKS_WEBDAV_KEY").orEmpty()
        assumeTrue("Only with the disposable WebDAV process", key.isNotEmpty())
        WebDavReadRoutes.server = { io.github.gamesbyian.chunks.storage.WebDavDelivery(
            { listOf(InetAddress.getByAddress(byteArrayOf(93, 184.toByte(), 216.toByte(), 34))) }, io.github.gamesbyian.chunks.storage.WebDavLoopback()) }
        try {
            fun server(folder: String, password: String = key) = RecoveryFile.Server(
                LocalFolderDeliveries.DavRoute("https://dav.interop.example/$folder", "fixture").encode(), password)
            val device = Device()
            assertFalse(device.signIns.restore(server("collection/", "not the password")).saved)
            assertFalse(device.signIns.restore(server("collection/missing/")).saved)
            assertTrue(device.signIns.restore(server("collection/")).saved)
            assertEquals(listOf(server("collection/")), device.restored.list())
            println("CHUNKS_RECOVERY_FILE: WEBDAV moved=true wrong_password_saved=false")
        } finally { WebDavReadRoutes.server = { io.github.gamesbyian.chunks.storage.WebDavDelivery() } }
    }

    /** A real client behind HTTPS with a certificate only this person trusts moves to another device, choice included. */
    @Test fun realClientsMoveToAnotherDeviceWithTheirCertificateChoice() = runBlocking {
        val kinds = listOf(RemoteBackendKind.TRANSMISSION, RemoteBackendKind.QBITTORRENT, RemoteBackendKind.DELUGE, RemoteBackendKind.RTORRENT,
            RemoteBackendKind.ARIA2, RemoteBackendKind.BIGLYBT)
            .filter { System.getenv("CHUNKS_INTEROP_${it.name}_URL").orEmpty().isNotEmpty() }
        assumeTrue("Needs disposable clients", kinds.isNotEmpty())
        val keys = File(temp.root, "server.p12")
        val made = ProcessBuilder(File(System.getProperty("java.home"), "bin/keytool").path, "-genkeypair", "-alias", "s", "-keyalg", "EC", "-groupname",
            "secp256r1", "-dname", "CN=home", "-startdate", "-1d", "-validity", "3", "-ext", "san=ip:127.0.0.1", "-keystore", keys.path,
            "-storetype", "PKCS12", "-storepass", "changeit").redirectErrorStream(true).start()
        assertEquals(made.inputStream.bufferedReader().readText(), 0, made.waitFor())
        val store = KeyStore.getInstance("PKCS12").apply { keys.inputStream().use { load(it, "changeit".toCharArray()) } }
        val trust = ClientTrust.pinned(listOf(ClientTrust.certificateDigest(store.getCertificate("s") as X509Certificate)))
        for (kind in kinds) {
            fun env(name: String) = System.getenv("CHUNKS_INTEROP_${kind.name}_$name").orEmpty()
            val upstream = URI(env("URL"))
            relay(store, upstream) { port ->
                val credentials = RemoteCredentials("https://127.0.0.1:$port${upstream.path}", env("USER"),
                    env(if (kind == RemoteBackendKind.ARIA2) "SECRET" else "PASS"))
                val account = requireNotNull(ClientAccount.of(credentials.endpoint, credentials.username))
                val daemon = if (kind == RemoteBackendKind.DELUGE) runBlocking { certificates.save(account, trust); RemoteProtocolConnect.resolveDelugeDaemon(credentials, "") } else null
                forgetDevice()
                val old = Device()
                val first = RecoveryFile.Client(kind, "My ${kind.name}", credentials, daemon, null)
                assertFalse("not trusted without the choice", runBlocking { old.signIns.restore(first) }.saved)
                assertTrue(certificates.save(account, trust))
                assertEquals(RecoverySignIns.Outcome(true, "Signed in and saved."), runBlocking { old.signIns.restore(first.copy(certificate = certificates.record(account))) })
                val file = RecoveryFile.seal(old.signIns.available().contents, passphrase)

                forgetDevice()
                val phone = Device()
                assertTrue(phone.signIns.available().contents.isEmpty)
                val opened = RecoveryFile.open(file, passphrase).clients.single()
                val refused = runBlocking { phone.signIns.restore(opened.copy(credentials = credentials.copy(password = "wrong"))) }
                assertFalse(refused.saved)
                assertEquals(ClientTrustLookup.None, certificates.lookup(account))
                assertEquals(RecoverySignIns.Outcome(true, "Signed in and saved."), runBlocking { phone.signIns.restore(opened) })
                assertEquals(opened, phone.signIns.available().contents.clients.single())
                assertEquals(ClientTrustLookup.Saved(trust), certificates.lookup(account))
                println("CHUNKS_RECOVERY_FILE: $kind moved=true wrong_password_saved=false certificate_choice=true")
            }
        }
    }

    private fun relay(keys: KeyStore, upstream: URI, use: (Int) -> Unit) {
        val tls = SSLContext.getInstance("TLS").apply { init(KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
            .apply { init(keys, "changeit".toCharArray()) }.keyManagers, null, null) }
        val server = HttpsServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)
        server.httpsConfigurator = HttpsConfigurator(tls)
        server.createContext("/") { exchange ->
            val body = exchange.requestBody.readBytes()
            val onward = upstream.resolve(exchange.requestURI.toString()).toURL().openConnection() as HttpURLConnection
            onward.instanceFollowRedirects = false
            onward.requestMethod = exchange.requestMethod
            for (name in listOf("Authorization", "X-Transmission-Session-Id", "Content-Type", "Cookie", "Accept"))
                exchange.requestHeaders.getFirst(name)?.let { onward.setRequestProperty(name, it) }
            if (body.isNotEmpty()) { onward.doOutput = true; onward.outputStream.use { it.write(body) } }
            val status = onward.responseCode
            for (name in listOf("WWW-Authenticate", "X-Transmission-Session-Id", "Content-Type", "Set-Cookie", "Content-Encoding"))
                onward.headerFields.entries.filter { it.key.equals(name, true) }.flatMap { it.value }.forEach { exchange.responseHeaders.add(name, it) }
            val reply = (if (status < 400) onward.inputStream else onward.errorStream)?.readBytes() ?: ByteArray(0)
            exchange.sendResponseHeaders(status, if (reply.isEmpty()) -1 else reply.size.toLong())
            if (reply.isNotEmpty()) exchange.responseBody.write(reply)
            exchange.close()
        }
        server.start()
        try { use(server.address.port) } finally { server.stop(0) }
    }

    @Test fun nothingIsChosenAndASavedOneCannotBe() {
        val device = Device()
        val seed = RemoteCredentials("https://seed.example/RPC2", "carol", "pw")
        assertTrue(device.clients.saveVerified(seed, "Mine"))
        val file = RecoveryFile.Contents(listOf(RecoveryFile.Client(RemoteBackendKind.RTORRENT, "Seedbox", seed, null, null)), emptyList(), contents().sources)
        var told = 0
        rule.setContent { Column(Modifier.verticalScroll(rememberScrollState())) { RecoveryReview(file, true, { told++ }, device.signIns) } }
        rule.waitUntil(10_000) { runCatching { rule.onNodeWithText("Seedbox").assertExists() }.isSuccess }
        rule.onNodeWithTag("$RECOVERY_TAG.apply").performScrollTo().assertIsNotEnabled()
        rule.onNodeWithText("Seedbox").performScrollTo().assertIsNotEnabled()
        rule.onNodeWithText(RecoverySignIns.ALREADY).assertExists()
        rule.onNodeWithText("Indexer").performScrollTo().performClick()
        rule.onNodeWithTag("$RECOVERY_TAG.apply").performScrollTo().performClick()
        rule.waitUntil(10_000) { told == 1 }
        rule.onNodeWithText("1 of 1 restored.").assertExists()
        assertEquals(listOf("Indexer"), device.sources.list().map { it.label })
        rule.onNodeWithText("Indexer").performScrollTo().assertIsNotEnabled()
    }

    @Test fun aFileOpenedForAScreenThatWasLeftRestoresNothing() {
        val device = Device()
        val file = RecoveryFile.Contents(emptyList(), emptyList(), contents().sources)
        var current = true
        rule.setContent { Column(Modifier.verticalScroll(rememberScrollState())) {
            RecoveryReview(file, true, {}, device.signIns) { current } } }
        rule.waitUntil(10_000) { runCatching { rule.onNodeWithText("Indexer").assertExists() }.isSuccess }
        rule.onNodeWithText("Indexer").performScrollTo().performClick()
        current = false
        rule.onNodeWithTag("$RECOVERY_TAG.apply").performScrollTo().performClick()
        rule.waitForIdle()
        assertTrue(device.sources.list().isEmpty())
    }
}
