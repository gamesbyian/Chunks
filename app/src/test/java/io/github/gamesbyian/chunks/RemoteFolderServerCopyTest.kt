package io.github.gamesbyian.chunks

import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import io.github.gamesbyian.chunks.rpc.ClientFile
import io.github.gamesbyian.chunks.rpc.ClientFilePriority
import io.github.gamesbyian.chunks.rpc.ClientRunState
import io.github.gamesbyian.chunks.rpc.ClientTorrent
import io.github.gamesbyian.chunks.storage.LocalOpenSsh
import io.github.gamesbyian.chunks.storage.SftpReadPlace
import io.github.gamesbyian.chunks.storage.WebDavDelivery
import io.github.gamesbyian.chunks.storage.WebDavLoopback
import java.io.File
import java.io.InputStream
import java.net.InetAddress
import java.util.Random
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** O116: one client's files go to a folder on another server, through this device, with a real OpenSSH and WebDAV server. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35], qualifiers = "w411dp-h2000dp")
class RemoteFolderServerCopyTest {
    @get:Rule val temp = TemporaryFolder()
    @get:Rule val rule = createComposeRule()
    private val app get() = ApplicationProvider.getApplicationContext<android.content.Context>()
    private val random = Random(5)
    private val files = linkedMapOf("e1.mkv" to 200_000, "sub/e2.mkv" to 3_000_000).mapValues { ByteArray(it.value).also(random::nextBytes) }
    private val fx = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request("Show", files.map { (path, b) ->
        TorrentMetainfoBuilder.Entry(path.split('/'), b.size.toLong()) { b.inputStream() } }, pieceLength = 64 * 1024))
    private var ssh: LocalOpenSsh? = null
    private val passwords = ArrayList<String>()
    private var onRead: () -> Unit = {}

    @Before fun start() = clean()

    @After fun clean() {
        LocalFolderDeliveries.restart(); StandingFolderDeliveries.restart(); RemoteFolderCopies.restart(); RemoteStandingCopies.restart()
        LocalFolderDeliveries.load(app); RemoteStandingCopies.load(app); StandingFolderDeliveries.load(app)
        LocalFolderDeliveries.open = { place, password -> SftpSession(place, password) }
        LocalFolderDeliveries.dav = { WebDavDelivery() }
        ssh?.close()
    }

    private fun items(): List<RemoteFolderCopies.Item> {
        val server = File(temp.root, "client")
        for ((name, b) in files) File(server, "Show/$name").apply { parentFile!!.mkdirs() }.writeBytes(b)
        val plain = FileMappedTree(server)
        val tree = object : MappedTree by plain {
            override fun open(file: MappedTree.Node, offset: Long, length: Long): InputStream { onRead(); return plain.open(file, offset, length) }
        }
        val listed = files.entries.mapIndexed { index, (path, b) ->
            ClientFile(index, "Show/$path", b.size.toLong(), b.size.toLong(), ClientFilePriority.NORMAL) }
        val check = runBlocking { RemotePathMapper.check("/data", tree, ClientTorrent(fx.infoHashV1, "Show", ClientRunState.SEEDING,
            fx.totalBytes, fx.totalBytes, 0, 0, "/data"), fx.torrent, files = listed) }
        return (check as MappingCheck.Verified).files.map { found ->
            RemoteFolderCopies.Item(found.path.removePrefix("Show/"), requireNotNull(found.node.size), found.unproven) { live ->
                requireNotNull(found.checkedBytes)(tree, live) } }
    }

    private fun until(owner: String, phase: LocalFolderDeliveries.Phase?) {
        for (i in 1..400) { if (RemoteFolderCopies.copies[owner]?.phase == phase && RemoteFolderCopies.active == 0) return; Thread.sleep(50) }
        throw AssertionError("${RemoteFolderCopies.copies[owner]}")
    }

    /** Stops once the server holds a good part of the second file. */
    private fun stopInside(folder: File, owner: String) {
        onRead = { if (folder.listFiles().orEmpty().any { it.name.endsWith(".part") && it.length() > 500_000 }) RemoteFolderCopies.stop(app, owner) }
    }

    private fun assertCopied(folder: File) {
        for ((name, b) in files) assertArrayEquals(b, File(folder, name).readBytes())
        assertEquals("nothing else is left there", 3, folder.walk().drop(1).count())
    }

    private fun sshRoute(disk: File): String {
        val server = LocalOpenSsh(temp.newFolder("ssh")).also { ssh = it }
        LocalFolderDeliveries.open = { place, password -> SftpSession(place, password) { typed, _ ->
            passwords += typed
            if (typed == "wrong") throw net.schmizz.sshj.userauth.UserAuthException("no") else server.login } }
        return SftpReadRoutes.encode(requireNotNull(SftpReadPlace.of("127.0.0.1:${server.port}", server.user, server.pin, disk.path)))
    }

    @Test fun anInterruptedCopyToAnSftpServerContinuesAfterSigningInAgain() {
        val disk = temp.newFolder("disk")
        val route = sshRoute(disk)
        val owner = RemoteFolderCopies.owner("studio", fx.infoHashV1)
        val found = items()
        fun start(folder: String, password: String?, items: List<RemoteFolderCopies.Item> = found) =
            RemoteFolderCopies.startTo(app, owner, fx.infoHashV1, route, password, folder, items) { true }
        assertFalse("a server needs a password", start("Show", null))
        assertTrue(RemoteFolderCopies.copies.isEmpty())

        assertTrue(start("Show", "wrong"))
        until(owner, LocalFolderDeliveries.Phase.RETRY)
        assertTrue(RemoteFolderCopies.copies.getValue(owner).note!!.contains("refused the sign-in"))
        assertFalse(RemoteFolderCopies.signedIn(owner, route))
        assertTrue(disk.list()!!.isEmpty())

        // Stopped inside the second file, then the process ends.
        stopInside(File(disk, "Show"), owner)
        assertTrue(start("Show", "typed once"))
        until(owner, LocalFolderDeliveries.Phase.RETRY)
        onRead = {}
        assertTrue("kept while Chunks runs", RemoteFolderCopies.signedIn(owner, route))
        val part = File(disk, "Show").listFiles()!!.single { it.name.endsWith(".part") }
        assertTrue("${part.length()}", part.length() in 1 until 3_000_000)
        RemoteFolderCopies.restart()
        RemoteFolderCopies.load(app)
        assertEquals(setOf("e1.mkv"), RemoteFolderCopies.copies.getValue(owner).state.verified)
        val record = File(app.noBackupFilesDir, "remote-folder-copies").listFiles().orEmpty().joinToString { it.readText() }
        assertFalse(record, "typed once" in record)
        assertFalse(start("Show", null))
        assertTrue(start("Show", "typed again", items()))
        until(owner, LocalFolderDeliveries.Phase.DONE)
        assertCopied(File(disk, "Show"))
        assertFalse("a finished copy keeps no sign-in", RemoteFolderCopies.signedIn(owner, route))

        // Ending an unfinished copy removes only its private file, with the password typed for it.
        RemoteFolderCopies.forget(app, owner)
        until(owner, null)
        stopInside(File(disk, "Ended"), owner)
        assertTrue(start("Ended", "typed", items()))
        until(owner, LocalFolderDeliveries.Phase.RETRY)
        onRead = {}
        RemoteFolderCopies.restart()
        RemoteFolderCopies.load(app)
        RemoteFolderCopies.forget(app, owner, "typed")
        for (i in 1..200) if (RemoteFolderCopies.copies.isNotEmpty()) Thread.sleep(25)
        assertTrue("${RemoteFolderCopies.copies}", RemoteFolderCopies.copies.isEmpty())
        assertTrue(File(disk, "Ended").walk().none { it.name.startsWith(".chunks-") })
        assertArrayEquals(files.getValue("e1.mkv"), File(disk, "Ended/e1.mkv").readBytes())

        // Bytes that no longer match the torrent never get their name on the server.
        val stale = items()
        File(temp.root, "client/Show/sub/e2.mkv").writeBytes(ByteArray(3_000_000))
        assertTrue(start("Changed", "typed", stale))
        until(owner, LocalFolderDeliveries.Phase.RETRY)
        assertFalse(File(disk, "Changed/sub/e2.mkv").exists())
    }

    @Test fun theDetailsPanelCopiesToTheServerTypedThere() {
        val disk = temp.newFolder("disk")
        val place = requireNotNull(SftpReadRoutes.place(sshRoute(disk)))
        val owner = RemoteFolderCopies.owner("studio", fx.infoHashV1)
        val found = items()
        rule.setContent { Column(Modifier.verticalScroll(rememberScrollState())) {
            RemoteFolderCopyPanel(owner, fx.infoHashV1, "Show", found) { true } } }
        fun tap(tag: String) = rule.onNodeWithTag("$REMOTE_COPY_TAG.$tag").performScrollTo().performClick()
        fun type(tag: String, value: String) = rule.onNode(hasTestTag("$FOLDER_DELIVERY_TAG.$tag") and hasSetTextAction()).performScrollTo().performTextReplacement(value)
        tap("open")
        tap("sftp")
        type("copy_address", "${place.host}:${place.port}")
        type("copy_user", place.user)
        type("copy_pin", place.pin)
        type("copy_root", place.root)
        rule.onNodeWithTag("$REMOTE_COPY_TAG.confirm").performScrollTo().assertIsNotEnabled()
        type("password", "typed in Details")
        tap("confirm")
        rule.waitUntil(20_000) { RemoteFolderCopies.copies[owner]?.phase == LocalFolderDeliveries.Phase.DONE }
        assertCopied(File(disk, "Show"))
        assertTrue(passwords.toSet() == setOf("typed in Details"))
    }

    @Test fun aCopyToARealWebDavServerIsReadBack() {
        val root = System.getenv("CHUNKS_WEBDAV_LOCAL_ROOT").orEmpty()
        val password = System.getenv("CHUNKS_WEBDAV_KEY").orEmpty()
        assumeTrue("Only with the disposable WebDAV process", root.isNotEmpty() && password.isNotEmpty())
        val transport = WebDavLoopback()
        LocalFolderDeliveries.dav = { WebDavDelivery({ listOf(InetAddress.getByAddress(byteArrayOf(93, 184.toByte(), 216.toByte(), 34))) }, transport) }
        val route = LocalFolderDeliveries.DavRoute("https://dav.interop.example/collection/", "fixture").encode()
        val owner = RemoteFolderCopies.owner("studio", fx.infoHashV1)
        val name = "copy-" + java.lang.Long.toString(System.nanoTime() and Long.MAX_VALUE, 36)
        assertTrue(RemoteFolderCopies.startTo(app, owner, fx.infoHashV1, route, "not the password", name, items()) { true })
        until(owner, LocalFolderDeliveries.Phase.RETRY)
        assertTrue(RemoteFolderCopies.copies.getValue(owner).note!!.contains("refused the sign-in"))
        transport.cutUploadAfter = 1_000_000
        assertTrue(RemoteFolderCopies.startTo(app, owner, fx.infoHashV1, route, password, name, items()) { true })
        until(owner, LocalFolderDeliveries.Phase.RETRY)
        assertTrue(RemoteFolderCopies.startTo(app, owner, fx.infoHashV1, route, null, name, items()) { true })
        until(owner, LocalFolderDeliveries.Phase.DONE)
        assertCopied(File(root, name))
    }
}
