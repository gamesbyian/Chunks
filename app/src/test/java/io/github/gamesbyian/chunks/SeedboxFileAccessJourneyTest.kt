package io.github.gamesbyian.chunks

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.remember
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ApplicationProvider
import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsServer
import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import io.github.gamesbyian.chunks.rpc.ClientFile
import io.github.gamesbyian.chunks.rpc.ClientFilePriority
import io.github.gamesbyian.chunks.rpc.ClientRunState
import io.github.gamesbyian.chunks.rpc.ClientTorrent
import io.github.gamesbyian.chunks.rpc.RTorrentClientAdapter
import io.github.gamesbyian.chunks.rpc.RTorrentRemote
import io.github.gamesbyian.chunks.rpc.RemoteCredentials
import io.github.gamesbyian.chunks.rpc.TorrentClient
import java.io.File
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.security.KeyStore
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import kotlin.random.Random
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h1080dp")
class SeedboxFileAccessJourneyTest {
    @get:Rule val rule = createComposeRule()
    @get:Rule val temp = TemporaryFolder()
    private val payload = Random(85).nextBytes(4 * 1024 * 1024)
    private val filename = "Clip #1.mkv"
    private val secret = "fixture-password"
    private val requests = AtomicInteger()
    private val sent = AtomicLong()

    @Test fun detectsAndSavesSeedhostThenOpensExactFileWithAuthenticatedNearEndRead() = verifyJourney(separate = false)

    @Test fun aDifferentFilePasswordStillUsesTheDerivedMapping() = verifyJourney(separate = true)

    @Test fun ultraDownloadsLinkAuthenticatesAndResumesTheOriginalFileAction() =
        verifyJourney(separate = true, ultra = true)

    @Test fun feralProtectedLinksAuthenticateAndContinueTheExactFileAction() =
        verifyJourney(separate = true, feral = true)

    @Test fun feralPublicLinksDoNotBecomeAProtectedSavedRoute() =
        verifyJourney(separate = true, feral = true, publicLinks = true)

