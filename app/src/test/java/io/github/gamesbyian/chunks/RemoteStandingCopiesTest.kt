package io.github.gamesbyian.chunks

import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import io.github.gamesbyian.chunks.rpc.ClientFile
import io.github.gamesbyian.chunks.rpc.ClientFilePriority
import io.github.gamesbyian.chunks.rpc.ClientRunState
import io.github.gamesbyian.chunks.rpc.ClientTorrent
import io.github.gamesbyian.chunks.rpc.TorrentClient
import io.github.gamesbyian.chunks.rpc.TorrentClientKind
import io.github.gamesbyian.chunks.storage.LocalOpenSsh
import io.github.gamesbyian.chunks.storage.SafRoute
import io.github.gamesbyian.chunks.storage.SftpReadPlace
import io.github.gamesbyian.chunks.storage.WritableTreeProvider
import java.io.File
import java.util.Random
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec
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

/** One confirmed rule copies each newly finished server transfer once, through the ordinary checked copy. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class RemoteStandingCopiesTest {
    @get:Rule val temp = TemporaryFolder()
    private val app get() = ApplicationProvider.getApplicationContext<android.content.Context>()
    private val random = Random(9)
    private var now = 1_000_000L
    private lateinit var server: File

    private class Keys : SealingKeys {
        private val secret: SecretKey = SecretKeySpec(ByteArray(32) { it.toByte() }, "AES")
        override fun encryptionKey() = secret
        override fun decryptionKey(): SecretKey? = secret
        override fun erase() = Unit
    }

    private class Client : TorrentClient {
        override val kind = TorrentClientKind.QBITTORRENT
        val listed = linkedMapOf<String, ClientTorrent>()
        val torrents = HashMap<String, ByteArray>()
        var reads = 0
        override suspend fun session() = error("unused")
        override suspend fun torrents() = listed.values.toList().also { reads++ }
        override suspend fun torrent(hash: String) = listed[hash]
        override suspend fun files(hash: String): List<ClientFile> = error("not listed")
        override suspend fun metainfo(hash: String) = torrents[hash]
        override suspend fun add(request: io.github.gamesbyian.chunks.rpc.ClientAddRequest) = error("read only")
        override suspend fun setStarted(hash: String, started: Boolean) = error("read only")
        override suspend fun remove(hash: String, deleteData: Boolean) = error("read only")
        override suspend fun setFilePriorities(hash: String, priorities: Map<Int, ClientFilePriority>) = error("read only")
        override suspend fun setLocation(hash: String, directory: String, moveData: Boolean) = error("read only")
        override suspend fun recheck(hash: String) = error("read only")
    }
    private val client = Client()

    @Before fun begin() {
        TransferActionStore.shared(app).clear()
        io.github.gamesbyian.chunks.model.TransferActionLog.sink = TransferActionStore.shared(app)
        LocalFolderDeliveries.keys = Keys()
        clean()
        server = temp.newFolder("server")
    }
    @After fun clean() {
        RemoteStandingCopies.load(app)
        RemoteStandingCopies.rules.orEmpty().forEach { RemoteStandingCopies.remove(app, it.id) }
        for (i in 1..100) if (RemoteFolderCopies.copies.isNotEmpty()) Thread.sleep(20)
        LocalFolderDeliveries.restart(); StandingFolderDeliveries.restart(); RemoteFolderCopies.restart(); RemoteStandingCopies.restart()
        LocalFolderDeliveries.load(app); StandingFolderDeliveries.load(app)
        app.getSharedPreferences(RemotePathRuleStore.PREFS, 0).edit().clear().commit()
    }

    /** A finished two-file torrent whose files are on the server's disk. */
    private fun offer(name: String, folder: String = "/data", seeded: Boolean = true,
                      names: List<String> = listOf("a.mkv", "b.nfo")): String {
        val files = linkedMapOf(names[0] to 150_000, names[1] to 700).mapValues { ByteArray(it.value).also(random::nextBytes) }
        val made = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request(name, files.map { (path, b) ->
            TorrentMetainfoBuilder.Entry(path.split('/'), b.size.toLong()) { b.inputStream() } }, pieceLength = 16 * 1024))
        files.forEach { (path, b) -> File(server, "$name/$path").apply { parentFile!!.mkdirs() }.writeBytes(b) }
        client.torrents[made.infoHashV1] = made.torrent
        client.listed[made.infoHashV1] = ClientTorrent(made.infoHashV1, name,
            if (seeded) ClientRunState.SEEDING else ClientRunState.DOWNLOADING, made.totalBytes, if (seeded) made.totalBytes else 5, 0, 0, folder)
        return made.infoHashV1
    }

    private var binding = "binding"
    private var reachable = true
    private fun pass() = runBlocking {
        now += 60 * 60_000L
        RemoteStandingCopies.tick(app, "studio", binding, { true }, clock = { now }, trees = { _, _ -> FileMappedTree(server.takeIf { reachable }) }, service = {}) { client }
        for (i in 1..400) if (RemoteFolderCopies.active > 0) Thread.sleep(25)
        assertEquals(0, RemoteFolderCopies.active)
    }

    private fun map(tree: String): RemotePathRule = RemotePathRule("/data", tree, RemotePathRule.Proof("a".repeat(40), 1, 1, 1))
        .also { assertTrue(RemotePathRuleStore(app).add("studio", it)) }

    @Test fun pendingRestoreKeepsTheTreeUntilTheSavedOwnersAreKnown() {
        val restoreStarted = CountDownLatch(1)
        val mayRead = CountDownLatch(1)
        val emptyDirectory = temp.newFolder("delayed-restore")
        val context = object : android.content.ContextWrapper(app) {
            override fun getNoBackupFilesDir(): File {
                restoreStarted.countDown()
                check(mayRead.await(10, TimeUnit.SECONDS))
                return emptyDirectory
            }
        }
        val tree = "content://provider/tree/still-owned"
        val restore = FutureTask { RemoteStandingCopies.load(context) }
        Thread(restore).start()
        try {
            assertTrue(restoreStarted.await(3, TimeUnit.SECONDS))
            assertTrue(RemoteStandingCopies.usesTree(tree))
        } finally {
            mayRead.countDown()
            restore.get(10, TimeUnit.SECONDS)
        }
        assertFalse(RemoteStandingCopies.usesTree(tree))
    }

    @Test fun legacyStandingPermissionKeepsItsOriginalRouteAcrossReplacementAndRestart() {
        val mapping = map("content://server/tree")
        val store = RemotePathRuleStore(app)
        val legacy = RemoteStandingCopies.Rule("studio", binding, mapping.remoteRoot, "content://card/tree",
            unmetered = false, charging = false)
        File(app.noBackupFilesDir, "remote-standing-copies.json")
            .writeText(RemoteStandingCopies.encode(listOf(legacy)).toString())
        RemoteStandingCopies.restart()

        val replacement = mapping.copy(treeUri = "content://different-server/tree")
        assertTrue(store.replace("studio", mapping, replacement))
        RemoteStandingCopies.restart()
        RemoteStandingCopies.load(app)
        assertEquals(mapping.treeUri, RemoteStandingCopies.rules!!.single().sourceRoute)
        assertEquals(replacement, (store.read("studio") as RemotePathRuleStore.Read.Rules).rules.single())
    }

    @Test fun finishedTransfersGoToAnotherServerWithItsOwnSavedPassword() {
        val disk = temp.newFolder("other server")
        val ssh = io.github.gamesbyian.chunks.storage.LocalOpenSsh(temp.newFolder("ssh"))
        val tried = ArrayList<String>()
        var accepted = "right"
        LocalFolderDeliveries.open = { place, password -> SftpSession(place, password) { typed, _ ->
            tried += typed
            if (typed != accepted) throw net.schmizz.sshj.userauth.UserAuthException("no") else ssh.login } }
        try {
            val route = SftpReadRoutes.encode(requireNotNull(
                io.github.gamesbyian.chunks.storage.SftpReadPlace.of("127.0.0.1:${ssh.port}", ssh.user, ssh.pin, disk.path)))
            val mapping = map("content://server/tree")
            val rule = RemoteStandingCopies.Rule("studio", binding, "/data", route, unmetered = false, charging = false)
            assertFalse("a server needs a password", RemoteStandingCopies.add(app, rule, mapping, ""))
            assertTrue(RemoteStandingCopies.add(app, rule, mapping, "", "right"))
            pass(); pass()
            offer("One")
            pass()
            for (name in listOf("a.mkv", "b.nfo")) assertArrayEquals(File(server, "One/$name").readBytes(), File(disk, "One/$name").readBytes())
            assertFalse("right" in File(app.noBackupFilesDir, "remote-standing-copies.json").readText())

            // The password changed there. It is tried once, then the rule waits for the person.
            accepted = "new"
            tried.clear()
            val waiting = listOf(offer("Two"), offer("Three")).map { RemoteFolderCopies.owner("studio", it) }
            pass(); pass()
            assertEquals(listOf("right"), tried)
            assertEquals(RemoteStandingCopies.TARGET_REFUSED.english, RemoteStandingCopies.rules!!.single().note)
            assertEquals(null, RemoteStandingCopies.targetPassword(app, rule.id))
            assertEquals(listOf("One"), disk.list()!!.toList())
            assertTrue(RemoteStandingCopies.resume(app, rule.id, null, "new"))
            pass()
            assertEquals(setOf("One", "Two", "Three"), disk.list()!!.toSet())
            assertTrue(waiting.all { RemoteFolderCopies.copies[it]?.phase == FolderDeliveryRecord.Phase.DONE })
            assertTrue(RemoteStandingCopies.remove(app, rule.id))
            assertEquals(null, RemoteStandingCopies.targetPassword(app, rule.id))
        } finally {
            LocalFolderDeliveries.open = { place, password -> SftpSession(place, password) }
            ssh.close()
        }
    }

    @Test fun eachNewlyFinishedTransferIsCopiedOnceAndNothingElseIs() {
        val card = temp.newFolder("card")
        val route = SafRoute(WritableTreeProvider.install(card).toString(), "My card")
        val mapping = map("content://server/tree")
        assertTrue(FolderDeliveryTreeGrants.keep(app, route))
        val rule = RemoteStandingCopies.Rule("studio", binding, "/data", route.encode(), unmetered = false, charging = false)
        assertTrue(RemoteStandingCopies.add(app, rule, mapping, ""))
        assertFalse("one rule for each folder", RemoteStandingCopies.add(app, rule.copy(id = "other"), mapping, ""))
        offer("Before")
        pass()
        offer("Loaded late")
        pass()
        val running = offer("New", seeded = false)
        val moving = offer("Elsewhere", folder = "/incomplete")
        pass()
        assertTrue(card.list()!!.isEmpty())

        client.listed[running] = client.listed.getValue(running).let { it.copy(runState = ClientRunState.SEEDING, completedBytes = it.totalBytes!!) }
        // Away from the server for a day: nothing is given up.
        reachable = false
        repeat(8) { pass() }
        assertEquals(RemoteStandingCopies.UNREACHABLE.english, RemoteStandingCopies.rules!!.single().note)
        reachable = true
        pass()
        assertEquals(listOf("New"), card.list()!!.toList())
        assertEquals(null, RemoteStandingCopies.rules!!.single().note)
        for (name in listOf("a.mkv", "b.nfo")) assertArrayEquals(File(server, "New/$name").readBytes(), File(card, "New/$name").readBytes())
        // A saved task can rely on the whole copy, for this client's transfer only.
        fun results(profile: String) = TransferActionStore.shared(app).of(profile, setOf(running)).map { it.kind to it.result }
        assertEquals(listOf(io.github.gamesbyian.chunks.model.TransferActionKind.DELIVER to
            io.github.gamesbyian.chunks.model.TransferActionResult.VERIFIED), results("studio"))
        assertTrue(results("other").isEmpty())
        val saved = RemoteStandingCopies.rules
        assertEquals(saved, RemoteStandingCopies.decode(RemoteStandingCopies.encode(saved!!)))
        val stored = File(app.noBackupFilesDir, "remote-standing-copies.json").readText()
        assertFalse(stored, "New" in stored || running in stored)

        // After a restart, with the client listing less for a while, nothing is copied again.
        RemoteStandingCopies.restart(); RemoteFolderCopies.restart()
        val all = LinkedHashMap(client.listed)
        client.listed.clear()
        pass()
        client.listed.putAll(all)
        File(card, "New").deleteRecursively()
        pass()
        assertTrue(card.list()!!.isEmpty())

        // A client that finishes in another folder and then moves the transfer.
        client.listed[moving] = client.listed.getValue(moving).copy(downloadDirectory = "/data")
        pass()
        assertEquals(listOf("Elsewhere"), card.list()!!.toList())
        File(card, "Elsewhere").deleteRecursively()

        // Two transfers with one name get two folders. A damaged file never gets its name here, and is given up in the end.
        val first = offer("Twin")
        pass()
        offer("Twin").also { assertFalse(it == first) }
        pass()
        assertEquals(2, card.list()!!.size)
        val damaged = offer("Damaged")
        File(server, "Damaged/a.mkv").writeBytes(ByteArray(150_000))
        repeat(8) { pass() }
        assertFalse(File(card, "Damaged").walk().any { it.name == "a.mkv" })
        val owner = RemoteFolderCopies.owner("studio", damaged)
        assertTrue(owner in RemoteStandingCopies.rules!!.single().settled)
        assertTrue(RemoteStandingCopies.rules!!.single().note!!.startsWith("One transfer could not be copied"))

        // Another account under the same name is not read.
        binding = "other"
        val reads = client.reads
        pass()
        assertEquals(reads, client.reads)
        assertEquals(RemoteStandingCopies.CLIENT_CHANGED.english, RemoteStandingCopies.rules!!.single().note)
        assertTrue(RemoteStandingCopies.remove(app, rule.id))
        for (i in 1..100) if (RemoteFolderCopies.copies.isNotEmpty()) Thread.sleep(20)
        assertTrue(app.contentResolver.persistedUriPermissions.isEmpty())
        assertTrue(File(card, "Twin/a.mkv").isFile)
    }

    @Test fun aCopyThePersonStoppedIsNotStartedAgainAndAnInterruptedOneIs() {
        val card = temp.newFolder("card")
        val route = SafRoute(WritableTreeProvider.install(card).toString(), "My card")
        val mapping = map("content://server/tree")
        assertTrue(FolderDeliveryTreeGrants.keep(app, route))
        val rule = RemoteStandingCopies.Rule("studio", binding, "/data", route.encode(), unmetered = false, charging = false,
            files = FolderDeliveryRecord.Files.VIDEO)
        assertTrue(RemoteStandingCopies.add(app, rule, mapping, ""))
        pass(); pass()
        val hash = offer("Show")
        val owner = RemoteFolderCopies.owner("studio", hash)
        // Android ended the app in the middle, many times. Each stop is not the transfer's fault.
        fun interrupted() = runBlocking {
            now += 60 * 60_000L
            RemoteStandingCopies.tick(app, "studio", binding, { true }, clock = { now }, service = {}, trees = { _, _ ->
                object : MappedTree by FileMappedTree(server) {
                    override fun open(file: MappedTree.Node, offset: Long, length: Long): java.io.InputStream {
                        if (RemoteFolderCopies.active > 0) RemoteFolderCopies.stop(app, owner)
                        return FileMappedTree(server).open(file, offset, length)
                    }
                }
            }) { client }
            for (i in 1..400) if (RemoteFolderCopies.active > 0) Thread.sleep(25)
        }
        repeat(7) { interrupted() }
        assertEquals(FolderDeliveryRecord.Phase.RETRY, RemoteFolderCopies.copies.getValue(owner).phase)
        assertFalse(owner in RemoteStandingCopies.rules!!.single().settled)
        pass()
        assertEquals(FolderDeliveryRecord.Phase.DONE, RemoteFolderCopies.copies.getValue(owner).phase)
        assertTrue("some files are not the whole transfer", TransferActionStore.shared(app).of("studio", setOf(hash)).isEmpty())
        assertEquals("only the chosen kind", listOf("a.mkv"), File(card, "Show").list()!!.toList())

        val second = offer("Second")
        val ended = RemoteFolderCopies.owner("studio", second)
        val before = card.list()!!.toSet()
        interruptedThenLeft(ended)
        pass()
        assertEquals(FolderDeliveryRecord.Phase.RETRY, RemoteFolderCopies.copies.getValue(ended).phase)
        assertEquals(before + "Second", card.list()!!.toSet())
        assertFalse(File(card, "Second/a.mkv").exists())

        // A folder that is no longer mapped stops the rule until the person continues it.
        offer("Third")
        assertTrue(RemotePathRuleStore(app).remove("studio", "/data"))
        pass()
        assertEquals(RemoteStandingCopies.NOT_MAPPED.english, RemoteStandingCopies.rules!!.single().note)
        map("content://server/tree")
        pass()
        assertFalse(File(card, "Third").exists())
        assertTrue(RemoteStandingCopies.resume(app, rule.id, null))
        pass()
        assertTrue(File(card, "Third/a.mkv").isFile)
    }

    @Test fun copiesCanBeNamedForPlexWhileTheServerKeepsItsNames() {
        val card = temp.newFolder("card")
        val route = SafRoute(WritableTreeProvider.install(card).toString(), "My card")
        assertTrue(FolderDeliveryTreeGrants.keep(app, route))
        val rule = RemoteStandingCopies.Rule("studio", binding, "/data", route.encode(), unmetered = false, charging = false, plex = true)
        assertTrue(RemoteStandingCopies.add(app, rule, map("content://server/tree"), ""))
        pass(); pass()
        offer("Show", names = listOf("Staffel 02/Show.2x01.mkv", "Staffel 02/Show.2x01.en.srt"))
        pass()
        assertEquals(setOf("Season 02/Show.s02e01.mkv", "Season 02/Show.s02e01.en.srt"),
            File(card, "Show").walk().filter { it.isFile }.map { it.relativeTo(File(card, "Show")).path }.toSet())
        assertArrayEquals(File(server, "Show/Staffel 02/Show.2x01.mkv").readBytes(), File(card, "Show/Season 02/Show.s02e01.mkv").readBytes())
        assertEquals(FolderDeliveryRecord.Phase.DONE, RemoteFolderCopies.copies.values.single().phase)
        assertEquals(RemoteStandingCopies.rules, RemoteStandingCopies.decode(RemoteStandingCopies.encode(RemoteStandingCopies.rules!!)))
    }

    @Test fun aBackgroundCheckCopiesOnlyWhereAllowedAndDoesNotRepeatAFileItCannotFinish() {
        val card = temp.newFolder("card")
        val route = SafRoute(WritableTreeProvider.install(card).toString(), "My card")
        assertTrue(FolderDeliveryTreeGrants.keep(app, route))
        val rule = RemoteStandingCopies.Rule("studio", binding, "/data", route.encode(), unmetered = false, charging = false)
        assertTrue(RemoteStandingCopies.add(app, rule, map("content://server/tree"), ""))
        pass(); pass()
        var ends = false
        var began = 0
        fun check() = runBlocking {
            now += 60 * 60_000L
            val running = java.util.concurrent.atomic.AtomicBoolean(true)
            val copies = RemoteFolderCopies.Batch()
            RemoteStandingCopies.tick(app, "studio", binding, running::get, clock = { now }, background = true,
                batch = copies,
                service = { error("Android refuses a service started from the background") }, trees = { _, _ ->
                    object : MappedTree by FileMappedTree(server) {
                        override fun open(file: MappedTree.Node, offset: Long, length: Long): java.io.InputStream {
                            if (RemoteFolderCopies.active > 0) { began++; if (ends) { running.set(false); Thread.sleep(1_100) } }
                            return FileMappedTree(server).open(file, offset, length)
                        }
                    }
                }) { client }
            kotlinx.coroutines.withTimeout(10_000L) { copies.awaitSettled() }
        }
        val first = offer("First")
        val reads = client.reads
        check()
        assertEquals("this rule does not allow it", reads, client.reads)
        assertTrue(RemoteStandingCopies.setBackground(app, rule.id, true))
        check()
        assertTrue(File(card, "First/a.mkv").isFile)
        assertEquals(FolderDeliveryRecord.Phase.DONE, RemoteFolderCopies.copies.getValue(RemoteFolderCopies.owner("studio", first)).phase)

        // Android ends the check during the first file. Later checks leave it for when Chunks is open.
        val large = RemoteFolderCopies.owner("studio", offer("Large"))
        ends = true
        check()
        assertEquals(FolderDeliveryRecord.Phase.RETRY, RemoteFolderCopies.copies.getValue(large).phase)
        assertFalse(File(card, "Large/a.mkv").exists())
        ends = false
        began = 0
        RemoteStandingCopies.restart()
        check()
        assertEquals(0, began)
        pass()
        assertTrue(File(card, "Large/a.mkv").isFile)
        check()
        assertTrue(RemoteStandingCopies.rules!!.single().begun.isEmpty())
    }

    private fun interruptedThenLeft(owner: String) = runBlocking {
        now += 60 * 60_000L
        RemoteStandingCopies.tick(app, "studio", binding, { true }, clock = { now }, service = {}, trees = { _, _ ->
            object : MappedTree by FileMappedTree(server) {
                override fun open(file: MappedTree.Node, offset: Long, length: Long): java.io.InputStream {
                    if (RemoteFolderCopies.active > 0) { RemoteStandingCopies.leave(app, owner); RemoteFolderCopies.stop(app, owner) }
                    return FileMappedTree(server).open(file, offset, length)
                }
            }
        }) { client }
        for (i in 1..400) if (RemoteFolderCopies.active > 0) Thread.sleep(25)
    }

    @Test fun aRefusedServerPasswordIsTriedOnceAndForgotten() {
        LocalOpenSsh(temp.newFolder("ssh")).use { ssh ->
            val address = SftpReadRoutes.encode(requireNotNull(SftpReadPlace.of("127.0.0.1:${ssh.port}", ssh.user, ssh.pin, server.path)))
            val mapping = map(address)
            val route = SafRoute(WritableTreeProvider.install(temp.newFolder("card")).toString(), "My card")
            assertTrue(FolderDeliveryTreeGrants.keep(app, route))
            val rule = RemoteStandingCopies.Rule("studio", binding, "/data", route.encode(), unmetered = false, charging = false)
            assertFalse("a server needs a password", RemoteStandingCopies.add(app, rule, mapping, ""))
            assertTrue(RemoteStandingCopies.add(app, rule, mapping, "wrong"))
            pass(); pass()
            offer("Show")
            pass()
            assertEquals(RemoteStandingCopies.REFUSED.english, RemoteStandingCopies.rules!!.single().note)
            assertFalse(SftpReadRoutes.signedIn(address))
            assertEquals(null, LocalFolderDeliveries.standingPassword(app, rule.id))
            assertTrue(RemoteFolderCopies.copies.isEmpty())
            // The transfer still waits for the right one.
            assertFalse(RemoteFolderCopies.owner("studio", client.listed.keys.single()) in RemoteStandingCopies.rules!!.single().settled)
            assertTrue(RemoteStandingCopies.resume(app, rule.id, "again"))
            assertEquals("again", LocalFolderDeliveries.standingPassword(app, rule.id))
        }
    }
}
