package io.github.gamesbyian.chunks

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import io.github.gamesbyian.chunks.rpc.ClientFile
import io.github.gamesbyian.chunks.rpc.ClientFilePriority
import io.github.gamesbyian.chunks.rpc.ClientRunState
import io.github.gamesbyian.chunks.rpc.ClientTorrent
import io.github.gamesbyian.chunks.rpc.RemoteCredentials
import io.github.gamesbyian.chunks.storage.WebDavDelivery
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.URI
import java.util.Random
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** A web server that shows one folder, as far as a [WebFolderReader] can tell. Paths are as they arrive, still encoded. */
internal class FakeWebServer(val files: MutableMap<String, ByteArray> = linkedMapOf()) : TorrentLinkTransport {
    var status = 0
    var ranges = true
    var needs: String? = null
    var accessKey: String? = null
    val asked = ArrayList<URI>()
    var sent = 0L

    fun reader() = WebFolderReader({ listOf(InetAddress.getByName("93.184.216.34")) }, this)

    override fun get(uri: URI, addresses: List<InetAddress>, timeoutMs: Int): TorrentLinkHop = error("Only ranged reads")
    override fun getSignedLarge(uri: URI, addresses: List<InetAddress>, timeoutMs: Int, headers: Map<String, String>,
                                current: () -> Boolean): TorrentLinkHop {
        synchronized(asked) { asked += uri }
        val body = files[uri.rawPath]
        val (first, last) = Regex("bytes=([0-9]+)-([0-9]+)").matchEntire(headers.getValue("Range"))!!.destructured
        return when {
            status != 0 -> hop(status, ByteArray(0), mapOf("Location" to "https://elsewhere.example/"))
            needs != null && headers["Authorization"] != needs || accessKey != uri.rawQuery -> hop(401, ByteArray(0))
            body == null -> hop(404, ByteArray(0))
            !ranges -> hop(200, body)
            body.isEmpty() -> hop(416, body, mapOf("Content-Range" to "bytes */0"))
            else -> body.copyOfRange(first.toInt(), minOf(last.toInt() + 1, body.size)).let {
                sent += it.size
                hop(206, it, mapOf("Content-Range" to "bytes $first-${first.toLong() + it.size - 1}/${body.size}"))
            }
        }
    }

    private fun hop(code: Int, bytes: ByteArray, headers: Map<String, String> = emptyMap()) = object : TorrentLinkHop {
        override val status = code
        override val contentLength = bytes.size.toLong()
        override fun header(name: String) = headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value
        override fun body(): InputStream = ByteArrayInputStream(bytes)
        override fun close() = Unit
    }
}