    @Test fun unknownProviderOpensManualSetupWithoutCheckingAnyRemoteFiles() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val id = "unknown-seedbox-fixture"
        val store = RemotePathRuleStore(context)
        rule.setContent {
            ChunksTheme {
                Column {
                    val access = remember { FileAccessState() }
                    FileAccessRules(access, id, store)
                    FileAccessEditor(id, "Fixture", true, access, store, ::mappedTree,
                        System::currentTimeMillis, rememberRemotePathFolderPicker(), "this transfer",
                        suggestRoot = { "/data/torrents" }, proofs = { error("Manual setup must wait for an explicit check") },
                        login = { RemoteCredentials("https://unrecognized.example/rpc", "alice", "fixture") },
                        begin = true) { _, _, _ -> }
                }
            }
        }
        rule.waitUntil(10_000) {
            runCatching { rule.onNodeWithText("Downloads folder on the client").fetchSemanticsNode(); true }.getOrDefault(false)
        }
        rule.onNodeWithText("Verify using saved sign-in").assertDoesNotExist()
        assertTrue((store.read(id) as RemotePathRuleStore.Read.Rules).rules.isEmpty())
    }

    @Test fun revocationAfterContentProofPreventsSavingOrContinuingTheAction() =
        verifyJourney(separate = false, revokeAfterProof = true)

    private fun verifyJourney(separate: Boolean, ultra: Boolean = false, revokeAfterProof: Boolean = false,
                              feral: Boolean = false, publicLinks: Boolean = false) {
        val host = when {
            feral -> "fixture.feralhosting.com"
            ultra -> "alice.ultra-fixture.usbx.me"
            else -> "ds12345.seedhost.eu"
        }
        val endpoint = if (ultra) "https://$host/qbittorrent/" else "https://$host/alice/rutorrent/"
        val login = RemoteCredentials(endpoint, if (feral) "rutorrent" else "alice", if (separate) "rpc-only" else secret)
        val root = when {
            feral -> "/media/disk1/alice/private/rtorrent/data"
            ultra -> "/home/alice/downloads"
            else -> "/home1/alice/downloads"
        }
        val wireBase = when {
            feral -> "/alice/links/rtorrent_data"
            ultra -> "/downloads"
            else -> "/alice/downloads"
        }
        val wirePath = "$wireBase/Films/Clip%20%231.mkv"
        val id = "seedhost-shaped-fixture"
        val context = ApplicationProvider.getApplicationContext<Context>()
        val store = RemotePathRuleStore(context)
        val torrent = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request(filename,
            listOf(TorrentMetainfoBuilder.Entry(listOf(filename), payload.size.toLong()) { payload.inputStream() }),
            pieceLength = 16 * 1024))
        val row = ClientTorrent(torrent.infoHashV1, filename, ClientRunState.SEEDING, torrent.totalBytes,
            torrent.totalBytes, null, null, "$root/Films")
        val file = ClientFile(0, filename, torrent.totalBytes, torrent.totalBytes, ClientFilePriority.NORMAL)
        val client = object : TorrentClient by RTorrentClientAdapter(RTorrentRemote(login)) {
            override suspend fun torrent(hash: String) = row.takeIf { it.hash == hash }
            override suspend fun finishedFiles(hash: String) = listOf(file)
            override suspend fun metainfo(hash: String) = torrent.torrent
        }

        val resumed = AtomicInteger()
        val pauseProof = AtomicBoolean(false)
        val proofStarted = AtomicBoolean(false)
        val offline = AtomicBoolean(!separate && !revokeAfterProof)
        val current = AtomicBoolean(true)
        val server = startFixture(offline, host, wirePath, publicLinks)
        val folder = requireNotNull(SeedboxFileAccess.derive(login, "$root/Films")).folder
        val route = folder.encode()
        val originalKeys = LocalFolderDeliveries.keys
        try {
            if (ultra) LocalFolderDeliveries.keys = object : SealingKeys {
                private val key = SecretKeySpec(ByteArray(32) { it.toByte() }, "AES")
                override fun encryptionKey() = key
                override fun decryptionKey() = key
                override fun erase() = Unit
            }
            WebFolderReadRoutes.server = { server.second }
            rule.setContent {
                ChunksTheme {
                    Column {
                        val access = remember { FileAccessState() }
                        FileAccessRules(access, id, store)
                        FileAccessEditor(id, "Fixture", true, access, store, ::mappedTree,
                            System::currentTimeMillis, rememberRemotePathFolderPicker(), "this transfer",
                            suggestRoot = { row.downloadDirectory }, proofs = {
                                if (pauseProof.get()) {
                                    proofStarted.set(true)
                                    awaitCancellation()
                                }
                                FileProofs.Some(listOf(FileProof(row, torrent.torrent, listOf(file))))
                            },
                            login = {
                                // Discovery rereads the exact account after successfully verifying content.
                                if (revokeAfterProof && sent.get() > 0L) current.set(false)
                                login
                            }, begin = true, ready = { resumed.incrementAndGet() }, lease = current::get) { _, _, _ -> }
                        FileAccessStatus(access)
                    }
                }
            }
            fun shown(text: String) = runCatching { rule.onNodeWithText(text).fetchSemanticsNode(); true }.getOrDefault(false)
            rule.waitUntil(10_000) { shown(if (feral) "Verify file access" else "Verify using saved sign-in") }
            assertEquals("verifying the route is an explicit action", 0, requests.get())
            if (feral) rule.onNodeWithText("Verify using saved sign-in").assertDoesNotExist()
            else rule.onNodeWithText("Verify using saved sign-in").performClick()
            if (revokeAfterProof) {
                rule.waitUntil(20_000) { !current.get() && shown("The saved client or its file access changed. Open File access again.") }
                assertTrue(sent.get() > 0L)
                assertTrue((store.read(id) as RemotePathRuleStore.Read.Rules).rules.isEmpty())
                assertFalse(WebFolderReadRoutes.signedIn(route))
                assertFalse(KeptServerSignIns.kept(context, route))
                assertEquals(0, resumed.get())
                return
            }
            if (separate) {
                rule.waitUntil(10_000) { shown("File access password") }
                assertTrue((store.read(id) as RemotePathRuleStore.Read.Rules).rules.isEmpty())
                rule.onNodeWithText("File access password").performTextInput(secret)
                if (ultra) rule.onNodeWithText("Keep the password on this device").performClick()
                rule.onNodeWithText("Verify file access").performClick()
            } else {
                rule.waitUntil(10_000) {
                    runCatching { rule.onNodeWithText("Not saved.", substring = true).fetchSemanticsNode(); true }.getOrDefault(false)
                }
                rule.onNodeWithText("Verify using saved sign-in").assertExists()
                rule.onNodeWithText("File access password").assertDoesNotExist()
                assertEquals(0, requests.get())
                offline.set(false)
                pauseProof.set(true)
                rule.onNodeWithText("Verify using saved sign-in").performClick()
                rule.waitUntil(10_000) { proofStarted.get() && shown("Cancel check") }
                rule.onNodeWithText("Cancel check").performClick()
                rule.waitUntil(10_000) { !shown("Cancel check") }
                assertEquals(0, requests.get())
                assertEquals(0, resumed.get())
                assertTrue((store.read(id) as RemotePathRuleStore.Read.Rules).rules.isEmpty())
                pauseProof.set(false)
                rule.onNodeWithText("Verify using saved sign-in").performClick()
            }
            if (publicLinks) {
                rule.waitUntil(20_000) { shown("Feral downloads must require a sign-in before Chunks can save this route.") }
                assertTrue((store.read(id) as RemotePathRuleStore.Read.Rules).rules.isEmpty())
                assertFalse(WebFolderReadRoutes.signedIn(route))
                assertEquals(0, resumed.get())
                return
            }
            rule.waitUntil(20_000) { resumed.get() == 1 }
            val saved = (store.read(id) as RemotePathRuleStore.Read.Rules).rules.single()
            assertEquals(root, saved.remoteRoot)
            assertEquals(route, saved.treeUri)
            assertFalse(secret in saved.treeUri)
            assertEquals(1, resumed.get())

            val sftp = SftpReadRoutes.encode(requireNotNull(io.github.gamesbyian.chunks.storage.SftpReadPlace.of(
                host, "alice", "SHA256:" + "A".repeat(43), root)))
            assertTrue(store.add(id, saved.copy(treeUri = sftp)))
            val routes = (RemotePathRuleStore(context).read(id) as RemotePathRuleStore.Read.Rules).rules
            assertEquals(listOf(route, sftp), routes.readRoutes("$root/Films").map { it.treeUri })
            val recoveryRoute = routes.single { SftpReadRoutes.place(it.treeUri)?.root == root }
            assertTrue(recoveryRoute.complementary)
            assertFalse(store.add(id, saved.copy(remoteRoot = "$root/Films")))

            if (ultra) {
                assertTrue(KeptServerSignIns.kept(context, route))
                val other = WebFolder.review(folder.base, "other-account") as WebFolder.Review.Folder
                assertFalse(KeptServerSignIns.kept(context, other.folder.encode()))
                WebFolderReadRoutes.signOut(route)
                assertFalse(WebFolderReadRoutes.signedIn(route))
                val persisted = (RemotePathRuleStore(context).read(id) as RemotePathRuleStore.Read.Rules).rules.single { it.treeUri == route }
                assertEquals(route, persisted.treeUri)
                assertFalse(context.getSharedPreferences("folder_delivery_sign_in", Context.MODE_PRIVATE)
                    .all.values.any { secret in it.toString() })
            }
            val scope = TransferCollectionStore.LOCAL_ENGINE_SCOPE
            val source = remoteFileSource(context, id, "Fixture", row.hash, client, scope)
            runBlocking {
                val reading = source.read(ListedFile(0, filename, torrent.totalBytes, torrent.totalBytes)) as FileReading.Ready
                val grant = requireNotNull(reading.file.grant()) as LocalPayloadAccess.Remote
                assertNull(reading.file.direct)
                reading.file.link?.let { link ->
                    assertNull(URI(link).rawUserInfo)
                    assertNull(URI(link).rawQuery)
                    assertFalse(secret in link)
                }
                val from = payload.size - 1024
                val beforeSeek = sent.get()
                assertArrayEquals(payload.copyOfRange(from, payload.size), grant.bytes { true }.read(from.toLong(), 1024))
                assertTrue("seek stays within one handoff block", sent.get() - beforeSeek in 1..(1024L * 1024L))
            }
            assertTrue(store.remove(id, recoveryRoute))
            assertEquals(listOf(saved), (store.read(id) as RemotePathRuleStore.Read.Rules).rules)
            assertTrue(sent.get() < payload.size)
        } finally {
            WebFolderReadRoutes.signOut(route)
            if (ultra) KeptServerSignIns.forget(context, route)
            LocalFolderDeliveries.keys = originalKeys
            WebFolderReadRoutes.server = { WebFolderReader() }
            store.remove(id, root)
            server.first.stop(0)
        }
    }

    private fun startFixture(offline: AtomicBoolean, host: String, wirePath: String,
                             publicLinks: Boolean): Pair<HttpsServer, WebFolderReader> {
        val keys = File(temp.root, "fixture.p12")
        val password = "changeit".toCharArray()
        val generated = ProcessBuilder(File(System.getProperty("java.home"), "bin/keytool").path,
            "-genkeypair", "-alias", "fixture", "-keyalg", "EC", "-groupname", "secp256r1",
            "-dname", "CN=localhost", "-ext", "san=ip:127.0.0.1", "-validity", "2",
            "-keystore", keys.path, "-storetype", "PKCS12", "-storepass", "changeit")
            .redirectErrorStream(true).start()
        val diagnostic = generated.inputStream.bufferedReader().use { it.readText() }
        assertEquals(diagnostic, 0, generated.waitFor())
        val keyStore = KeyStore.getInstance("PKCS12").apply { keys.inputStream().use { load(it, password) } }
        val serverKeys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(keyStore, password) }
        val trust = KeyStore.getInstance("PKCS12").apply {
            load(null)
            setCertificateEntry("fixture", keyStore.getCertificate("fixture"))
        }
        val trustManagers = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(trust) }
        val tls = SSLContext.getInstance("TLS").apply { init(null, trustManagers.trustManagers, null) }
        val server = HttpsServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            httpsConfigurator = HttpsConfigurator(SSLContext.getInstance("TLS").apply { init(serverKeys.keyManagers, null, null) })
        }
        val auth = "Basic " + Base64.getEncoder().encodeToString("alice:$secret".toByteArray())
        server.createContext("/") { exchange ->
            exchange.use {
                requests.incrementAndGet()
                val range = exchange.requestHeaders.getFirst("Range")
                val match = range?.let { Regex("bytes=(\\d+)-(\\d+)").matchEntire(it) }
                when {
                    !publicLinks && exchange.requestHeaders.getFirst("Authorization") != auth -> exchange.sendResponseHeaders(401, -1)
                    exchange.requestURI.rawPath != wirePath || exchange.requestURI.rawQuery != null -> exchange.sendResponseHeaders(404, -1)
                    match == null -> exchange.sendResponseHeaders(400, -1)
                    else -> {
                        val (a, b) = match.destructured
                        val begin = a.toInt()
                        val end = b.toInt()
                        val length = end - begin + 1
                        exchange.responseHeaders.add("Content-Range", "bytes $begin-$end/${payload.size}")
                        // Account for the admitted range before its last bytes can reach the test reader.
                        sent.addAndGet(length.toLong())
                        exchange.sendResponseHeaders(206, length.toLong())
                        exchange.responseBody.write(payload, begin, length)
                    }
                }
            }
        }
        server.start()
        val transport = object : TorrentLinkTransport {
            override fun get(uri: URI, addresses: List<InetAddress>, timeoutMs: Int): TorrentLinkHop =
                error("Expected an authorized ranged read")

            override fun getSignedLarge(uri: URI, addresses: List<InetAddress>, timeoutMs: Int, headers: Map<String, String>,
                                        current: () -> Boolean): TorrentLinkHop {
                check(current() && uri.host == host && uri.scheme == "https" &&
                    uri.rawQuery == null && uri.rawUserInfo == null)
                // Only the disposable server replaces the provider transport. TLS still checks its pinned certificate.
                val url = URI("https://127.0.0.1:${server.address.port}${uri.rawPath}").toURL()
                val connection = url.openConnection() as HttpsURLConnection
                connection.sslSocketFactory = tls.socketFactory
                connection.instanceFollowRedirects = false
                connection.connectTimeout = timeoutMs
                connection.readTimeout = timeoutMs
                headers.forEach(connection::setRequestProperty)
                return object : TorrentLinkHop {
                    override val status = connection.responseCode
                    override val contentLength = connection.contentLengthLong
                    override fun header(name: String): String? = connection.getHeaderField(name)
                    override fun body(): InputStream = connection.inputStream
                    override fun close() = connection.disconnect()
                }
            }
        }
        val resolver: (String) -> List<InetAddress> = {
            if (offline.get()) emptyList() else listOf(InetAddress.getByAddress(byteArrayOf(93, 184.toByte(), 216.toByte(), 34)))
        }
        return server to WebFolderReader(resolver, transport)
    }
}
