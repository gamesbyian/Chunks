package io.github.gamesbyian.chunks.engine

import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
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
import org.libtorrent4j.TorrentBuilder

/**
 * O103, Local engine-backed file rename against real libtorrent. A complete stopped file is
 * renamed in its own folder through the engine: the bytes keep their inode, a native stopped
 * check re-verifies them, the name survives a cold restart through the retained exact map, and
 * a real peer downloads the declared layout from the renamed file. Collisions, unsafe names
 * and stale reviews change nothing, and an interrupted rename is reconciled from the durable
 * snapshot without replacing any file.
 */
class LocalFileRenameEngineTest {
    @get:Rule val temp = TemporaryFolder()
    private val engines = ArrayList<LocalTorrentEngine>()

    @Before fun native() = DesktopLibtorrent.ensureLoaded()
    @After fun stop() { engines.forEach { runCatching { it.close() } } }

    private fun engine(state: File? = null, renameRoot: File = temp.root) = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0",
        allowMultipleConnectionsPerIp = true, enableDht = false, enableLsd = false, enablePortMapping = false,
        stateDirectory = state, fileRenameRoots = { listOf(renameRoot) })).also { it.start(); engines += it }

    private fun wait(timeoutMs: Long, condition: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) { if (condition()) return; Thread.sleep(100) }
        throw AssertionError("Timed out")
    }

    private fun snapshot(root: File): Map<String, Pair<Long, Long>> =
        root.walkTopDown().filter { it.isFile }.associate { it.relativeTo(root).path to (it.length() to it.lastModified()) }

    private fun identity(file: File): Any? =
        Files.readAttributes(file.toPath(), java.nio.file.attribute.BasicFileAttributes::class.java).fileKey()

    private class Fixture(val place: File, val torrent: ByteArray, val episode: ByteArray, val notes: ByteArray)

    private val declared = "Show/Season 1/Show.S01E01.1080p.WEB.x264-GRP.mkv"
    private val plexName = "Show - S01E01 - Pilot.1080p.WEB.x264-GRP.mkv"
    private val renamed = "Show/Season 1/$plexName"

    private fun fixture(): Fixture {
        val place = temp.newFolder("Chunks Downloads")
        val show = File(place, "Show").apply { mkdirs() }
        val episode = ByteArray(200 * 1024 + 123).also { Random(31).nextBytes(it) }
        val notes = ByteArray(90 * 1024 + 7).also { Random(32).nextBytes(it) }
        File(place, declared).apply { parentFile.mkdirs() }.writeBytes(episode)
        File(show, "notes.txt").writeBytes(notes)
        val torrent = TorrentBuilder().path(show).pieceSize(16 * 1024).flags(TorrentBuilder.V1_ONLY)
            .generate().entry().bencode()
        return Fixture(place, torrent, episode, notes)
    }

    private fun seededAndStopped(device: LocalTorrentEngine, f: Fixture): String {
        val hash = (device.addStoppedChecked(f.torrent, f.place) as LocalAddResult.AddedStopped).status.infoHash
        assertEquals(LocalCommandOutcome.VERIFIED, device.resume(hash).outcome)
        wait(30_000) { device.status(hash)?.state == LocalTransferState.SEEDING }
        assertEquals(LocalCommandOutcome.VERIFIED, device.pause(hash).outcome)
        return hash
    }

    private fun episodeIndex(device: LocalTorrentEngine, hash: String) =
        device.files(hash)!!.single { it.path.endsWith(".mkv") }.index

    private fun LocalTorrentEngine.renameFile(
        hash: String, token: String, place: String, index: Int, newName: String
    ): LocalFileRelink {
        val owner = LocalFolderOwner(io.github.gamesbyian.chunks.model.TorrentIdentity(hash, null), token, place)
        val source = files(hash)?.singleOrNull { it.index == index }?.let { LocalRenameSource.capture(owner, it) }
            ?: return LocalFileRelink.Refused("No reviewed file")
        return renameFile(source, newName)
    }

    @Test fun pendingJobNamesRequireExactNativeRenamedRegistrationAndNeverMoveFiles() {
        val f = fixture()
        val device = engine(temp.newFolder("state"))
        val hash = seededAndStopped(device, f)
        val row = requireNotNull(device.status(hash))
        val index = episodeIndex(device, hash)
        val origin = io.github.gamesbyian.chunks.rpc.LocalJobRegistration(row.nativeReviewToken, row.savePath)
        fun names(owner: io.github.gamesbyian.chunks.rpc.LocalJobRegistration = origin, allowed: Boolean = true) =
            io.github.gamesbyian.chunks.PendingRouteName.capture(device, hash, owner) { allowed }
        assertTrue(names().isEmpty())
        val change = device.renameFile(hash, row.nativeReviewToken, row.savePath, index, plexName)
        assertTrue(change is LocalFileRelink.Relinked && change.verified)
        val before = snapshot(f.place)
        assertTrue(names(origin.copy(token = "changed")).isEmpty())
        assertTrue(names(allowed = false).isEmpty())
        val fresh = requireNotNull(device.status(hash))
        val reviewed = origin.copy(token = fresh.nativeReviewToken, place = fresh.savePath)
        if (reviewed != origin) assertTrue(names(origin).isEmpty())
        val mapping = names(reviewed).single()
        assertEquals(index, mapping.index)
        assertEquals(declared.substringAfterLast('/'), mapping.original)
        assertEquals(plexName, mapping.desired)
        assertEquals(before, snapshot(f.place))
    }

    @Test fun movedMappedFolderNeedsTheOriginalFileAndACheckEvenAcrossRestart() {
        val f = fixture()
        val state = temp.newFolder("state")
        val device = engine(state)
        val hash = seededAndStopped(device, f)
        val row = requireNotNull(device.status(hash))
        val index = episodeIndex(device, hash)
        val change = device.renameFile(hash, row.nativeReviewToken, row.savePath, index, plexName)
        assertTrue(change is LocalFileRelink.Relinked && change.verified)
        val search = temp.newFolder("Search")
        val archive = File(search, "Archive")
        assertTrue(f.place.renameTo(archive))
        fun find() = (device.findMovedFolder(hash, listOf(search)) as LocalMovedFolderFinder.Result.Found)
            .candidates.single()
        val file = File(archive, renamed)
        val held = File(archive, "held")
        Files.move(file.toPath(), held.toPath())
        file.writeBytes(f.episode)
        val wrong = find()
        assertTrue(device.rebindMovedFolder(hash, wrong) is LocalMovedFolderRebind.Refused)
        assertTrue(file.delete())
        Files.move(held.toPath(), file.toPath())
        val candidate = find()
        val before = snapshot(search)
        val result = device.rebindMovedFolder(hash, candidate)
        assertTrue("$result", result is LocalMovedFolderRebind.Rebound && result.persisted && result.untouched)
        assertTrue(device.rebindMovedFolder(hash, candidate) is LocalMovedFolderRebind.Refused)
        assertEquals(LocalCommandOutcome.REFUSED, device.resume(hash).outcome)
        device.close()
        engines.remove(device)
        val cold = engine(state)
        val restored = requireNotNull(cold.status(hash))
        assertEquals(archive.canonicalPath, File(restored.savePath).canonicalPath)
        assertEquals(renamed, requireNotNull(cold.files(hash)).single { it.index == index }.path)
        assertEquals(LocalCommandOutcome.REFUSED, cold.resume(hash).outcome)
        assertEquals(LocalCommandOutcome.REFUSED, cold.recheckRebound(candidate).outcome)
        assertEquals(1_000_000, cold.recheckRegistration(restored).status?.progressPpm)
        assertEquals(before, snapshot(search))
        cold.close()
        engines.remove(cold)
        val checked = engine(state)
        assertEquals(LocalCommandOutcome.VERIFIED, checked.resume(hash).outcome)
        wait(30_000) { checked.status(hash)?.state == LocalTransferState.SEEDING }
        assertArrayEquals(f.episode, file.readBytes())
        assertFalse(File(archive, declared).exists())
    }

    @Test fun aReplacementCannotBeAdoptedByRenamingItOrItsSibling() {
        val f = fixture()
        val device = engine(temp.newFolder("state"))
        val hash = seededAndStopped(device, f)
        val index = episodeIndex(device, hash)
        fun change(at: Int, name: String): LocalFileRelink {
            val row = requireNotNull(device.status(hash))
            return device.renameFile(hash, row.nativeReviewToken, row.savePath, at, name)
        }
        assertTrue((change(index, plexName) as LocalFileRelink.Relinked).verified)
        val sibling = requireNotNull(device.files(hash)).single { it.path == "Show/notes.txt" }.index
        val file = File(f.place, renamed)
        val held = File(f.place, "held")
        Files.move(file.toPath(), held.toPath())
        file.writeBytes(f.episode)
        val before = snapshot(f.place)
        assertTrue(change(index, "another.mkv") is LocalFileRelink.Refused)
        assertTrue(change(sibling, "readme.txt") is LocalFileRelink.Refused)
        assertEquals(before, snapshot(f.place))
        assertTrue(file.delete())
        Files.move(held.toPath(), file.toPath())
        assertTrue((change(sibling, "readme.txt") as LocalFileRelink.Relinked).verified)
        assertArrayEquals(f.notes, File(f.place, "Show/readme.txt").readBytes())
        assertArrayEquals(f.episode, file.readBytes())
    }

    @Test fun returningTheLastMappedFileToItsDeclaredNameKeepsProofAfterRestart() {
        val f = fixture()
        val state = temp.newFolder("state")
        val device = engine(state)
        val hash = seededAndStopped(device, f)
        val index = episodeIndex(device, hash)
        val original = File(f.place, declared)
        val backing = identity(original)
        fun change(name: String): LocalFileRelink {
            val row = requireNotNull(device.status(hash))
            return device.renameFile(hash, row.nativeReviewToken, row.savePath, index, name)
        }
        val first = change(plexName)
        assertTrue(first is LocalFileRelink.Relinked && first.verified)
        fun names(): Map<Int, String> {
            val row = requireNotNull(device.status(hash))
            val proof = requireNotNull(device.readVerifiedInfohashes(hash))
            val owner = LocalFolderOwner(proof.identity, row.nativeReviewToken, row.savePath)
            assertTrue(device.originalNamesForRename(owner.copy(token = "stale")).isEmpty())
            return device.originalNamesForRename(owner)
        }
        assertEquals(mapOf(index to original.name), names())
        original.writeText("canary")
        assertTrue(change(original.name) is LocalFileRelink.Refused)
        assertEquals("canary", original.readText())
        assertTrue(original.delete())
        val result = change(original.name)
        assertTrue("$result", result is LocalFileRelink.Relinked && result.verified)
        assertTrue(names().isEmpty())
        assertEquals(backing, identity(original))
        assertArrayEquals(f.episode, original.readBytes())
        assertFalse(File(f.place, renamed).exists())
        assertTrue(device.saveResumeDataFor(hash))
        device.close()
        val cold = engine(state)
        val row = requireNotNull(cold.status(hash))
        assertTrue(row.stopped)
        assertEquals(declared, cold.files(hash)!!.single { it.index == index }.path)
        assertEquals(1_000_000, cold.recheckRegistration(row).status?.progressPpm)
        assertArrayEquals(f.episode, original.readBytes())
    }

    @Test fun replacementAfterReviewCannotBeRenamedEvenWithTheSameSizeAndTime() {
        val f = fixture()
        val state = temp.newFolder("state")
        val device = engine(state)
        val hash = seededAndStopped(device, f)
        val review = requireNotNull(device.status(hash))
        val file = requireNotNull(device.files(hash)).single { it.index == episodeIndex(device, hash) }
        val owner = LocalFolderOwner(requireNotNull(device.readVerifiedInfohashes(hash)).identity,
            review.nativeReviewToken, review.savePath)
        val selected = requireNotNull(LocalRenameSource.capture(owner, file))
        val before = File(f.place, file.path)
        val old = File(temp.root, "held-original")
        val stamp = before.lastModified()
        val data = before.readBytes()
        val other = data.copyOf().apply { this[lastIndex]++ }
        Files.move(before.toPath(), old.toPath())
        before.writeBytes(other)
        check(before.setLastModified(stamp))
        val result = device.renameFile(selected, plexName)
        assertTrue("A replacement must not move", result is LocalFileRelink.Refused)
        assertFalse(File(before.parentFile, plexName).exists())
        assertArrayEquals(other, before.readBytes())
        assertArrayEquals(data, old.readBytes())
        assertFalse(LocalRenameJournal(File(state, "file-renames")).present(hash))
    }

    @Test fun aCompleteFileIsRenamedVerifiedRestoredColdAndServedToARealPeer() {
        val f = fixture()
        val state = temp.newFolder("state")
        val device = engine(state)
        val hash = seededAndStopped(device, f)
        val index = episodeIndex(device, hash)
        val inode = identity(File(f.place, declared))
        val notesBefore = snapshot(f.place).getValue("Show/notes.txt")
        val review = device.status(hash)!!

        val result = device.renameFile(hash, review.nativeReviewToken, review.savePath, index, plexName)
        result as LocalFileRelink.Relinked
        assertEquals(LocalCommandOutcome.VERIFIED, result.check)
        assertTrue("the renamed bytes verified", result.verified)
        assertEquals(1_000_000, result.status!!.progressPpm)
        assertTrue(result.status!!.stopped)
        assertFalse(File(f.place, declared).exists())
        assertEquals("the same file, renamed in place", inode, identity(File(f.place, renamed)))
        assertArrayEquals(f.episode, File(f.place, renamed).readBytes())
        assertEquals(notesBefore, snapshot(f.place).getValue("Show/notes.txt"))
        assertEquals(setOf("Show/notes.txt", renamed), snapshot(f.place).keys)
        assertEquals(renamed, device.files(hash)!!.single { it.index == index }.path)
        assertFalse(File(state, "file-renames/$hash.rename").exists())

        // A second rename moves from the reviewed name, never from the declared one.
        val second = device.status(hash)!!
        val again = device.renameFile(hash, second.nativeReviewToken, second.savePath, index, "Pilot.mkv")
        assertTrue("$again", again is LocalFileRelink.Relinked && again.verified)
        assertEquals(inode, identity(File(f.place, "Show/Season 1/Pilot.mkv")))
        assertFalse(File(f.place, renamed).exists())

        device.close(); engines.remove(device)
        val cold = engine(state)
        wait(20_000) { cold.status(hash) != null }
        assertTrue(cold.restoreProblems.toString(), cold.restoreProblems.isEmpty())
        assertEquals("Show/Season 1/Pilot.mkv", cold.files(hash)!!.single { it.index == index }.path)
        assertEquals(LocalCommandOutcome.VERIFIED, cold.resume(hash).outcome)
        wait(30_000) { cold.status(hash)?.state == LocalTransferState.SEEDING }

        val peer = engine()
        val target = temp.newFolder("peer")
        val added = peer.addStopped(f.torrent, target, listOf(InetSocketAddress("127.0.0.1", cold.listenPort())))
        val peerHash = (added as LocalAddResult.AddedStopped).status.infoHash
        assertEquals(LocalCommandOutcome.VERIFIED, peer.resume(peerHash).outcome)
        wait(60_000) { peer.status(peerHash)?.progressPpm == 1_000_000 }
        assertTrue(peer.flushCompletedForLibraryRead(peerHash, 30_000L))
        assertArrayEquals(f.episode, File(target, declared).readBytes())
        assertArrayEquals(f.notes, File(target, "Show/notes.txt").readBytes())
        assertEquals(setOf("Show/notes.txt", "Show/Season 1/Pilot.mkv"), snapshot(f.place).keys)
        println("CHUNKS_FILE_RENAME: hash=$hash index=$index verified_ppm=${result.status!!.progressPpm} same_inode=true restart=seeding peer=complete")
    }

    @Test fun aSingleFileTorrentsFileIsRenamedInItsSaveFolderAfterACollisionRefusal() {
        val place = temp.newFolder("Single")
        val bytes = ByteArray(150_001).also { Random(78).nextBytes(it) }
        val declaredFile = File(place, "Show.S01E03.720p.x264-GRP.mkv").apply { writeBytes(bytes) }
        val occupant = File(place, "occupied.mkv").apply { writeBytes(ByteArray(5) { 4 }) }
        val torrent = TorrentBuilder().path(declaredFile).pieceSize(16 * 1024).flags(TorrentBuilder.V1_ONLY)
            .generate().entry().bencode()
        val state = temp.newFolder("state")
        val device = engine(state)
        val hash = (device.addStoppedChecked(torrent, place) as LocalAddResult.AddedStopped).status.infoHash
        assertEquals(LocalCommandOutcome.VERIFIED, device.resume(hash).outcome)
        wait(30_000) { device.status(hash)?.state == LocalTransferState.SEEDING }
        assertEquals(LocalCommandOutcome.VERIFIED, device.pause(hash).outcome)
        val inode = identity(declaredFile)
        val first = device.status(hash)!!
        val refused = device.renameFile(hash, first.nativeReviewToken, first.savePath, 0, occupant.name)
        assertTrue(refused.toString(), refused is LocalFileRelink.Refused &&
            refused.reason.startsWith("A file with the new name already exists"))
        assertArrayEquals(ByteArray(5) { 4 }, occupant.readBytes())
        val second = device.status(hash)!!
        val target = File(place, "Show - S01E03 - Third.720p.x264-GRP.mkv")
        val result = device.renameFile(hash, second.nativeReviewToken, second.savePath, 0, target.name)
        assertTrue(result.toString(), result is LocalFileRelink.Relinked && result.verified)
        assertFalse(declaredFile.exists())
        assertEquals("the same file, renamed in place", inode, identity(target))
        assertArrayEquals(bytes, target.readBytes())
        assertEquals(listOf(target.name), device.files(hash)?.map { it.path })
    }

    @Test fun collisionsUnsafeNamesAndStaleReviewsChangeNothing() {
        val f = fixture()
        val state = temp.newFolder("state")
        val device = engine(state)
        val hash = seededAndStopped(device, f)
        val index = episodeIndex(device, hash)
        val review = device.status(hash)!!
        // An unrelated file already holds the requested name.
        val occupant = File(f.place, renamed).apply { writeBytes(ByteArray(64) { 7 }) }
        var before = snapshot(f.place)
        fun refused(name: String, token: String = review.nativeReviewToken, path: String = review.savePath, at: Int = index) {
            val result = device.renameFile(hash, token, path, at, name)
            assertTrue("$name -> $result", result is LocalFileRelink.Refused)
            assertEquals(before, snapshot(f.place))
            assertEquals(declared, device.files(hash)!!.single { it.index == index }.path)
            assertFalse(File(state, "file-renames/$hash.rename").exists())
        }
        refused(plexName)
        assertTrue(occupant.readBytes().all { it == 7.toByte() })
        assertTrue(occupant.delete())
        before = snapshot(f.place)
        refused(plexName, token = "stale")
        refused(plexName, path = f.place.parentFile.absolutePath)
        refused("../outside.mkv")
        refused("Season 2/x.mkv")
        refused("")
        refused("..")
        refused("Show.S01E01.1080p.WEB.x264-GRP.mkv")
        refused(plexName, at = index + 99)
        // A second name for the same bytes is shared backing.
        val link = File(f.place, "Show/Season 1/linked.mkv")
        Files.createLink(link.toPath(), File(f.place, declared).toPath())
        before = snapshot(f.place)
        refused(plexName)
        assertTrue(link.delete())
        before = snapshot(f.place)
        // A running job is refused.
        assertEquals(LocalCommandOutcome.VERIFIED, device.resume(hash).outcome)
        wait(30_000) { device.status(hash)?.state == LocalTransferState.SEEDING }
        val running = device.status(hash)!!
        refused(plexName, token = running.nativeReviewToken, path = running.savePath)
        device.close(); engines.remove(device)
        val again = engine(state)
        wait(20_000) { again.status(hash) != null }
        assertEquals(declared, again.files(hash)!!.single { it.index == index }.path)
        assertTrue(again.restoreProblems.isEmpty())
    }

    @Test fun anIncompleteFileIsNotRenamed() {
        val f = fixture()
        val device = engine(temp.newFolder("state"))
        val empty = temp.newFolder("empty")
        val hash = (device.addStopped(f.torrent, empty) as LocalAddResult.AddedStopped).status.infoHash
        wait(20_000) { device.files(hash) != null }
        val review = device.status(hash)!!
        val result = device.renameFile(hash, review.nativeReviewToken, review.savePath, episodeIndex(device, hash), plexName)
        assertTrue("$result", result is LocalFileRelink.Refused)
        assertTrue(empty.walkTopDown().none { it.isFile })
    }

    @Test fun anInterruptedRenameIsReconciledFromTheDurableSnapshot() {
        val f = fixture()
        val state = temp.newFolder("state")
        val device = engine(state)
        val hash = seededAndStopped(device, f)
        val index = episodeIndex(device, hash)
        device.close(); engines.remove(device)
        val episode = File(f.place, declared)
        val journal = LocalRenameJournal(File(state, "file-renames"))
        val entry = journaled(f, index, hash)

        // Interrupted after the physical rename, before the snapshot naming it was committed.
        assertTrue(journal.write(hash, entry))
        Files.move(episode.toPath(), File(f.place, renamed).toPath())
        val reopened = engine(state)
        wait(20_000) { reopened.status(hash) != null }
        assertFalse("the intent is resolved", journal.present(hash))
        assertTrue("the durable snapshot's name is restored", episode.exists())
        assertFalse(File(f.place, renamed).exists())
        assertArrayEquals(f.episode, episode.readBytes())
        assertEquals(LocalCommandOutcome.VERIFIED, reopened.resume(hash).outcome)
        wait(30_000) { reopened.status(hash)?.state == LocalTransferState.SEEDING }
        assertEquals(LocalCommandOutcome.VERIFIED, reopened.pause(hash).outcome)
        reopened.close(); engines.remove(reopened)

        // An unrelated file under the other name is not the journaled file: it is never touched,
        // and the journaled file already alone at the snapshot's name resolves the intent.
        val stranger = File(f.place, renamed).apply { writeBytes(ByteArray(f.episode.size) { 3 }) }
        assertTrue(journal.write(hash, journaled(f, index, hash)))
        val before = snapshot(f.place)
        val settled = engine(state)
        wait(20_000) { settled.status(hash) != null }
        assertFalse(journal.present(hash))
        assertEquals(before, snapshot(f.place))
        assertTrue(stranger.readBytes().all { it == 3.toByte() })
        assertEquals(LocalCommandOutcome.VERIFIED, settled.resume(hash).outcome)
    }

    private fun journaled(f: Fixture, index: Int, hash: String): LocalRenameJournal.Entry {
        val episode = File(f.place, declared)
        val identity = requireNotNull(LocalExclusiveRename.observe(episode.toPath())).identity
        val folder = requireNotNull(LocalExclusiveRename.folder(episode.parentFile.toPath()))
        return LocalRenameJournal.Entry(index, declared, renamed, identity, folder)
    }

    @Test fun renameOutsidePrivatePlaceRefusesWithoutChangingTheFileOrWritingAnIntent() {
        val f = fixture()
        val state = temp.newFolder("state")
        val device = engine(state, renameRoot = temp.newFolder("private"))
        val hash = seededAndStopped(device, f)
        val review = requireNotNull(device.status(hash))
        val before = snapshot(f.place)
        val original = File(f.place, declared)
        val originalIdentity = identity(original)

        val result = device.renameFile(hash, review.nativeReviewToken, review.savePath, episodeIndex(device, hash), plexName)

        assertTrue(result is LocalFileRelink.Refused && result.reason.contains("private Chunks download folder"))
        assertFalse(LocalRenameJournal(File(state, "file-renames")).present(hash))
        assertEquals(before, snapshot(f.place))
        assertEquals(originalIdentity, identity(original))
        assertArrayEquals(f.episode, original.readBytes())
    }

    @Test fun coldRenameIntentOutsidePrivatePlaceStaysHeldWithoutChangingTheFile() {
        val f = fixture()
        val state = temp.newFolder("state")
        val device = engine(state)
        val hash = seededAndStopped(device, f)
        val entry = journaled(f, episodeIndex(device, hash), hash)
        device.close(); engines.remove(device)
        val journal = LocalRenameJournal(File(state, "file-renames"))
        assertTrue(journal.write(hash, entry))
        val moved = File(f.place, renamed)
        Files.move(File(f.place, declared).toPath(), moved.toPath())
        val before = snapshot(f.place)
        val beforeIdentity = identity(moved)

        val reopened = engine(state, renameRoot = temp.newFolder("private"))

        wait(20_000) { reopened.status(hash) != null }
        assertTrue(journal.present(hash))
        assertEquals(before, snapshot(f.place))
        assertEquals(beforeIdentity, identity(moved))
        assertArrayEquals(f.episode, moved.readBytes())
        assertEquals(LocalCommandOutcome.REFUSED, reopened.resume(hash).outcome)
    }

    // Owner control on 960a174d: the reviewed original kept intact outside both journaled names,
    // and an unrelated single-link file with the same length and mtime under the other name.
    @Test fun aColdIntentNeverMovesAnUnrelatedFileWithTheJournaledLengthAndTime() {
        val f = fixture()
        val state = temp.newFolder("state")
        val device = engine(state)
        val hash = seededAndStopped(device, f)
        val index = episodeIndex(device, hash)
        device.close(); engines.remove(device)
        val journal = LocalRenameJournal(File(state, "file-renames"))
        val entry = journaled(f, index, hash)
        assertTrue(journal.write(hash, entry))
        val episode = File(f.place, declared)
        val kept = File(f.place, "Show/Season 1/kept-original.bin")
        Files.move(episode.toPath(), kept.toPath())
        val unrelated = File(f.place, renamed).apply { writeBytes(ByteArray(f.episode.size) { 8 }) }
        unrelated.setLastModified(kept.lastModified())
        assertEquals(entry.identity.backing.size, unrelated.length())
        assertEquals(entry.identity.modified, unrelated.lastModified())
        val before = snapshot(f.place)
        val reopened = engine(state)
        wait(20_000) { reopened.status(hash) != null }
        assertTrue("the intent is kept", journal.present(hash))
        assertEquals("nothing moved, created or removed", before, snapshot(f.place))
        assertFalse(episode.exists())
        assertTrue(unrelated.readBytes().all { it == 8.toByte() })
        assertArrayEquals(f.episode, kept.readBytes())
        assertEquals(LocalCommandOutcome.REFUSED, reopened.resume(hash).outcome)
        assertTrue(reopened.status(hash)!!.error!!.contains("rename"))
        val review = reopened.status(hash)!!
        assertTrue(reopened.renameFile(hash, review.nativeReviewToken, review.savePath, index, "x.mkv")
            is LocalFileRelink.Refused)
        assertEquals(before, snapshot(f.place))
    }

    @Test fun aColdIntentBehindASymbolicLinkAncestorChangesNothing() {
        val f = fixture()
        val state = temp.newFolder("state")
        val device = engine(state)
        val hash = seededAndStopped(device, f)
        val index = episodeIndex(device, hash)
        device.close(); engines.remove(device)
        val journal = LocalRenameJournal(File(state, "file-renames"))
        val entry = journaled(f, index, hash)
        // Interrupted after the physical rename; then the season folder is swapped for a link.
        assertTrue(journal.write(hash, entry))
        Files.move(File(f.place, declared).toPath(), File(f.place, renamed).toPath())
        val season = File(f.place, "Show/Season 1")
        val outside = File(temp.newFolder("outside"), "Season 1")
        Files.move(season.toPath(), outside.toPath())
        Files.createSymbolicLink(season.toPath(), outside.toPath())
        val before = snapshot(outside)
        val reopened = engine(state)
        wait(20_000) { reopened.status(hash) != null }
        assertTrue(journal.present(hash))
        assertEquals(before, snapshot(outside))
        assertTrue(Files.isSymbolicLink(season.toPath()))
        assertEquals(LocalCommandOutcome.REFUSED, reopened.resume(hash).outcome)
    }


    private class Video(val place: File, val hash: String, val state: File, val before: Map<String, Pair<Long, Long>>)

    private val video = "Film/The.Film.1999.1080p-GRP.mkv"
    private val subtitle = "Film/The.Film.1999.1080p-GRP.en.srt"
    private val newVideo = "Film/The.Film.(1999).1080p-GRP.mkv"
    private val newSubtitle = "Film/The.Film.(1999).1080p-GRP.en.srt"

    private fun videoWithSubtitles(): Pair<LocalTorrentEngine, Video> {
        val place = temp.newFolder("Films")
        val film = File(place, "Film").apply { mkdirs() }
        File(place, video).writeBytes(ByteArray(120_000).also { Random(5).nextBytes(it) })
        File(place, subtitle).writeBytes(ByteArray(900) { 'a'.code.toByte() })
        File(film, "Other.srt").writeBytes(ByteArray(700) { 'b'.code.toByte() })
        val torrent = TorrentBuilder().path(film).pieceSize(16 * 1024).flags(TorrentBuilder.V1_ONLY).generate().entry().bencode()
        val state = temp.newFolder("film-state")
        val device = engine(state)
        val hash = (device.addStoppedChecked(torrent, place) as LocalAddResult.AddedStopped).status.infoHash
        assertEquals(LocalCommandOutcome.VERIFIED, device.resume(hash).outcome)
        wait(30_000) { device.status(hash)?.state == LocalTransferState.SEEDING }
        assertEquals(LocalCommandOutcome.VERIFIED, device.pause(hash).outcome)
        return device to Video(place, hash, state, snapshot(place))
    }

    private fun review(device: LocalTorrentEngine, hash: String): io.github.gamesbyian.chunks.LocalFileRenamePlan.Review {
        val (review, problem) = io.github.gamesbyian.chunks.LocalFileRenamePlan.capture(
            io.github.gamesbyian.chunks.EngineLocalDetailsPort(device), hash)
        return requireNotNull(review) { problem.orEmpty() }
    }

    @Test fun aVideoAndItsSubtitleAreRenamedTogetherUndoneAndRestoredCold() {
        val (device, f) = videoWithSubtitles()
        val plan = io.github.gamesbyian.chunks.LocalFileRenamePlan
        val port = io.github.gamesbyian.chunks.EngineLocalDetailsPort(device)
        val plex = review(device, f.hash).plex
        assertEquals("the unrelated subtitle is not included", mapOf(video to newVideo, subtitle to newSubtitle),
            plex.associate { it.source.path to "Film/${it.name}" })
        val result = port.renameFiles(plex.map { it.source to it.name })
        assertTrue("$result", result is LocalFileRelink.Relinked && result.verified)
        plan.remember(plex)
        assertEquals(setOf(newVideo, newSubtitle, "Film/Other.srt"), snapshot(f.place).keys)
        assertFalse(LocalRenameJournal(File(f.state, "file-renames")).present(f.hash))
        assertTrue("already renamed", review(device, f.hash).plex.isEmpty())

        val undo = review(device, f.hash).undo
        assertEquals(2, undo.size)
        val undone = port.renameFiles(undo.map { it.source to it.name })
        assertTrue("$undone", undone is LocalFileRelink.Relinked && undone.verified)
        assertEquals(f.before, snapshot(f.place))
        assertTrue("a stale undo is not offered", review(device, f.hash).undo.isEmpty())

        val again = port.renameFiles(review(device, f.hash).plex.map { it.source to it.name })
        assertTrue("$again", again is LocalFileRelink.Relinked && again.verified)
        device.close(); engines.remove(device)
        val cold = engine(f.state)
        wait(20_000) { cold.status(f.hash) != null }
        assertEquals("the original names survive a restart", mapOf(newVideo to video, newSubtitle to subtitle),
            review(cold, f.hash).originals.associate { it.source.path to "Film/${it.name}" })
        assertEquals(LocalCommandOutcome.VERIFIED, cold.resume(f.hash).outcome)
        wait(30_000) { cold.status(f.hash)?.state == LocalTransferState.SEEDING }
    }

    @Test fun aRefusalPartWayPutsEveryFileBack() {
        val (device, f) = videoWithSubtitles()
        val names = review(device, f.hash).plex.map { it.source to it.name }
        val stranger = File(f.place, "Film/${names[1].second}")
        device.renameStepFault = { index ->
            if (index == names[1].first.index) {
                assertTrue("the first file already moved", File(f.place, "Film/${names[0].second}").exists())
                stranger.writeText("someone else's file")
            }
        }
        val result = device.renameFiles(names)
        device.renameStepFault = null
        assertTrue("$result", result is LocalFileRelink.Refused)
        assertEquals("someone else's file", stranger.readText())
        assertTrue(stranger.delete())
        assertEquals(f.before, snapshot(f.place))
        assertFalse(LocalRenameJournal(File(f.state, "file-renames")).present(f.hash))
        assertEquals(LocalCommandOutcome.VERIFIED, device.resume(f.hash).outcome)
        // Two files may not take one name.
        assertEquals(LocalCommandOutcome.VERIFIED, device.pause(f.hash).outcome)
        val fresh = review(device, f.hash).plex.map { it.source to "same.mkv" }
        assertTrue(device.renameFiles(fresh) is LocalFileRelink.Refused)
        assertEquals(f.before, snapshot(f.place))
    }

    @Test fun anInterruptedRenameOfSeveralFilesSettlesAllOfThem() {
        val (device, f) = videoWithSubtitles()
        val moves = review(device, f.hash).plex
        device.close(); engines.remove(device)
        val owner = moves[0].source.owner.identity
        val entries = moves.map { LocalRenameJournal.Entry(it.source.index, it.source.path, "Film/${it.name}",
            it.source.observed.identity, it.source.folder, owner) }
        val journal = LocalRenameJournal(File(f.state, "file-renames"))
        // The app stopped after both, then after only the first, had their new names.
        for (moved in listOf(entries, entries.take(1))) {
            assertTrue(journal.write(f.hash, entries))
            moved.forEach { Files.move(File(f.place, it.from).toPath(), File(f.place, it.to).toPath()) }
            val cold = engine(f.state)
            wait(20_000) { cold.status(f.hash) != null }
            assertFalse(journal.present(f.hash))
            assertEquals(f.before, snapshot(f.place))
            cold.close(); engines.remove(cold)
        }
    }

    private val plans = io.github.gamesbyian.chunks.LocalFolderRenamePlan
    private val season = "Show/Staffel 01"

    private fun seasons(extra: File.() -> Unit = {}): Pair<LocalTorrentEngine, Video> {
        val place = temp.newFolder("Shows")
        for ((index, name) in listOf("$season/Show.S01E01.mkv", "$season/Show.S01E02.mkv", "$season/Subs/Show.S01E01.srt", "Show/info.txt").withIndex())
            File(place, name).apply { parentFile.mkdirs() }.writeBytes(ByteArray(30_000 + index).also { Random(index.toLong()).nextBytes(it) })
        val torrent = TorrentBuilder().path(File(place, "Show")).pieceSize(16 * 1024).flags(TorrentBuilder.V1_ONLY).generate().entry().bencode()
        place.extra()
        val state = temp.newFolder("shows-state")
        val device = engine(state)
        val hash = (device.addStoppedChecked(torrent, place) as LocalAddResult.AddedStopped).status.infoHash
        assertEquals(LocalCommandOutcome.VERIFIED, device.resume(hash).outcome)
        wait(30_000) { device.status(hash)?.state == LocalTransferState.SEEDING }
        assertEquals(LocalCommandOutcome.VERIFIED, device.pause(hash).outcome)
        return device to Video(place, hash, state, snapshot(place))
    }

    private fun folder(device: LocalTorrentEngine, hash: String, path: String): Pair<List<Pair<String, String>>, LocalRenameFolderSource> {
        val (review, problem) = plans.capture(io.github.gamesbyian.chunks.EngineLocalDetailsPort(device), hash)
        val choice = requireNotNull(review) { problem.orEmpty() }.folders.single { it.path == path }
        val (source, refusal) = LocalRenameFolderSource.capture(review.registration, path, choice.files)
        return choice.suggestions to requireNotNull(source) { refusal.orEmpty() }
    }

    @Test fun aSeasonFolderIsRenamedVerifiedRestoredColdAndReturnedToItsOriginalName() {
        val (device, f) = seasons()
        val (suggested, source) = folder(device, f.hash, season)
        assertEquals(listOf("Season 01"), suggested.map { it.second })
        val result = device.renameFolder(source, "Season 01")
        assertTrue("$result", result is LocalFileRelink.Relinked && result.verified)
        plans.remember(source, "Season 01")
        val expected = f.before.mapKeys { it.key.replace(season, "Show/Season 01") }
        assertEquals("the same files, with the same times", expected, snapshot(f.place))
        assertFalse("the old folder is gone", File(f.place, season).exists())
        assertEquals("Undo last rename" to "Staffel 01", folder(device, f.hash, "Show/Season 01").first.single())
        assertFalse(LocalRenameJournal(File(f.state, "file-renames")).present(f.hash))

        device.close(); engines.remove(device)
        val cold = engine(f.state)
        wait(20_000) { cold.status(f.hash) != null }
        assertEquals(expected.keys, cold.files(f.hash)!!.mapTo(HashSet()) { it.path })
        assertEquals(LocalCommandOutcome.VERIFIED, cold.resume(f.hash).outcome)
        wait(30_000) { cold.status(f.hash)?.state == LocalTransferState.SEEDING }
        assertEquals(LocalCommandOutcome.VERIFIED, cold.pause(f.hash).outcome)
        // The torrent's own folder can be renamed too, and everything can go back.
        val top = cold.renameFolder(folder(cold, f.hash, "Show").second, "Series")
        assertTrue("$top", top is LocalFileRelink.Relinked && top.verified)
        for ((path, original) in listOf("Series" to "Show", "Show/Season 01" to "Staffel 01")) {
            val (names, now) = folder(cold, f.hash, path)
            if (path == "Series") assertTrue("$names", names.isEmpty()) // Its inner folder still differs from the torrent.
            else assertTrue("$names", names.any { it.second == original })
            val back = cold.renameFolder(now, original)
            assertTrue("$back", back is LocalFileRelink.Relinked && back.verified)
        }
        assertEquals(f.before, snapshot(f.place))
        assertEquals(LocalCommandOutcome.VERIFIED, cold.resume(f.hash).outcome)
    }

    @Test fun aFolderRenameChangesNothingWhenItCouldAffectAnythingElse() {
        val (device, f) = seasons()
        val source = folder(device, f.hash, season).second
        // An existing folder, even an empty one, keeps its name and its place.
        val occupied = File(f.place, "Show/Season 01").apply { mkdirs() }
        assertEquals(LocalFileRelink.Refused(LocalExclusiveRename.FOLDER_EXISTS), device.renameFolder(source, "Season 01"))
        assertTrue(occupied.isDirectory && occupied.delete())
        // A file that is not this transfer's is never carried along, whether seen at review or appearing after it.
        val stranger = File(f.place, "$season/notes.txt").apply { writeText("mine") }
        assertEquals(LocalFileRelink.Refused(LocalRenameFolderSource.STRANGER), device.renameFolder(source, "Season 01"))
        assertEquals(LocalRenameFolderSource.STRANGER,
            LocalRenameFolderSource.capture(source.owner, season, device.files(f.hash)!!.filter { it.path.startsWith("$season/") }).second)
        assertTrue(stranger.delete())
        device.renameStepFault = { stranger.writeText("late") }
        val late = device.renameFolder(source, "Season 01")
        device.renameStepFault = null
        assertTrue("$late", late is LocalFileRelink.Refused)
        assertTrue(stranger.delete())
        assertEquals(f.before, snapshot(f.place))
        // Another transfer that will write into this folder.
        val other = temp.newFolder("other")
        File(other, "$season/Show.S01E03.mkv").apply { parentFile.mkdirs() }.writeBytes(ByteArray(20_000) { 9 })
        File(other, "$season/Show.S01E04.mkv").writeBytes(ByteArray(20_000) { 8 })
        val second = TorrentBuilder().path(File(other, "Show")).pieceSize(16 * 1024).flags(TorrentBuilder.V1_ONLY).generate().entry().bencode()
        assertTrue(device.addStoppedChecked(second, f.place) is LocalAddResult.AddedStopped)
        assertEquals(LocalFileRelink.Refused("Another transfer uses this folder"),
            device.renameFolder(folder(device, f.hash, season).second, "Season 01"))
        assertEquals(f.before, snapshot(f.place))
        assertFalse(LocalRenameJournal(File(f.state, "file-renames")).present(f.hash))
        assertEquals(LocalCommandOutcome.VERIFIED, device.resume(f.hash).outcome)
    }

    @Test fun anInterruptedFolderRenameReturnsToTheSavedNameOrChangesNothing() {
        val (device, f) = seasons()
        val source = folder(device, f.hash, season).second
        device.close(); engines.remove(device)
        val journal = LocalRenameJournal(File(f.state, "file-renames"))
        val entry = LocalRenameJournal.FolderEntry(season, "Show/Season 01", source.folder, source.parent, source.owner.identity)
        assertTrue(journal.writeFolder(f.hash, entry))
        assertEquals(entry, journal.readFolder(f.hash))
        assertEquals(null, journal.readAll(f.hash))
        Files.move(File(f.place, season).toPath(), File(f.place, "Show/Season 01").toPath())
        val cold = engine(f.state)
        wait(20_000) { cold.status(f.hash) != null }
        assertFalse(journal.present(f.hash))
        assertEquals(f.before, snapshot(f.place))
        cold.close(); engines.remove(cold)

        // A different folder now holds the saved name: neither is touched and Start stays refused.
        assertTrue(journal.writeFolder(f.hash, entry))
        Files.move(File(f.place, season).toPath(), File(f.place, "Show/Season 01").toPath())
        File(f.place, season).mkdirs()
        val before = snapshot(f.place)
        val held = engine(f.state)
        wait(20_000) { held.status(f.hash) != null || held.restoreProblems.isNotEmpty() }
        assertTrue(journal.present(f.hash))
        assertEquals(before, snapshot(f.place))
        assertTrue(held.resume(f.hash).outcome != LocalCommandOutcome.VERIFIED)
    }
}
