package io.github.gamesbyian.chunks

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.libtorrent4j.TorrentBuilder
import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import io.github.gamesbyian.chunks.engine.DesktopLibtorrent
import io.github.gamesbyian.chunks.engine.LocalAddResult
import io.github.gamesbyian.chunks.engine.LocalCommandOutcome
import io.github.gamesbyian.chunks.engine.LocalEngineConfig
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.engine.ResumeHostOsShadow
import io.github.gamesbyian.chunks.engine.reviewFile
import io.github.gamesbyian.chunks.engine.seedingIdentity
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import io.github.gamesbyian.chunks.storage.LocalOpenSsh
import io.github.gamesbyian.chunks.storage.SftpReadPlace
import java.io.File
import java.util.concurrent.TimeUnit
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec
import kotlin.random.Random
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

/** The real Local engine, runner, saved record and a real OpenSSH server. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35], shadows = [ResumeHostOsShadow::class])
class LocalFolderDeliveryTest {
    @get:Rule val temp = TemporaryFolder()
    private val app: Context get() = ApplicationProvider.getApplicationContext()
    private var server: LocalOpenSsh? = null
    private var engine: LocalTorrentEngine? = null
    private val passwords = ArrayList<String>()
    private val holder = LocalEngineHolder::class.java.getDeclaredField("engine").apply { isAccessible = true }

    private class Keys : SealingKeys {
        private val secret: SecretKey = SecretKeySpec(ByteArray(32) { (it * 7 + 13).toByte() }, "AES")
        override fun encryptionKey() = secret
        override fun decryptionKey(): SecretKey? = secret
        override fun erase() = Unit
    }

    @Before fun start() {
        TransferActionStore.shared(app).clear()
        DesktopLibtorrent.ensureLoaded()
        LocalFolderDeliveries.restart()
        StandingFolderDeliveries.restart()
        LocalFolderDeliveries.keys = Keys()
        engine = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0", stateDirectory = temp.newFolder("state")))
            .also { it.start(); holder.set(null, it) }
        val ssh = LocalOpenSsh(temp.newFolder("ssh")).also { server = it }
        LocalFolderDeliveries.open = { place, password ->
            SftpSession(place, password) { typed, _ -> passwords += typed; ssh.login }
        }
    }

    @After fun stop() {
        StandingFolderDeliveries.rules.orEmpty().forEach { StandingFolderDeliveries.remove(app, it.id) }
        LocalFolderDeliveries.rules.keys.toList().forEach { LocalFolderDeliveries.forget(app, it) }
        LocalFolderDeliveries.open = { place, password -> SftpSession(place, password) }
        LocalFolderDeliveries.restart()
        holder.set(null, null)
        engine?.close()
        server?.close()
    }

    private fun bytes(seed: Int, size: Int) = ByteArray(size).also { Random(seed).nextBytes(it) }

    private fun payload(label: String): File = temp.newFolder(label).also { save ->
        File(save, "Show/Subs").mkdirs()
        File(save, "Show/one.mkv").writeBytes(bytes(1, 300_000))
        File(save, "Show/Subs/en.srt").writeBytes(bytes(2, 9_000))
    }

    private fun v1(save: File) = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request("Show", listOf(
        TorrentMetainfoBuilder.Entry(listOf("one.mkv"), 300_000) { bytes(1, 300_000).inputStream() },
        TorrentMetainfoBuilder.Entry(listOf("Subs", "en.srt"), 9_000) { bytes(2, 9_000).inputStream() }), pieceLength = 16384)).torrent
        .let { (engine!!.addStoppedChecked(it, save) as LocalAddResult.AddedStopped).status }

    private fun v2(save: File): LocalTransferStatus {
        val torrent = TorrentBuilder().path(File(save, "Show")).pieceSize(16384).flags(TorrentBuilder.V2_ONLY).generate().entry().bencode()
        return (engine!!.addStoppedChecked(torrent, save, TorrentMetainfoReader.inspectV2(torrent).identity) as LocalAddResult.AddedStopped).status
    }

    private fun rule(row: LocalTransferStatus, root: File, folder: String): LocalFolderDeliveries.Rule {
        val ssh = server!!
        val place = requireNotNull(SftpReadPlace.of("127.0.0.1:${ssh.port}", ssh.user, ssh.pin, root.path))
        return LocalFolderDeliveries.Rule(requireNotNull(row.seedingIdentity()), row.infoHash, row.addedAtEpochMillis,
            SftpReadRoutes.encode(place), folder, unmetered = false, charging = false)
    }

    /** The service's repeated accepted observations. */
    private fun observeUntil(owner: String, wanted: LocalFolderDeliveries.Phase) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
        while (LocalFolderDeliveries.rules[owner]?.phase != wanted) {
            check(System.nanoTime() < deadline) { "${LocalFolderDeliveries.rules[owner]} ${server!!.log.readText()}" }
            LocalFolderDeliveryRunner.observe(app, engine!!, engine!!.list()) { true }
            Thread.sleep(50)
        }
    }

    private fun assertDelivered(folder: File) {
        assertArrayEquals(bytes(1, 300_000), File(folder, "one.mkv").readBytes())
        assertArrayEquals(bytes(2, 9_000), File(folder, "Subs/en.srt").readBytes())
        assertEquals(3, folder.walk().drop(1).count())
    }

    @Test fun aSavedDeliveryCannotFollowAReplacementRegistration() {
        val disk = temp.newFolder("replacement-disk")
        val row = v1(payload("replacement-payload"))
        val prior = rule(row, disk, "Would send").copy(added = 1L)
        assertFalse(prior.owns(row))
        assertTrue(LocalFolderDeliveries.confirm(app, prior, "secret", keepPassword = true))

        observeUntil(prior.owner, LocalFolderDeliveries.Phase.REVIEW)
        assertEquals("This torrent was removed and added again.", LocalFolderDeliveries.rules.getValue(prior.owner).note)
        assertFalse(File(disk, prior.folder).exists())
    }

    @Test fun aFinishedTransferIsDeliveredOnceAndItsPasswordIsErased() {
        val disk = temp.newFolder("disk")
        for ((name, add) in listOf("v1" to ::v1, "v2" to ::v2)) {
            val save = payload(name)
            val row = add(save)
            val rule = rule(row, disk, name)
            assertTrue(LocalFolderDeliveries.confirm(app, rule, "secret", keepPassword = true))
            repeat(4) {
                LocalFolderDeliveryRunner.observe(app, engine!!, engine!!.list()) { true }
                Thread.sleep(50)
            }
            assertFalse(LocalFolderDeliveryRunner.hasPending(app, engine!!.list()))
            assertFalse("nothing leaves before the files are complete", File(disk, name).exists())
            assertEquals(LocalCommandOutcome.VERIFIED, engine!!.recheckRegistration(row).outcome)
            // The process ended in between: the saved rule and password are enough to continue.
            LocalFolderDeliveries.restart()
            LocalFolderDeliveries.load(app)
            // The service must stay for it even before the lane starts, and must not stay afterwards.
            val inventory = engine!!.list()
            val complete = inventory.single()
            assertTrue(LocalFolderDeliveryRunner.hasPending(app, inventory))
            assertFalse(LocalFolderDeliveryRunner.hasPending(app, listOf(complete, complete)))
            observeUntil(rule.owner, LocalFolderDeliveries.Phase.DONE)
            assertFalse(LocalFolderDeliveryRunner.hasPending(app, engine!!.list()))
            assertDelivered(File(disk, name))
            assertTrue(File(save, "Show/one.mkv").isFile)
            // The finished delivery is one confirmed action of this exact transfer.
            val actions = TransferActionStore.shared(app)
            val key = io.github.gamesbyian.chunks.model.UnifiedTransferKey.fromLocal(
                io.github.gamesbyian.chunks.model.EnvironmentSnapshots.LOCAL, engine!!.list().single())
            fun of(kind: io.github.gamesbyian.chunks.model.TransferActionKind) =
                actions.of(listOf(key))[key].orEmpty().filter { it.kind == kind }.map { it.result }
            val confirmed = io.github.gamesbyian.chunks.model.TransferActionResult.VERIFIED
            assertEquals(listOf(confirmed), of(io.github.gamesbyian.chunks.model.TransferActionKind.DELIVER))
            // A pass that wrote nothing adds nothing, and a partial one is never confirmed.
            val extract = io.github.gamesbyian.chunks.model.TransferActionKind.EXTRACT
            recordSavedFiles(engine!!, row.infoHash, extract, 0, all = true)
            recordSavedFiles(engine!!, row.infoHash, extract, 2, all = false)
            recordSavedFiles(engine!!, row.infoHash, extract, 2, all = true)
            assertEquals(listOf(io.github.gamesbyian.chunks.model.TransferActionResult.UNCERTAIN, confirmed), of(extract))
            assertTrue(app.getSharedPreferences("folder_delivery_sign_in", Context.MODE_PRIVATE).all.isEmpty())
            val record = File(app.noBackupFilesDir, "folder-deliveries").listFiles().orEmpty().joinToString { it.readText() }
            assertFalse(record, "secret" in record)
            engine!!.removeKeepingData(row.infoHash)
        }
        assertEquals(setOf("secret"), passwords.toSet())
    }

    @Test fun aStandingRuleDeliversEachNewDownloadOnceAndNothingFinishedBefore() {
        val disk = temp.newFolder("disk")
        val finished = v1(payload("before"))
        assertEquals(LocalCommandOutcome.VERIFIED, engine!!.recheckRegistration(finished).outcome)
        val ssh = server!!
        val route = SftpReadRoutes.encode(requireNotNull(SftpReadPlace.of("127.0.0.1:${ssh.port}", ssh.user, ssh.pin, disk.path)))
        val real = LocalFolderDeliveries.open
        LocalFolderDeliveries.open = { place, password ->
            if (password == "secret") real(place, password)
            else SftpSession(place, password) { typed, _ -> passwords += typed; throw net.schmizz.sshj.userauth.UserAuthException("no") }
        }
        val rule = StandingFolderDeliveries.Standing(route, null, unmetered = false, charging = false)
        assertTrue(StandingFolderDeliveries.add(app, rule, "wrong"))
        assertFalse("the same rule twice", StandingFolderDeliveries.add(app, rule.copy(id = "other"), "wrong"))
        val seeder = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0", stateDirectory = temp.newFolder("seed-state"),
            allowMultipleConnectionsPerIp = true, rateLimitLocalPeers = true)).also { it.start() }
        fun observe() {
            org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(100))
            LocalFolderDeliveryRunner.observe(app, engine!!, engine!!.list()) { true }
        }
        fun until(what: String, met: () -> Boolean) {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
            while (!met()) {
                check(System.nanoTime() < deadline) { "$what ${LocalFolderDeliveries.rules.values.map { it.folder to it.phase }} ${engine!!.list()}" }
                observe()
                Thread.sleep(50)
            }
        }
        try {
            val seeds = temp.newFolder("seeds")
            fun offer(name: String, seed: Int): ByteArray {
                File(seeds, name).writeBytes(bytes(seed, 200_000))
                val torrent = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request(name, listOf(
                    TorrentMetainfoBuilder.Entry(listOf(name), 200_000) { bytes(seed, 200_000).inputStream() }), pieceLength = 16384)).torrent
                val row = (seeder.addStoppedChecked(torrent, seeds) as LocalAddResult.AddedStopped).status
                assertEquals(LocalCommandOutcome.VERIFIED, seeder.recheckRegistration(row).outcome)
                seeder.resume(row.infoHash)
                return torrent
            }
            fun download(label: String, torrent: ByteArray): LocalTransferStatus {
                until("a seeder port") { seeder.listenPort() > 0 }
                val row = (engine!!.addStopped(torrent, temp.newFolder(label),
                    listOf(java.net.InetSocketAddress("127.0.0.1", seeder.listenPort()))) as LocalAddResult.AddedStopped).status
                engine!!.resume(row.infoHash)
                return row
            }
            fun phase(row: LocalTransferStatus) = LocalFolderDeliveries.rules[row.seedingIdentity()]?.phase
            val first = download("first", offer("one.bin", 11))
            until("the refusal") { phase(first) == LocalFolderDeliveries.Phase.SIGN_IN }
            assertEquals(StandingFolderDeliveries.REFUSED, StandingFolderDeliveries.rules!!.single().problem)
            val second = download("second", offer("two.bin", 12))
            until("the second download") { engine!!.status(second.infoHash)?.progressPpm == 1_000_000 }
            repeat(70) { observe(); Thread.sleep(50) }
            assertEquals("a refused password is tried once", listOf("wrong"), passwords.distinct().also { assertEquals(1, passwords.size) })
            assertEquals(null, phase(second))
            assertEquals(emptyList<String>(), disk.list().orEmpty().toList())

            // After a restart the right password serves the one that asked and the one that finished meanwhile.
            LocalFolderDeliveries.restart()
            StandingFolderDeliveries.restart()
            observe()
            assertTrue(StandingFolderDeliveries.signIn(app, rule.id, "secret"))
            until("both deliveries") { phase(first) == LocalFolderDeliveries.Phase.DONE && phase(second) == LocalFolderDeliveries.Phase.DONE }
            assertArrayEquals(bytes(11, 200_000), File(disk, "one.bin/one.bin").readBytes())
            assertArrayEquals(bytes(12, 200_000), File(disk, "two.bin/two.bin").readBytes())
            assertEquals(setOf("one.bin", "two.bin"), disk.list().orEmpty().toSet())
            assertEquals("finished before the rule", null, phase(finished))
            val saved = File(app.noBackupFilesDir, "standing-folder-deliveries.json").readText()
            assertFalse(saved, "secret" in saved || "one.bin" in saved)

            // A file chosen after its delivery is added to the same folder, and what was there stays.
            File(seeds, "set").mkdirs()
            val parts = mapOf("a.bin" to 13, "b.bin" to 14)
            parts.forEach { (name, seed) -> File(seeds, "set/$name").writeBytes(bytes(seed, 200_000)) }
            val set = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request("set", parts.map { (name, seed) ->
                TorrentMetainfoBuilder.Entry(listOf(name), 200_000) { bytes(seed, 200_000).inputStream() } }, pieceLength = 16384)).torrent
            val source = (seeder.addStoppedChecked(set, seeds) as LocalAddResult.AddedStopped).status
            assertEquals(LocalCommandOutcome.VERIFIED, seeder.recheckRegistration(source).outcome)
            seeder.resume(source.infoHash)
            val third = (engine!!.addStopped(set, temp.newFolder("third"),
                listOf(java.net.InetSocketAddress("127.0.0.1", seeder.listenPort()))) as LocalAddResult.AddedStopped).status
            val skippedFile = engine!!.reviewFile(third.infoHash, 1)
            assertEquals(LocalCommandOutcome.VERIFIED, engine!!.setFileWanted(third.infoHash, skippedFile, false))
            engine!!.resume(third.infoHash)
            until("the first file") { phase(third) == LocalFolderDeliveries.Phase.DONE }
            val delivered = LocalFolderDeliveries.rules.getValue(third.seedingIdentity()!!)
            assertEquals(delivered, LocalFolderDeliveries.decode(LocalFolderDeliveries.encode(delivered)))
            assertEquals(listOf("a.bin"), File(disk, "set").list().orEmpty().toList())
            val written = File(disk, "set/a.bin").lastModified()
            // The first seeder's connection has closed, and its address may not be tried again for a minute.
            LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.2:0", stateDirectory = temp.newFolder("seed-again"),
                allowMultipleConnectionsPerIp = true, rateLimitLocalPeers = true)).use { fresh ->
                fresh.start()
                val again = (fresh.addStoppedChecked(set, seeds) as LocalAddResult.AddedStopped).status
                assertEquals(LocalCommandOutcome.VERIFIED, fresh.recheckRegistration(again).outcome)
                fresh.resume(again.infoHash)
                until("a fresh port") { fresh.listenPort() > 0 }
                val reviewedFile = engine!!.reviewFile(third.infoHash, skippedFile.index)
                assertEquals(LocalCommandOutcome.VERIFIED, engine!!.setFileWanted(third.infoHash, reviewedFile, true))
                engine!!.connectPeer(third.infoHash, java.net.InetSocketAddress("127.0.0.2", fresh.listenPort()))
                until("the added file") { File(disk, "set/b.bin").isFile && phase(third) == LocalFolderDeliveries.Phase.DONE }
            }
            parts.forEach { (name, seed) -> assertArrayEquals(bytes(seed, 200_000), File(disk, "set/$name").readBytes()) }
            assertEquals(written, File(disk, "set/a.bin").lastModified())
            val again = LocalFolderDeliveries.rules.getValue(third.seedingIdentity()!!).id
            repeat(70) { observe(); Thread.sleep(50) }
            assertEquals("delivered once", again, LocalFolderDeliveries.rules.getValue(third.seedingIdentity()!!).id)

            // Clearing one result is final, and removing the transfer clears the other.
            LocalFolderDeliveries.forget(app, first.seedingIdentity()!!)
            engine!!.removeKeepingData(second.infoHash)
            until("the cleared record") { phase(second) == null }
            repeat(70) { observe(); Thread.sleep(50) }
            assertEquals(null, phase(first))
            assertTrue(StandingFolderDeliveries.remove(app, rule.id))
            assertTrue(app.getSharedPreferences("folder_delivery_sign_in", Context.MODE_PRIVATE).all.isEmpty())
        } finally { seeder.close() }
    }

    @Test fun aFinishedTransferGoesToAChosenFolderWithoutAPasswordAndGivesAccessBack() {
        val disk = temp.newFolder("card")
        val tree = io.github.gamesbyian.chunks.storage.WritableTreeProvider.install(disk)
        val resolver = app.contentResolver
        val route = io.github.gamesbyian.chunks.storage.SafRoute(tree.toString(),
            io.github.gamesbyian.chunks.storage.SafRoute.label(resolver, tree))
        assertEquals("My card", route.label)
        assertEquals(route, io.github.gamesbyian.chunks.storage.SafRoute.of(route.encode()))
        val row = v1(payload("one"))
        assertEquals(LocalCommandOutcome.VERIFIED, engine!!.recheckRegistration(row).outcome)
        val rule = LocalFolderDeliveries.Rule(requireNotNull(row.seedingIdentity()), row.infoHash, row.addedAtEpochMillis,
            route.encode(), "Show", unmetered = false, charging = false)
        assertTrue(FolderDeliveryTreeGrants.keep(app, route))
        assertTrue(LocalFolderDeliveries.confirm(app, rule, "", keepPassword = false))
        LocalFolderDeliveries.restart()
        StandingFolderDeliveries.load(app)
        LocalFolderDeliveries.load(app)
        observeUntil(rule.owner, LocalFolderDeliveries.Phase.DONE)
        assertDelivered(File(disk, "Show"))
        // Another folder feature that ends does not take the access away.
        AndroidTreeReadGrants.releaseUnused(app, tree)
        assertTrue(AndroidTreeReadGrants.hasRead(app, tree))
        // A changed copy is replaced only after the review, with no sign-in.
        File(disk, "Show/one.mkv").writeText("changed")
        assertTrue(LocalFolderDeliveries.update(app, rule.owner, "", keepPassword = false))
        observeUntil(rule.owner, LocalFolderDeliveries.Phase.REVIEW)
        val review = LocalFolderDeliveries.rules.getValue(rule.owner)
        assertEquals("changed", File(disk, "Show/one.mkv").readText())
        assertTrue(LocalFolderDeliveries.replace(app, rule.owner, review.id, review.state.held, review.state.held.keys))
        observeUntil(rule.owner, LocalFolderDeliveries.Phase.DONE)
        assertDelivered(File(disk, "Show"))
        // Without access nothing is tried again and again.
        resolver.releasePersistableUriPermission(tree, io.github.gamesbyian.chunks.storage.SafRoute.FLAGS)
        assertTrue(LocalFolderDeliveries.update(app, rule.owner, "", keepPassword = false))
        observeUntil(rule.owner, LocalFolderDeliveries.Phase.REVIEW)
        assertTrue(FolderDeliveryTreeGrants.keep(app, route))
        LocalFolderDeliveries.forget(app, rule.owner)
        assertTrue(resolver.persistedUriPermissions.isEmpty())
        assertDelivered(File(disk, "Show"))
    }

    @Test fun onlyTheChosenKindOfFileIsDelivered() {
        val disk = temp.newFolder("card")
        val route = io.github.gamesbyian.chunks.storage.SafRoute(
            io.github.gamesbyian.chunks.storage.WritableTreeProvider.install(disk).toString(), "My card")
        val save = temp.newFolder("kinds")
        val contents = mapOf("one.MKV" to 300_000, "readme.txt" to 900, "Subs/en.srt" to 9_000, "cover.jpg" to 5_000)
        contents.entries.forEachIndexed { seed, (path, size) ->
            File(save, "Show/$path").apply { parentFile!!.mkdirs() }.writeBytes(bytes(seed, size)) }
        val torrent = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request("Show", contents.entries.mapIndexed { seed, (path, size) ->
            TorrentMetainfoBuilder.Entry(path.split('/'), size.toLong()) { bytes(seed, size).inputStream() } }, pieceLength = 16384)).torrent
        val row = (engine!!.addStoppedChecked(torrent, save) as LocalAddResult.AddedStopped).status
        assertEquals(LocalCommandOutcome.VERIFIED, engine!!.recheckRegistration(row).outcome)
        fun rule(files: LocalFolderDeliveries.Files, folder: String, standing: String? = null) = LocalFolderDeliveries.Rule(
            requireNotNull(row.seedingIdentity()), row.infoHash, row.addedAtEpochMillis, route.encode(), folder,
            unmetered = false, charging = false, files = files, standing = standing)
        assertTrue(FolderDeliveryTreeGrants.keep(app, route))
        val video = rule(LocalFolderDeliveries.Files.VIDEO, "Video")
        assertTrue(LocalFolderDeliveries.confirm(app, video, "", keepPassword = false))
        // The choice survives a restart. A delivery saved before it existed sends everything.
        LocalFolderDeliveries.restart()
        StandingFolderDeliveries.load(app)
        LocalFolderDeliveries.load(app)
        assertEquals(LocalFolderDeliveries.Files.VIDEO, LocalFolderDeliveries.rules.getValue(video.owner).files)
        assertEquals(LocalFolderDeliveries.Files.ALL, LocalFolderDeliveries.decode(LocalFolderDeliveries.encode(video).apply { remove("files") }).files)
        val standing = StandingFolderDeliveries.Standing(route.encode(), null, false, false, files = LocalFolderDeliveries.Files.MUSIC)
        assertEquals(listOf(standing), StandingFolderDeliveries.decode(StandingFolderDeliveries.encode(listOf(standing))))
        observeUntil(video.owner, LocalFolderDeliveries.Phase.DONE)
        assertEquals(setOf("one.MKV", "Subs", "en.srt"), File(disk, "Video").walk().drop(1).map { it.name }.toSet())

        // With none of the chosen files, one's own delivery says so and a standing rule leaves the download alone.
        LocalFolderDeliveries.forget(app, video.owner)
        assertTrue(FolderDeliveryTreeGrants.keep(app, route))
        assertTrue(LocalFolderDeliveries.confirm(app, rule(LocalFolderDeliveries.Files.MUSIC, "Music"), "", keepPassword = false))
        observeUntil(video.owner, LocalFolderDeliveries.Phase.REVIEW)
        assertTrue(LocalFolderDeliveries.rules.getValue(video.owner).note!!.contains("none of the chosen files"))
        LocalFolderDeliveries.forget(app, video.owner)
        assertTrue(LocalFolderDeliveries.arm(app, rule(LocalFolderDeliveries.Files.MUSIC, "Music", "gone"), ""))
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
        while (LocalFolderDeliveries.rules[video.owner] != null) {
            check(System.nanoTime() < deadline)
            LocalFolderDeliveryRunner.observe(app, engine!!, engine!!.list()) { true }
            Thread.sleep(50)
        }
        assertEquals(listOf("Video"), disk.list()!!.toList())
        assertTrue("music" , LocalFolderDeliveries.Files.MUSIC.takes("A/b.FLAC") && !LocalFolderDeliveries.Files.MUSIC.takes("a.flac/b"))
    }

    @Test fun aDeliveryCanNameItsCopiesForPlexAndTheTransferKeepsItsNames() {
        val disk = temp.newFolder("disk")
        val save = temp.newFolder("save")
        val files = linkedMapOf("Staffel 01/Show.1x01.mkv" to 200_000, "Staffel 01/Show.1x01.de.srt" to 5_000, "notes.nfo" to 100)
        for ((path, size) in files) File(save, "Show/$path").apply { parentFile!!.mkdirs() }.writeBytes(bytes(size, size))
        val torrent = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request("Show", files.map { (path, size) ->
            TorrentMetainfoBuilder.Entry(path.split('/'), size.toLong()) { bytes(size, size).inputStream() } }, pieceLength = 16384)).torrent
        val row = (engine!!.addStoppedChecked(torrent, save) as LocalAddResult.AddedStopped).status
        assertEquals(LocalCommandOutcome.VERIFIED, engine!!.recheckRegistration(row).outcome)
        val rule = rule(row, disk, "Show").copy(plex = true)
        assertTrue(LocalFolderDeliveries.confirm(app, rule, "secret", keepPassword = true))
        LocalFolderDeliveries.restart()
        observeUntil(rule.owner, LocalFolderDeliveries.Phase.DONE)
        assertEquals(setOf("Season 01/Show.s01e01.mkv", "Season 01/Show.s01e01.de.srt", "notes.nfo"),
            File(disk, "Show").walk().filter { it.isFile }.map { it.relativeTo(File(disk, "Show")).path }.toSet())
        assertArrayEquals(bytes(200_000, 200_000), File(disk, "Show/Season 01/Show.s01e01.mkv").readBytes())
        assertEquals(files.keys.map { "Show/$it" }.toSet(), engine!!.files(row.infoHash)!!.map { it.path }.toSet())
        assertTrue(files.keys.all { File(save, "Show/$it").isFile })
    }

    @Test fun aRestartWithoutASavedPasswordAsksAgainAndATakenFolderNeedsReview() {
        val disk = temp.newFolder("disk")
        val row = v1(payload("one"))
        assertEquals(LocalCommandOutcome.VERIFIED, engine!!.recheckRegistration(row).outcome)
        val taken = File(disk, "taken").apply { mkdir() }
        val refused = rule(row, disk, "taken")
        assertTrue(LocalFolderDeliveries.confirm(app, refused, "secret", keepPassword = false))
        assertFalse("one unfinished delivery per transfer",
            LocalFolderDeliveries.confirm(app, rule(row, disk, "other"), "secret", keepPassword = false))
        LocalFolderDeliveries.restart()
        LocalFolderDeliveries.load(app)
        observeUntil(refused.owner, LocalFolderDeliveries.Phase.SIGN_IN)
        assertFalse(LocalFolderDeliveryRunner.hasPending(app, engine!!.list()))
        assertTrue(LocalFolderDeliveries.signIn(app, refused.owner, "again"))
        observeUntil(refused.owner, LocalFolderDeliveries.Phase.REVIEW)
        assertEquals(0, taken.list()!!.size)
        // The person frees the name and asks for another try.
        assertTrue(taken.delete())
        LocalFolderDeliveries.again(app, refused.owner)
        observeUntil(refused.owner, LocalFolderDeliveries.Phase.SIGN_IN)
        assertTrue(LocalFolderDeliveries.signIn(app, refused.owner, "again"))
        observeUntil(refused.owner, LocalFolderDeliveries.Phase.DONE)
        assertDelivered(taken)
        assertEquals(setOf("again"), passwords.toSet())
    }

    @Test fun endingADeliveryCanRemoveOnlyItsOwnUnfinishedFile() {
        val disk = temp.newFolder("disk")
        val row = v1(payload("one"))
        val folder = File(disk, "ended").apply { mkdir() }
        val part = File(folder, ".chunks-left.part").apply { writeBytes(bytes(1, 120_000)) }
        val other = File(folder, ".chunks-other.part").apply { writeText("keep") }
        val finished = File(folder, "done.mkv").apply { writeText("keep") }
        val rule = rule(row, disk, "ended").copy(state = io.github.gamesbyian.chunks.storage.FolderDelivery.State(
            io.github.gamesbyian.chunks.storage.FolderDelivery.Folder.CREATED, part.name, "one.mkv"))
        assertTrue(LocalFolderDeliveries.confirm(app, rule, "secret", keepPassword = false))
        // After a restart nothing can be removed until the person signs in, and the delivery stays.
        LocalFolderDeliveries.restart()
        LocalFolderDeliveries.load(app)
        assertFalse(LocalFolderDeliveryRunner.end(app, rule.owner))
        assertTrue(part.exists())
        assertTrue(LocalFolderDeliveryRunner.end(app, rule.owner, "secret"))
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
        while (rule.owner in LocalFolderDeliveries.rules && System.nanoTime() < deadline) Thread.sleep(20)
        assertFalse(rule.owner in LocalFolderDeliveries.rules)
        assertFalse(part.exists())
        assertEquals("keep", other.readText())
        assertEquals("keep", finished.readText())

        // Something else took the private name: it stays, and the person is told.
        assertTrue(part.mkdir())
        assertTrue(LocalFolderDeliveries.confirm(app, rule, "secret", keepPassword = false))
        assertTrue(LocalFolderDeliveryRunner.end(app, rule.owner))
        while (LocalFolderDeliveries.rules[rule.owner]?.phase != LocalFolderDeliveries.Phase.REVIEW &&
            System.nanoTime() < deadline) Thread.sleep(20)
        assertEquals(LocalFolderDeliveries.Phase.REVIEW, LocalFolderDeliveries.rules[rule.owner]?.phase)
        assertTrue(part.isDirectory)
    }

    @Test fun removingTheTransferEndsItsDelivery() {
        val disk = temp.newFolder("disk")
        val row = v1(payload("one"))
        val rule = rule(row, disk, "never")
        assertTrue(LocalFolderDeliveries.confirm(app, rule, "secret", keepPassword = true))
        engine!!.removeKeepingData(row.infoHash)
        observeUntil(rule.owner, LocalFolderDeliveries.Phase.REVIEW)
        assertFalse(File(disk, "never").exists())
        assertTrue(app.getSharedPreferences("folder_delivery_sign_in", Context.MODE_PRIVATE).all.isEmpty())
    }

    @Test fun anUnfinishedFileIsContinuedOnlyWhenItsBytesMatchAndADeliveredFolderCanBeUpdated() {
        val disk = temp.newFolder("disk")
        val row = v1(payload("one"))
        assertEquals(LocalCommandOutcome.VERIFIED, engine!!.recheckRegistration(row).outcome)
        for ((name, held) in listOf("kept" to bytes(1, 120_000), "damaged" to ByteArray(120_000),
            "longer" to ByteArray(300_001))) {
            // As after a kill during the first file: the folder and a partial private file are on the server.
            val folder = File(disk, name).apply { mkdir() }
            val part = File(folder, ".chunks-left.part").apply { writeBytes(held) }
            // A second name holds the old file, so its number cannot be given to a new one.
            java.nio.file.Files.createLink(File(disk, "$name.link").toPath(), part.toPath())
            val inode = java.nio.file.Files.getAttribute(part.toPath(), "unix:ino")
            val rule = rule(row, disk, name).copy(state = io.github.gamesbyian.chunks.storage.FolderDelivery.State(
                io.github.gamesbyian.chunks.storage.FolderDelivery.Folder.CREATED, part.name, "one.mkv"))
            assertTrue(LocalFolderDeliveries.confirm(app, rule, "secret", keepPassword = false))
            observeUntil(rule.owner, LocalFolderDeliveries.Phase.DONE)
            assertDelivered(folder)
            // Only a matching start is continued in the same file.
            assertEquals(name, name == "kept",
                inode == java.nio.file.Files.getAttribute(File(folder, "one.mkv").toPath(), "unix:ino"))
            LocalFolderDeliveries.forget(app, rule.owner)
        }

        // A file removed from the server is sent again; the others are only read back.
        val rule = rule(row, disk, "update")
        assertTrue(LocalFolderDeliveries.confirm(app, rule, "secret", keepPassword = false))
        observeUntil(rule.owner, LocalFolderDeliveries.Phase.DONE)
        val folder = File(disk, "update")
        assertTrue(File(folder, "Subs/en.srt").delete())
        assertTrue(LocalFolderDeliveries.update(app, rule.owner, "secret", keepPassword = false))
        observeUntil(rule.owner, LocalFolderDeliveries.Phase.DONE)
        assertDelivered(folder)
        // Something else changed there: nothing is replaced and the person decides.
        File(folder, "one.mkv").writeBytes(bytes(3, 300_000))
        assertTrue(LocalFolderDeliveries.update(app, rule.owner, "secret", keepPassword = false))
        observeUntil(rule.owner, LocalFolderDeliveries.Phase.REVIEW)
        assertArrayEquals(bytes(3, 300_000), File(folder, "one.mkv").readBytes())
        assertFalse(LocalFolderDeliveries.update(app, rule.owner, "secret", keepPassword = false))
        // The review survives a restart. Only this exact review can allow the exact file to be replaced.
        val before = LocalFolderDeliveries.rules.getValue(rule.owner)
        LocalFolderDeliveries.restart()
        LocalFolderDeliveries.load(app)
        val review = LocalFolderDeliveries.rules.getValue(rule.owner)
        assertEquals(before, review)
        val held = review.state.held
        assertEquals(setOf("one.mkv"), held.keys)
        assertFalse(LocalFolderDeliveries.replace(app, rule.owner, "other", held, held.keys))
        assertFalse(LocalFolderDeliveries.replace(app, rule.owner, review.id, emptyMap(), held.keys))
        assertFalse(LocalFolderDeliveries.replace(app, rule.owner, review.id, held, setOf("Subs/en.srt")))
        assertTrue(LocalFolderDeliveries.replace(app, rule.owner, review.id, held, held.keys))
        observeUntil(rule.owner, LocalFolderDeliveries.Phase.SIGN_IN)
        assertTrue(LocalFolderDeliveries.signIn(app, rule.owner, "secret"))
        observeUntil(rule.owner, LocalFolderDeliveries.Phase.DONE)
        assertDelivered(folder)
    }
}