@RunWith(RobolectricTestRunner::class)
class WebFolderReadRoutesTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val random = Random(7)
    private fun bytes(n: Int) = ByteArray(n).also(random::nextBytes)

    @After fun reset() { WebFolderReadRoutes.server = { WebFolderReader() } }

    private fun folder(address: String, user: String = "") = WebFolder.review(address, user) as WebFolder.Review.Folder
    private fun refused(address: String, user: String = "") = (WebFolder.review(address, user) as WebFolder.Review.Refused).why

    @Test fun replacingAnOverlappingSignInRetiresTheExposedReader() {
        val route = folder("https://example.test/downloads/", "account").folder.encode()
        val firstEntered = CountDownLatch(1)
        val finishFirst = CountDownLatch(1)
        val calls = AtomicInteger()
        WebFolderReadRoutes.server = {
            if (calls.incrementAndGet() == 1) {
                firstEntered.countDown()
                check(finishFirst.await(5, TimeUnit.SECONDS))
            }
            FakeWebServer().reader()
        }
        val first = FutureTask { WebFolderReadRoutes.signIn(route, "first-fixture") }
        Thread(first, "first folder sign-in").start()
        try {
            assertTrue(firstEntered.await(5, TimeUnit.SECONDS))
            assertTrue(WebFolderReadRoutes.signIn(route, "second-fixture"))
            val exposed = WebFolderReadRoutes.tree(route)
            assertNotNull(exposed.root())
            finishFirst.countDown()
            assertTrue(first.get(5, TimeUnit.SECONDS))
            assertNull(exposed.root())
            assertNotNull(WebFolderReadRoutes.tree(route).root())
        } finally {
            finishFirst.countDown()
            try { first.get(5, TimeUnit.SECONDS) } finally { WebFolderReadRoutes.signOut(route) }
        }
    }

    @Test fun seedhostDiscoveryBindsTheSavedAccountRootAndVerifiedRangeReader() = runBlocking {
        val login = io.github.gamesbyian.chunks.rpc.RemoteCredentials(
            "https://ds12345.seedhost.eu/alice/RPC1", "alice", "fixture-app-password")
        val root = "/home1/alice/downloads"
        val candidate = requireNotNull(SeedboxFileAccess.derive(login, "$root/Films"))
        assertEquals(root, candidate.root)
        assertEquals("https://ds12345.seedhost.eu/alice/downloads/", candidate.folder.base)
        assertTrue(candidate.sameLoginOrigin)
        assertNull(SeedboxFileAccess.derive(login, "/home1/bob/downloads/Films"))
        assertNull(SeedboxFileAccess.derive(login.copy(endpoint = "https://ds12345.seedhost.eu.evil/alice/RPC1"), root))
        assertNull(SeedboxFileAccess.derive(login.copy(endpoint = "https://ds12345.seedhost.eu/bob/RPC1"), root))
        val alternateOrigin = requireNotNull(SeedboxFileAccess.derive(
            login.copy(endpoint = "https://alice.ds12345.seedhost.eu/rutorrent2/"), root))
        assertFalse(alternateOrigin.sameLoginOrigin)
        val whatbox = requireNotNull(SeedboxFileAccess.derive(
            login.copy(endpoint = "https://fixture.whatbox.ca/rutorrent/"), "/home/alice/files/Films"))
        assertEquals("/home/alice/files", whatbox.root)
        assertEquals("https://fixture.whatbox.ca/private/files/", whatbox.folder.base)
        assertTrue(whatbox.sameLoginOrigin)
        assertNull(SeedboxFileAccess.derive(login.copy(endpoint = "https://fixture.whatbox.ca/rutorrent/"), "/home/alice/custom"))

        val payload = bytes(524_288)
        val torrent = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request("Clip #1.mkv",
            listOf(TorrentMetainfoBuilder.Entry(listOf("Clip #1.mkv"), payload.size.toLong()) { payload.inputStream() }),
            pieceLength = 16 * 1024))
        val row = ClientTorrent(torrent.infoHashV1, "Clip #1.mkv", ClientRunState.SEEDING,
            torrent.totalBytes, torrent.totalBytes, null, null, "$root/Films")
        val urlPath = "/alice/downloads/Films/Clip%20%231.mkv"
        val server = FakeWebServer(linkedMapOf(urlPath to payload)).apply {
            needs = "Basic " + java.util.Base64.getEncoder().encodeToString("alice:fixture-file-password".toByteArray())
        }
        suspend fun prove(password: String) = RemotePathMapper.check(root,
            WebFolderTree(candidate.folder, password, server.reader()) { true }, row, torrent.torrent)

        assertEquals(MappingCheck.Reason.SIGN_IN, (prove(login.password) as MappingCheck.Refused).reason)
        val proof = prove("fixture-file-password") as MappingCheck.Verified
        val found = proof.files.single()
        val connected = WebFolderTree(candidate.folder, "fixture-file-password", server.reader()) { true }
        assertFalse("range access is independent of listing access", connected.listed)
        assertArrayEquals(payload.takeLast(1024).toByteArray(),
            connected.open(found.node, payload.size - 1024L, 1024).use { it.readBytes() })
        assertTrue(server.sent < payload.size)
        assertTrue(server.asked.all { it.rawUserInfo == null && it.rawQuery == null && it.rawPath == urlPath })
        assertEquals(MappingCheck.Reason.MISSING, (RemotePathMapper.check(root, connected, row.copy(downloadDirectory = "$root/Other"),
            torrent.torrent) as MappingCheck.Refused).reason)
        server.files[urlPath] = payload.copyOf().apply { this[0] = (this[0].toInt() xor 1).toByte() }
        assertEquals(MappingCheck.Reason.HASH_DIFFERS, (prove("fixture-file-password") as MappingCheck.Refused).reason)
        server.ranges = false
        assertEquals(MappingCheck.Reason.PLACE, (prove("fixture-file-password") as MappingCheck.Refused).reason)
        server.ranges = true
        server.status = 302
        assertEquals(MappingCheck.Reason.PLACE, (prove("fixture-file-password") as MappingCheck.Refused).reason)
        assertTrue(server.asked.all { it.host == "ds12345.seedhost.eu" })
    }

    @Test fun providerRoutesUseExactDocumentedTenantAndPremiumHost() {
        val seedhost = RemoteCredentials("https://alice.ds4321.seedhost.eu/RPC2", "alice", "fixture")
        assertEquals(SeedboxFileAccess.Companion.Sftp("ds4321.seedhost.eu:22", "alice"),
            SeedboxFileAccess.sftp(seedhost, "/home2/alice/downloads"))
        assertNull(SeedboxFileAccess.sftp(seedhost, "/home2/bob/downloads"))
        val whatbox = seedhost.copy(endpoint = "https://fixture.whatbox.ca/webui/")
        assertEquals(SeedboxFileAccess.Companion.Sftp("fixture.whatbox.ca:22", "alice"),
            SeedboxFileAccess.sftp(whatbox, "/home/alice/files"))
        val feralLogin = RemoteCredentials("https://fixture.feralhosting.com/slot/rutorrent/", "rutorrent", "fixture")
        val feralRoot = "/media/disk2/slot/private/rtorrent/data"
        val feral = requireNotNull(SeedboxFileAccess.derive(feralLogin, "$feralRoot/Films"))
        assertEquals("https://fixture.feralhosting.com/slot/links/rtorrent_data/", feral.folder.base)
        assertEquals("slot", feral.folder.user)
        assertTrue(feral.requiresProtectedLinks)
        assertFalse(feral.sameLoginOrigin)
        assertNull(SeedboxFileAccess.derive(feralLogin, feralRoot.replace("/slot/", "/other/")))
        assertNull(SeedboxFileAccess.derive(feralLogin.copy(endpoint = "https://fixture.feralhosting.com/other/rutorrent/"), feralRoot))
        val rapid = seedhost.copy(endpoint = "https://tr-192-0-2-42.a.seedbox.vip:1443/transmission/rpc")
        assertEquals("https://dav-192-0-2-42.a.seedbox.vip/" to "", SeedboxFileAccess.webDav(rapid))
        assertNull(SeedboxFileAccess.webDav(rapid.copy(endpoint = "https://tr-999-0-2-42.a.seedbox.vip/")))
        assertNull(SeedboxFileAccess.webDav(rapid.copy(endpoint = "https://rapidseedbox12345-rt.swift-032.seedbox.vip/")))
        assertNull(SeedboxFileAccess.webDav(rapid.copy(endpoint = "https://rt-192-0-2-42.a.seedbox.vip.other.example/")))
    }

    @Test fun onlyOneExactHttpsFolderIsAccepted() {
        assertEquals("https://box.example/me/downloads/", folder("https://Box.example:443/me/downloads").folder.base)
        assertEquals("sorting is not part of a folder", null to "https://box.example/files/",
            folder("https://box.example/files/?C=M;O=D").let { it.access to it.folder.base })
        assertEquals("https://box.example/My%20Films/%C3%89t%C3%A9/", folder("https://box.example/My Films/Été/").folder.base)
        val keyed = folder("https://box.example/files/?token=s3cret&sort=name")
        assertEquals("token=s3cret", keyed.access)
        assertFalse("a key is never in the saved route or its label", "s3cret" in keyed.folder.encode() + keyed.folder.label + keyed.folder)
        assertTrue("https" in refused("http://box.example/files/"))
        for (bad in listOf("", "box", "ftp://box.example/", "https:///files", "https://box.example/a/../b/", "https://box.example/a%2Fb/",
            "https://box.example/%2e%2e/", "https://box.example/a//b", "https://box.example/a%5Cb/", "https://box.example/a%252Fb/")) refused(bad)
        assertTrue("own fields" in refused("https://me:pw@box.example/files/"))
        for (page in listOf("https://box.example/?dir=films", "https://box.example/index.php", "https://box.example/list/?path=/films&token=x"))
            assertTrue(page, "page that lists files" in refused(page))
        assertTrue("not both" in refused("https://box.example/files/?key=1", "me"))
        assertEquals(folder("https://box.example/files/", "me").folder, WebFolder.of(folder("https://box.example/files/", "me").folder.encode()))
        assertNull(WebFolder.of("web-folder:[\"http://box.example/\",\"\",false]"))
        assertNull(WebFolder.of("web-folder:nonsense"))
    }

    @Test fun namesAreEncodedOneSegmentAtATimeAndCannotLeaveTheFolder() {
        val web = folder("https://box.example/files/").folder
        assertEquals("https://box.example/files/A%20%26%20B/100%25%20%231%3F%20%C3%A9%F0%9F%8E%AC%3B.mkv",
            web.address(listOf("A & B", "100% #1? é🎬;.mkv")).toString())
        for (name in listOf("..", ".", "", "a/b", "a\\b", "a\u0000")) assertThrows(name, MappedTree.Refused::class.java) { web.address(listOf(name)) }
    }

    @Test fun whatTheServerAnswersIsSaidAndNothingElseIsFollowed() {
        val server = FakeWebServer(linkedMapOf("/f/a.bin" to bytes(100), "/f/empty" to ByteArray(0)))
        val web = folder("https://box.example/f/").folder
        val reader = server.reader()
        fun size(name: String) = reader.size(web, "", listOf(name)) { true }
        fun why() = assertThrows(MappedTree.Refused::class.java) { size("a.bin") }.message!!
        assertEquals(100L, size("a.bin")); assertEquals(0L, size("empty")); assertNull(size("other"))
        assertEquals("a size check reads one byte", 1L, server.sent)
        assertArrayEquals(server.files.getValue("/f/a.bin").copyOfRange(90, 100), reader.read(web, "", listOf("a.bin"), 90, 10) { true }.readBytes())
        server.ranges = false
        assertTrue("whole files only" in why())
        assertThrows(IOException::class.java) { reader.read(web, "", listOf("a.bin"), 5, 10) { true }.readBytes() }
        server.ranges = true
        for (code in listOf(301, 302, 307, 308)) { server.status = code; assertTrue("does not follow" in why()) }
        assertTrue("one request each, and none to another server", server.asked.all { it.host == "box.example" })
        server.status = 403; assertTrue("does not let" in why())
        server.status = 500; assertTrue("500" in why())
        server.status = 401; assertThrows(WebDavDelivery.SignInRefused::class.java) { size("a.bin") }
        val before = server.asked.size
        assertThrows(IOException::class.java) { reader.size(web, "", listOf("a.bin")) { false } }
        assertEquals("a sign-out sends nothing", before, server.asked.size)
        val offline = WebFolderReader({ emptyList() }, server)
        assertThrows(MappedTree.Refused::class.java) { offline.size(web, "", listOf("a.bin")) { true } }
        assertEquals("an unavailable endpoint sends nothing", before, server.asked.size)
    }

    private val names = linkedMapOf("Sub é/01 #1 & more?.mkv" to bytes(70_000), "extra.srt" to bytes(33_333), "last.nfo" to bytes(900))
    private val fx = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request("Show 100%",
        names.map { (path, b) -> TorrentMetainfoBuilder.Entry(path.split('/'), b.size.toLong()) { b.inputStream() } }, pieceLength = 16 * 1024))
    private val web = folder("https://box.example/me/", "me").folder
    private fun server() = FakeWebServer(names.mapKeysTo(linkedMapOf()) { (path, _) ->
        "/me/tv/Show%20100%25/" + path.split('/').joinToString("/") { URI(null, null, "/$it", null).rawPath.drop(1).replace("&", "%26").let { s -> URI(s).toASCIIString() } } }).apply {
        needs = "Basic " + java.util.Base64.getEncoder().encodeToString("me:pw".toByteArray())
    }
    private fun listed(done: (Int, Long) -> Long = { _, size -> size }) = names.entries.mapIndexed { i, (path, b) ->
        ClientFile(i, "Show 100%/$path", b.size.toLong(), done(i, b.size.toLong()), ClientFilePriority.NORMAL) }
    private fun row(directory: String = "/downloads/tv", done: Long = fx.totalBytes) =
        ClientTorrent(fx.infoHashV1, "Show 100%", ClientRunState.SEEDING, fx.totalBytes, done, 0, 0, directory)
    private fun check(server: FakeWebServer, secret: String = "pw", row: ClientTorrent = row(), files: List<ClientFile>? = null, only: Int? = null) = runBlocking {
        RemotePathMapper.check("/downloads", WebFolderTree(web, secret, server.reader()) { true }, row, fx.torrent, files = files ?: listed(), only = only)
    }

    @Test fun aClientsFolderOnTheWebIsProvedByPieces() {
        val whole = check(server()) as MappingCheck.Verified
        assertEquals(names.keys.map { "Show 100%/$it" }, whole.files.map { it.path })
        val one = server()
        val film = (check(one, only = 0) as MappingCheck.Verified).files.single()
        assertEquals("Show 100%/${names.keys.first()}", film.path)
        assertTrue("only a few pieces are read", one.sent < 60_000)
        val source = requireNotNull(film.checkedBytes)(WebFolderTree(web, "pw", one.reader()) { true }) { true }
        assertArrayEquals(names.values.first().copyOfRange(65_000, 70_000), source.read(65_000, 5_000))
    }

    @Test fun wrongFoldersOtherBytesAndRefusedSignInsAreToldApart() {
        fun reason(check: MappingCheck) = (check as MappingCheck.Refused).reason
        assertEquals(MappingCheck.Reason.SIGN_IN, reason(check(server(), secret = "old")))
        val moved = check(server(), row = row("/downloads/other")) as MappingCheck.Refused
        assertNotEquals(MappingCheck.Reason.HASH_DIFFERS, moved.reason)
        val other = server().apply { files.keys.toList().forEach { files[it] = files.getValue(it).clone().also { b -> b[b.size / 2]++ ; b[0]++ } } }
        assertEquals(MappingCheck.Reason.HASH_DIFFERS, reason(check(other)))
        val redirect = check(server().apply { status = 302 }) as MappingCheck.Refused
        assertTrue(RemotePathMapper.explain(redirect), "does not follow" in RemotePathMapper.explain(redirect))
        val whole = check(server().apply { ranges = false }) as MappingCheck.Refused
        assertTrue("whole files only" in RemotePathMapper.explain(whole))
    }

    @Test fun oneFinishedFileOpensWhileItsTransferStillDownloads() {
        val files = listed { i, size -> if (i == 0) size else 10 }
        val server = server().also { it.files.remove(it.files.keys.last()) }
        val part = row(done = 70_010)
        assertEquals(1, (check(server, row = part, files = files, only = 0) as MappingCheck.Verified).files.size)
        assertTrue(check(server, row = part, files = files, only = 1) is MappingCheck.Refused)
    }

    @Test fun aLinkIsOfferedOnlyWithoutASecretAndIsDirectOnlyWithoutAnAccount() {
        val server = FakeWebServer(linkedMapOf("/f/a%20b.mkv" to bytes(10)))
        WebFolderReadRoutes.server = { server.reader() }
        val open = folder("https://box.example/f/").folder.encode()
        val account = folder("https://box.example/f/", "me").folder.encode()
        val keyed = folder("https://box.example/f/?token=x").folder.encode()
        val file = MappedTree.Node("a b.mkv", "a b.mkv", false, 10, "", null)
        assertEquals("https://box.example/f/a%20b.mkv", WebFolderReadRoutes.link(open, file))
        assertEquals("https://box.example/f/a%20b.mkv", WebFolderReadRoutes.direct(open, file).toString())
        assertEquals("the account is not in the link", "https://box.example/f/a%20b.mkv", WebFolderReadRoutes.link(account, file))
        assertNull(WebFolderReadRoutes.direct(account, file))
        assertNull(WebFolderReadRoutes.link(keyed, file)); assertNull(WebFolderReadRoutes.direct(keyed, file))
    }

    @Test fun signingOutEndsReadsAndASecretIsNeverSaved() {
        WebFolderReadRoutes.server = { server().reader() }
        val route = web.encode()
        assertFalse(serverSignedIn(route))
        assertNull(WebFolderReadRoutes.tree(route).root())
        assertTrue(signInServerRoute(route, "pw"))
        val tree = mappedTree(context, route)
        val folder = tree.exact(tree.exact(tree.root()!!, "tv", false)!!, "Show 100%", false)!!
        assertEquals(33_333L, tree.exact(folder, "extra.srt", true)!!.size)
        signOutServerRoute(route)
        assertThrows(IOException::class.java) { tree.exact(folder, "extra.srt", true) }
        assertFalse(serverSignedIn(route))
        assertFalse("pw" in route)
    }
}
