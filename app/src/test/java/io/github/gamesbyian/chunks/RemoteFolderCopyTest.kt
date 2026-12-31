package io.github.gamesbyian.chunks

import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import io.github.gamesbyian.chunks.rpc.ClientFile
import io.github.gamesbyian.chunks.rpc.ClientFilePriority
import io.github.gamesbyian.chunks.rpc.ClientRunState
import io.github.gamesbyian.chunks.rpc.ClientTorrent
import io.github.gamesbyian.chunks.storage.SafRoute
import io.github.gamesbyian.chunks.storage.WritableTreeProvider
import java.io.File
import java.io.InputStream
import java.util.Random
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Found server files are copied to a new folder here, checked against the torrent on the way and read back. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class RemoteFolderCopyTest {
    @get:Rule val temp = TemporaryFolder()
    private val app get() = ApplicationProvider.getApplicationContext<android.content.Context>()
    private val random = Random(5)
    private val files = linkedMapOf("e1.mkv" to 200_000, "sub/e2.mkv" to 3_000_000, "e3.mkv" to 90_000)
        .mapValues { ByteArray(it.value).also(random::nextBytes) }

    @Before @After fun clean() {
        LocalFolderDeliveries.restart(); StandingFolderDeliveries.restart(); RemoteFolderCopies.restart(); RemoteStandingCopies.restart()
        LocalFolderDeliveries.load(app); RemoteStandingCopies.load(app); StandingFolderDeliveries.load(app)
    }

    private fun until(owner: String, phase: LocalFolderDeliveries.Phase?) {
        for (i in 1..200) { if (RemoteFolderCopies.copies[owner]?.phase == phase && RemoteFolderCopies.active == 0) return; Thread.sleep(50) }
        throw AssertionError("${RemoteFolderCopies.copies[owner]}")
    }

    @Test fun releaseWaitsForAFolderConfirmationToPublishItsOwner() {
        FolderDeliveryTreeGrants.loadOwners(app)
        val tree = WritableTreeProvider.install(temp.newFolder("confirming-card"))
        val route = SafRoute(tree.toString(), "My card")
        assertFalse(FolderDeliveryTreeGrants.confirm(app, route) {
            FolderDeliveryTreeGrants.release(app, route.encode())
            assertTrue(app.contentResolver.persistedUriPermissions.single().isWritePermission)
            false
        })
        assertTrue(app.contentResolver.persistedUriPermissions.isEmpty())
    }

    @Test fun aPartialServerTransferIsCopiedStoppedContinuedAndReleased() = runBlocking {
        val fx = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request("Show", files.map { (path, b) ->
            TorrentMetainfoBuilder.Entry(path.split('/'), b.size.toLong()) { b.inputStream() } }, pieceLength = 64 * 1024))
        val server = temp.newFolder("server")
        for (name in listOf("e1.mkv", "sub/e2.mkv")) File(server, "Show/$name").apply { parentFile!!.mkdirs() }.writeBytes(files.getValue(name))
        var reads = 0
        val plain = FileMappedTree(server)
        var onRead: () -> Unit = {}
        val tree = object : MappedTree by plain {
            override fun open(file: MappedTree.Node, offset: Long, length: Long): InputStream { reads++; onRead(); return plain.open(file, offset, length) }
        }
        val listed = files.entries.mapIndexed { index, (path, b) -> ClientFile(index, "Show/$path", b.size.toLong(),
            if (path == "e3.mkv") 0 else b.size.toLong(), ClientFilePriority.NORMAL) }
        suspend fun items() = (RemotePathMapper.check("/data", tree, ClientTorrent(fx.infoHashV1, "Show", ClientRunState.STOPPED,
            fx.totalBytes, 3_200_000, 0, 0, "/data"), fx.torrent, files = listed) as MappingCheck.Verified).files.map { found ->
            RemoteFolderCopies.Item(found.path.removePrefix("Show/"), requireNotNull(found.node.size), found.unproven) { live ->
                requireNotNull(found.checkedBytes)(tree, live) } }
        val card = temp.newFolder("card")
        val picked = WritableTreeProvider.install(card)
        val route = SafRoute(picked.toString(), "My card")
        val owner = RemoteFolderCopies.owner("studio", fx.infoHashV1)
        assertTrue(FolderDeliveryTreeGrants.keep(app, route))
        val found = items()

        // Stopped in the middle of the second file, then the process ends.
        onRead = { if (RemoteFolderCopies.copies[owner]?.state?.verified == setOf("e1.mkv")) RemoteFolderCopies.stop(app, owner) }
        assertTrue(RemoteFolderCopies.start(app, owner, fx.infoHashV1, route, "Show", found) { true })
        assertFalse("one copy at a time", RemoteFolderCopies.start(app, owner, fx.infoHashV1, route, "Show", found) { true })
        until(owner, LocalFolderDeliveries.Phase.RETRY)
        onRead = {}
        assertEquals(listOf("e1.mkv", "sub"), File(card, "Show").list()!!.sorted())
        RemoteFolderCopies.restart()
        RemoteFolderCopies.load(app)
        assertEquals(setOf("e1.mkv"), RemoteFolderCopies.copies.getValue(owner).state.verified)

        // Another feature that ends does not take the folder away from a copy that can continue.
        FolderDeliveryTreeGrants.release(app, route.encode())
        assertEquals(1, app.contentResolver.persistedUriPermissions.size)
        assertTrue(RemoteFolderCopies.start(app, owner, fx.infoHashV1, route, "Show", items()) { true })
        until(owner, LocalFolderDeliveries.Phase.DONE)
        assertEquals(setOf("Show", "e1.mkv", "sub", "e2.mkv"), File(card, "Show").walk().map { it.name }.toSet())
        for (name in listOf("e1.mkv", "sub/e2.mkv")) assertArrayEquals(files.getValue(name), File(card, "Show/$name").readBytes())
        assertTrue(RemoteFolderCopies.copies.getValue(owner).note!!.contains("could not be checked"))
        RemoteFolderCopies.forget(app, owner)
        until(owner, null)
        assertTrue(app.contentResolver.persistedUriPermissions.isEmpty())

        // A server file that changed since it was found never gets its name here.
        assertTrue(FolderDeliveryTreeGrants.keep(app, route))
        val again = items()
        val real = files.getValue("sub/e2.mkv")
        File(server, "Show/sub/e2.mkv").writeBytes(ByteArray(real.size))
        assertTrue(RemoteFolderCopies.start(app, owner, fx.infoHashV1, route, "Other", again) { true })
        until(owner, LocalFolderDeliveries.Phase.RETRY)
        assertFalse(File(card, "Other").walk().any { it.name == "e2.mkv" })
        RemoteFolderCopies.forget(app, owner)
        until(owner, null)

        // Ending a stopped copy removes only its unfinished private file.
        File(server, "Show/sub/e2.mkv").writeBytes(real)
        assertTrue(FolderDeliveryTreeGrants.keep(app, route))
        onRead = { if (RemoteFolderCopies.copies[owner]?.state?.verified == setOf("e1.mkv")) RemoteFolderCopies.stop(app, owner) }
        assertTrue(RemoteFolderCopies.start(app, owner, fx.infoHashV1, route, "Ended", items()) { true })
        until(owner, LocalFolderDeliveries.Phase.RETRY)
        onRead = {}
        assertTrue(File(card, "Ended/sub").list()!!.single().endsWith(".part"))
        RemoteFolderCopies.forget(app, owner)
        until(owner, null)
        assertTrue(File(card, "Ended/sub").list()!!.isEmpty())
        assertArrayEquals(files.getValue("e1.mkv"), File(card, "Ended/e1.mkv").readBytes())

        // A copy that waits for another one ends at once and never writes.
        assertTrue(FolderDeliveryTreeGrants.keep(app, route))
        val waiting = RemoteFolderCopies.owner("studio", "e".repeat(40))
        val gate = java.util.concurrent.CountDownLatch(1)
        val real2 = items()
        onRead = { gate.await(20, java.util.concurrent.TimeUnit.SECONDS) }
        assertTrue(RemoteFolderCopies.start(app, owner, fx.infoHashV1, route, "First", real2) { true })
        assertTrue(RemoteFolderCopies.start(app, waiting, "e".repeat(40), route, "Second", real2) { true })
        RemoteFolderCopies.stop(app, waiting)
        assertEquals(LocalFolderDeliveries.Phase.RETRY, RemoteFolderCopies.copies.getValue(waiting).phase)
        gate.countDown()
        until(owner, LocalFolderDeliveries.Phase.DONE)
        for (ended in listOf(waiting, owner)) { RemoteFolderCopies.forget(app, ended); until(ended, null) }
        assertFalse(File(card, "Second").exists())
        assertArrayEquals(real, File(card, "First/sub/e2.mkv").readBytes())

        // An existing folder is never taken over, and a removed mapping reads nothing.
        assertTrue(FolderDeliveryTreeGrants.keep(app, route))
        assertTrue(RemoteFolderCopies.start(app, owner, fx.infoHashV1, route, "Show", again) { true })
        until(owner, LocalFolderDeliveries.Phase.REVIEW)
        RemoteFolderCopies.forget(app, owner)
        until(owner, null)
        assertTrue(FolderDeliveryTreeGrants.keep(app, route))
        reads = 0
        assertTrue(RemoteFolderCopies.start(app, owner, fx.infoHashV1, route, "None", again) { false })
        until(owner, LocalFolderDeliveries.Phase.RETRY)
        assertEquals(0, reads)
        assertFalse(File(card, "None").exists())
    }
}
