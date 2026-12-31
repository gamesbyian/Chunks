package io.github.gamesbyian.chunks.engine

import io.github.gamesbyian.chunks.recheckDetail
import io.github.gamesbyian.chunks.model.UnifiedTransferObservations
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import java.io.File
import java.nio.file.Files
import kotlin.random.Random
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.libtorrent4j.TorrentBuilder

/**
 * TRANSFER-FILE-RECOVERY, Local relocation (O102), against real libtorrent: a stopped seeding
 * job's payload is copied to another Place by exclusive creation, the job is switched to the
 * copy, a stopped check verifies every piece from the copied bytes, and only then, as a separate
 * step with its own fresh check, are exactly the original files removed. The job seeds from the
 * new Place, also after an engine restart.
 */
class LocalPayloadRelocationEngineTest {
    @get:Rule val temp = TemporaryFolder()
    private val engines = ArrayList<LocalTorrentEngine>()

    @Before fun native() = DesktopLibtorrent.ensureLoaded()
    @After fun stop() { engines.forEach { runCatching { it.close() } } }

    private fun engine(state: File? = null) = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0",
        stateDirectory = state)).also { it.start(); engines += it }

    private fun wait(timeoutMs: Long, condition: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) { if (condition()) return; Thread.sleep(100) }
        throw AssertionError("Timed out")
    }

    private fun snapshot(root: File): Map<String, Pair<Long, Long>> =
        root.walkTopDown().filter { it.isFile }.associate { it.relativeTo(root).path to (it.length() to it.lastModified()) }

    private class Fixture(val original: File, val other: File, val torrent: ByteArray, val episode: ByteArray, val extra: ByteArray)

    private fun fixture(): Fixture {
        val original = temp.newFolder("Chunks Downloads")
        val other = temp.newFolder("Removable")
        val show = File(original, "Show").apply { mkdirs() }
        val episode = ByteArray(200 * 1024 + 123).also { Random(21).nextBytes(it) }
        val extra = ByteArray(90 * 1024).also { Random(22).nextBytes(it) }
        File(show, "Season 1").mkdirs()
        File(show, "Season 1/Show.S01E01.mkv").writeBytes(episode)
        File(show, "notes.txt").writeBytes(extra)
        File(original, "unrelated.txt").writeText("keep")
        val torrent = TorrentBuilder().path(show).pieceSize(16 * 1024).flags(TorrentBuilder.V1_ONLY)
            .generate().entry().bencode()
        return Fixture(original, other, torrent, episode, extra)
    }

    private fun stoppedSeed(device: LocalTorrentEngine, f: Fixture): String {
        val hash = (device.addStoppedChecked(f.torrent, f.original) as LocalAddResult.AddedStopped).status.infoHash
        assertEquals(LocalCommandOutcome.VERIFIED, device.resume(hash).outcome)
        wait(30_000) { device.status(hash)?.state == LocalTransferState.SEEDING }
        assertEquals(LocalCommandOutcome.VERIFIED, device.pause(hash).outcome)
        return hash
    }

    @Test fun invalidCopyGeometryIsRefusedBeforeAnyDestinationWork() {
        val original = File("unused-source")
        val destination = File("unused-destination")
        fun review(lengths: List<Long>, targets: List<String>) =
            LocalPayloadCopy.copy(original, destination, listOf("a", "b"), lengths,
                targets = targets, usableSpace = { error("Invalid geometry reached storage") })
        val overflow = review(listOf(Long.MAX_VALUE, 1L), listOf("a", "b")) as LocalPayloadCopy.Result.Refused
        assertTrue(overflow.reason.contains("do not add up"))
        for (targets in listOf(listOf("a", "a/b"), listOf("a/b", "a"), listOf("a", "a"))) {
            val collision = review(listOf(1L, 1L), targets) as LocalPayloadCopy.Result.Refused
            assertTrue(collision.reason.contains("file paths"))
        }
    }

    @Test fun aPublishedCopyCannotReplaceARegisteredBackingOrItsCaseAlias() {
        val f = fixture()
        val device = engine()
        val backing = File(f.original, "Show/notes.txt")
        val other = File(f.other, "notes.txt")
        val alias = File(f.original, "show/NOTES.txt")
        fun independent(vararg paths: File) = synchronized(device) {
            device.unclaimedPublishedCopies(paths.toList())
        }
        assertTrue(independent(backing, other))
        stoppedSeed(device, f)
        assertFalse(independent(other, backing))
        assertFalse(independent(alias, other))
        assertTrue(independent(other))
        assertArrayEquals(f.extra, backing.readBytes())
    }

    @Test fun aStoppedTransferIsCopiedSwitchedVerifiedThenItsOriginalsRemovedAndItSeedsAfterRestart() {
        val f = fixture()
        val state = temp.newFolder("state")
        val device = engine(state)
        val hash = stoppedSeed(device, f)
        val originals = snapshot(f.original)

        val before = UnifiedTransferObservations.fromLocal(EnvironmentSnapshots.LOCAL, requireNotNull(device.status(hash)))
        val (copy, result) = device.copyStoppedPayload(hash, f.other)
        assertTrue("$result", result is LocalPayloadCopy.Result.Copied)
        requireNotNull(copy)
        assertEquals("the originals are only read", originals, snapshot(f.original))
        assertArrayEquals(f.episode, File(f.other, "Show/Season 1/Show.S01E01.mkv").readBytes())
        assertArrayEquals(f.extra, File(f.other, "Show/notes.txt").readBytes())
        assertEquals((f.episode.size + f.extra.size).toLong(), copy.bytes)
        assertEquals(File(f.original.canonicalPath), File(device.status(hash)!!.savePath).canonicalFile)

        val switched = device.switchToCopy(copy) as LocalMovedFolderRebind.Rebound
        assertTrue(switched.persisted)
        assertEquals(f.other.canonicalPath, File(device.status(hash)!!.savePath).canonicalPath)
        assertEquals("switching moves and deletes nothing", originals, snapshot(f.original))
        assertEquals(LocalCommandOutcome.REFUSED, device.recheckDetail(before).outcome)
        val now = UnifiedTransferObservations.fromLocal(EnvironmentSnapshots.LOCAL, requireNotNull(device.status(hash)))
        assertEquals(LocalCommandOutcome.REFUSED, device.recheckDetail(now.copy(localRegistration = "old")).outcome)
        val owner = LocalFolderOwner(now.key.identity, requireNotNull(now.localRegistration), f.other.path)
        assertEquals(true, device.savedFolderMatches(owner))
        val checked = device.recheckDetail(now)
        assertEquals(LocalCommandOutcome.VERIFIED, checked.outcome)
        assertEquals("every piece verified from the copy", 1_000_000, checked.status!!.progressPpm)

        val removed = device.removeOriginalFiles(copy) as LocalOriginalRemoval.Removed
        assertEquals(2, removed.files)
        assertEquals(copy.bytes, removed.bytes)
        assertEquals(0, removed.keptFolders)
        assertFalse("the emptied torrent folders are gone", File(f.original, "Show").exists())
        assertEquals("only the transfer's files were removed", "keep", File(f.original, "unrelated.txt").readText())
        assertTrue(f.original.isDirectory)
        assertArrayEquals(f.episode, File(f.other, "Show/Season 1/Show.S01E01.mkv").readBytes())

        assertEquals(LocalCommandOutcome.VERIFIED, device.resume(hash).outcome)
        wait(30_000) { device.status(hash)?.state == LocalTransferState.SEEDING }
        device.close(); engines.remove(device)
        val again = engine(state)
        wait(20_000) { again.status(hash) != null }
        assertEquals(f.other.canonicalPath, File(again.status(hash)!!.savePath).canonicalPath)
        again.resume(hash)
        wait(60_000) { again.status(hash)?.state == LocalTransferState.SEEDING }
        assertFalse(File(f.original, "Show").exists())
        println("CHUNKS_LOCAL_RELOCATION: hash=$hash files=2 bytes=${copy.bytes} verified_ppm=1000000 originals=removed restart=seeding")
    }

    @Test fun anOccupiedDestinationARunningTransferOrACancelledCopyChangesNothing() {
        val f = fixture()
        val device = engine()
        val hash = stoppedSeed(device, f)
        val originals = snapshot(f.original)

        File(f.other, "Show").mkdirs()
        File(f.other, "Show/mine.txt").writeText("theirs")
        val occupied = device.copyStoppedPayload(hash, f.other).second
        assertTrue("$occupied", occupied is LocalPayloadCopy.Result.Refused)
        assertEquals(mapOf("Show/mine.txt" to File(f.other, "Show/mine.txt").let { it.length() to it.lastModified() }),
            snapshot(f.other))
        File(f.other, "Show/mine.txt").delete(); File(f.other, "Show").delete()

        assertTrue(device.copyStoppedPayload(hash, f.original).second is LocalPayloadCopy.Result.Refused)
        assertTrue("a folder inside the transfer's folder",
            device.copyStoppedPayload(hash, File(f.original, "Show")).second is LocalPayloadCopy.Result.Refused)

        var files = 0
        val (none, stopped) = device.copyStoppedPayload(hash, f.other, cancelled = { files > 0 },
            progress = { files++ })
        assertNull(none)
        assertTrue("$stopped", stopped is LocalPayloadCopy.Result.Stopped && stopped.cleaned)
        assertEquals("a cancelled copy leaves nothing it created", emptyMap<String, Pair<Long, Long>>(), snapshot(f.other))
        assertTrue(f.other.list()!!.isEmpty())
        assertEquals(originals, snapshot(f.original))

        assertEquals(LocalCommandOutcome.VERIFIED, device.resume(hash).outcome)
        wait(30_000) { device.status(hash)?.state == LocalTransferState.SEEDING }
        assertTrue(device.copyStoppedPayload(hash, f.other).second is LocalPayloadCopy.Result.Refused)
        assertTrue(f.other.list()!!.isEmpty())
    }

    // Owner control: an original replaced after the copy, or claimed by another job, is kept.
    @Test fun originalsAreRemovedOnlyWhenExactUnclaimedAndAfterAFreshVerifiedCheck() {
        val f = fixture()
        val device = engine(temp.newFolder("state"))
        val hash = stoppedSeed(device, f)
        val (copy, _) = device.copyStoppedPayload(hash, f.other)
        requireNotNull(copy)

        // Not yet switched: the job still uses the originals.
        assertTrue(device.removeOriginalFiles(copy) is LocalOriginalRemoval.Refused)
        assertTrue(device.switchToCopy(copy) is LocalMovedFolderRebind.Rebound)

        // A copy that verified once but no longer checks out keeps every original.
        assertEquals(1_000_000, device.recheckStopped(hash, 60_000).status!!.progressPpm)
        val copied = File(f.other, "Show/notes.txt")
        val timestamp = Files.getLastModifiedTime(copied.toPath())
        copied.writeBytes(ByteArray(f.extra.size) { (f.extra[it] + 1).toByte() })
        val damaged = device.removeOriginalFiles(copy)
        assertTrue("$damaged", damaged is LocalOriginalRemoval.Refused)
        assertTrue("A fresh piece check must invalidate the old complete status",
            requireNotNull(device.status(hash)).progressPpm < 1_000_000)
        assertArrayEquals(f.extra, File(f.original, "Show/notes.txt").readBytes())
        copied.writeBytes(f.extra)
        Files.setLastModifiedTime(copied.toPath(), timestamp)

        // A same-bytes replacement at an original's name is a different file.
        val notes = File(f.original, "Show/notes.txt")
        val replaced = File(f.original, "Show/notes.replacement").apply { writeBytes(f.extra) }
        Files.move(replaced.toPath(), notes.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        val before = snapshot(f.original)
        val refused = device.removeOriginalFiles(copy)
        assertTrue("$refused", refused is LocalOriginalRemoval.Refused)
        assertEquals("nothing was removed", before, snapshot(f.original))

        // With that file accepted as the original, another job registered on it still keeps it.
        val accepted = copy.copy(originals = copy.originals.map { original ->
            if (original.path == "Show/notes.txt")
                original.copy(identity = requireNotNull(LocalExclusiveRename.observe(notes.toPath())).identity)
            else original
        })
        val source = temp.newFolder("competing source", "Show")
        File(source, "notes.txt").writeBytes(ByteArray(8 * 1024) { 7 })
        File(source, "other.txt").writeBytes(byteArrayOf(1))
        val competing = TorrentBuilder().path(source).pieceSize(16 * 1024)
            .flags(TorrentBuilder.V1_ONLY).generate().entry().bencode()
        val other = device.addStoppedChecked(competing, f.original)
        assertTrue("$other", other is LocalAddResult.AddedStopped)
        val claimed = device.removeOriginalFiles(accepted)
        assertTrue("$claimed", claimed is LocalOriginalRemoval.Refused)
        assertEquals(before, snapshot(f.original).filterKeys { it in before })
        // A removed job's path claim is retired, not released: its paths still are not removed.
        assertTrue(device.removeKeepingData((other as LocalAddResult.AddedStopped).status.infoHash))
        assertTrue(device.removeOriginalFiles(accepted) is LocalOriginalRemoval.Refused)
        assertEquals(before, snapshot(f.original).filterKeys { it in before })
        assertEquals(1_000_000, device.recheckStopped(hash, 60_000).status!!.progressPpm)
    }

    @Test fun sameOriginalFileUnderReplacedParentCannotBeRemoved() {
        val f = fixture()
        val device = engine(temp.newFolder("state"))
        val hash = stoppedSeed(device, f)
        val copy = requireNotNull(device.copyStoppedPayload(hash, f.other).first)
        assertTrue((device.switchToCopy(copy) as LocalMovedFolderRebind.Rebound).persisted)
        val before = File(f.original, "Show")
        val moved = File(f.original, "old")
        check(before.renameTo(moved))
        check(before.mkdir())
        for (file in moved.listFiles()!!) check(file.renameTo(File(before, file.name)))
        assertTrue(device.removeOriginalFiles(copy) is LocalOriginalRemoval.Refused)
        assertArrayEquals(f.episode, File(before, "Season 1/Show.S01E01.mkv").readBytes())
        assertArrayEquals(f.extra, File(before, "notes.txt").readBytes())
    }

    @Test fun renamedTargetsCopyEachSourceUnderItsReviewedName() {
        val from = temp.newFolder("from")
        val to = temp.newFolder("to")
        File(from, "Show").mkdirs()
        File(from, "Show/a.bin").writeBytes(ByteArray(10) { 1 })
        File(from, "Show/b.bin").writeBytes(ByteArray(12) { 2 })
        val result = LocalPayloadCopy.copy(from, to, listOf("Show/a.bin", "Show/b.bin"), listOf(10L, 12L),
            targets = listOf("Other/x/last.bin", "Other/first.bin"), usableSpace = { Long.MAX_VALUE })
        assertTrue(result is LocalPayloadCopy.Result.Copied)
        result as LocalPayloadCopy.Result.Copied
        assertArrayEquals(ByteArray(10) { 1 }, File(to, "Other/x/last.bin").readBytes())
        assertArrayEquals(ByteArray(12) { 2 }, File(to, "Other/first.bin").readBytes())
        assertFalse(File(to, "Show").exists())
        assertEquals(listOf("Show/a.bin", "Show/b.bin"), result.originals.map { it.path })
        assertTrue(result.created.filterNot { it.folder }.all { LocalPayloadCopy.intact(to.toPath(), it) })
        assertTrue(result.originals.all { LocalPayloadCopy.originalIntact(from.toPath(), it) })
        assertTrue(LocalPayloadCopy.cleanUp(to.toPath(), result.created))
        assertTrue(to.listFiles()!!.isEmpty())
    }

    @Test fun sourcesInOrderCanBeCutAtOtherBoundariesOrRefuseWhenTheyChange() {
        val from = temp.newFolder("from")
        val to = temp.newFolder("to")
        File(from, "a").writeText("abcd")
        File(from, "empty").writeText("")
        File(from, "b").writeText("efghij")
        fun copy(lengths: List<Long>, afterFile: (Int) -> Unit = {}) = LocalPayloadCopy.copy(from, to,
            listOf("a", "empty", "b"), listOf(4L, 0L, 6L), targets = listOf("x/1", "x/2", "x/3"), targetLengths = lengths,
            usableSpace = { Long.MAX_VALUE }, afterFile = afterFile)
        assertTrue(copy(listOf(2L, 5L, 4L)) is LocalPayloadCopy.Result.Refused)
        // The first file still holds bytes of the second target when it changes.
        val changed = copy(listOf(2L, 5L, 3L)) { if (it == 0) File(from, "a").appendText("!") }
        assertTrue("$changed", changed is LocalPayloadCopy.Result.Stopped && changed.cleaned)
        assertTrue(to.list()!!.isEmpty())
        File(from, "a").writeText("abcd")
        val done = copy(listOf(2L, 5L, 3L)) as LocalPayloadCopy.Result.Copied
        assertEquals(listOf("ab", "cdefg", "hij"), listOf("1", "2", "3").map { File(to, "x/$it").readText() })
        assertTrue(done.originals.all { LocalPayloadCopy.originalIntact(from.toPath(), it) })
        assertTrue(done.created.all { LocalPayloadCopy.intact(to.toPath(), it) })
        assertEquals(10L, done.bytes)
    }

    @Test fun unsafeOrCollidingRenamedTargetsWriteNothing() {
        val from = temp.newFolder("from")
        val to = temp.newFolder("to")
        File(from, "a").writeText("aaaa")
        File(from, "b").writeText("bbbb")
        fun copy(vararg targets: String) = LocalPayloadCopy.copy(from, to, listOf("a", "b"), listOf(4L, 4L),
            targets = targets.toList(), usableSpace = { Long.MAX_VALUE })
        assertTrue(copy("same", "same") is LocalPayloadCopy.Result.Refused)
        assertTrue(copy("dir", "dir/inner") is LocalPayloadCopy.Result.Refused)
        assertTrue(copy("../escape", "b") is LocalPayloadCopy.Result.Refused)
        assertTrue(copy("/abs", "b") is LocalPayloadCopy.Result.Refused)
        File(to, "taken").writeText("keep")
        assertTrue(copy("x", "taken") is LocalPayloadCopy.Result.Refused)
        assertEquals("keep", File(to, "taken").readText())
        assertEquals(listOf("taken"), to.list()!!.toList())
        assertFalse(File(to.parentFile, "escape").exists())
        assertEquals("aaaa", File(from, "a").readText())
    }

    @Test fun linkedSourceParentCannotSupplyRelocationBytes() {
        val from = temp.newFolder("from")
        val to = temp.newFolder("to")
        val outside = temp.newFolder("outside")
        File(outside, "item").writeText("keep")
        Files.createSymbolicLink(File(from, "nested").toPath(), outside.toPath())
        val result = LocalPayloadCopy.copy(from, to, listOf("nested/item"), listOf(4L),
            usableSpace = { Long.MAX_VALUE })
        assertTrue(result is LocalPayloadCopy.Result.Refused)
        assertTrue(to.listFiles()!!.isEmpty())
    }

    @Test fun replacedDestinationParentCannotReceiveTheNextFileOrLoseTheFirst() {
        val from = temp.newFolder("from")
        val to = temp.newFolder("to")
        val source = File(from, "set").apply { check(mkdir()) }
        File(source, "a").writeText("keep")
        File(source, "b").writeText("next")
        val target = File(to, "set")
        val moved = File(to, "moved")
        val result = LocalPayloadCopy.copy(from, to, listOf("set/a", "set/b"), listOf(4L, 4L),
            usableSpace = { Long.MAX_VALUE }, afterFile = { index ->
                if (index == 0) {
                    check(target.renameTo(moved))
                    check(target.mkdir())
                    check(File(moved, "a").renameTo(File(target, "a")))
                }
            })
        assertTrue(result is LocalPayloadCopy.Result.Stopped && !result.cleaned)
        assertEquals("keep", File(target, "a").readText())
        assertFalse(File(target, "b").exists())
    }

    @Test fun stopAfterLastFileRollsBackOnlyTheCompletedCopy() {
        val from = temp.newFolder("from")
        val to = temp.newFolder("to")
        val payload = File(from, "one").apply { writeText("original") }
        val unrelated = File(to, "keep").apply { writeText("unrelated") }
        var stop = false
        val result = LocalPayloadCopy.copy(from, to, listOf("one"), listOf(payload.length()),
            usableSpace = { Long.MAX_VALUE }, cancelled = { stop }, afterFile = { stop = true })
        assertTrue(result is LocalPayloadCopy.Result.Stopped && result.cleaned)
        assertFalse(File(to, "one").exists())
        assertEquals("original", payload.readText())
        assertEquals("unrelated", unrelated.readText())
    }

    // Owner control: cleanup after a stopped copy removes only what the copy created.
    @Test fun aFileSubstitutedAtACreatedNameIsNeverRemovedByCleanUp() {
        val from = temp.newFolder("from")
        val to = temp.newFolder("to")
        File(from, "Show").mkdirs()
        File(from, "Show/a.bin").writeBytes(ByteArray(10) { 1 })
        File(from, "Show/b.bin").writeBytes(ByteArray(10) { 2 })
        var stop = false
        val result = LocalPayloadCopy.copy(from, to, listOf("Show/a.bin", "Show/b.bin"), listOf(10L, 10L),
            usableSpace = { Long.MAX_VALUE }, cancelled = { stop },
            afterFile = { index ->
                if (index == 0) {
                    // Another writer replaces the copied file at its name, then the copy is stopped.
                    Files.delete(File(to, "Show/a.bin").toPath())
                    File(to, "Show/a.bin").writeBytes(ByteArray(3) { 9 })
                    stop = true
                }
            })
        assertTrue("$result", result is LocalPayloadCopy.Result.Stopped && !result.cleaned)
        assertArrayEquals(ByteArray(3) { 9 }, File(to, "Show/a.bin").readBytes())
        assertFalse(File(to, "Show/b.bin").exists())
        assertArrayEquals(ByteArray(10) { 1 }, File(from, "Show/a.bin").readBytes())
    }

    // Owner control: a file that appears at a name during the copy is never written over.
    @Test fun aFileThatAppearsDuringTheCopyIsNeverOverwritten() {
        val from = temp.newFolder("from")
        val to = temp.newFolder("to")
        File(from, "Show").mkdirs()
        File(from, "Show/a.bin").writeBytes(ByteArray(10) { 1 })
        File(from, "Show/b.bin").writeBytes(ByteArray(10) { 2 })
        val result = LocalPayloadCopy.copy(from, to, listOf("Show/a.bin", "Show/b.bin"), listOf(10L, 10L),
            usableSpace = { Long.MAX_VALUE },
            afterFile = { index -> if (index == 0) File(to, "Show/b.bin").writeBytes(ByteArray(4) { 5 }) })
        assertTrue("$result", result is LocalPayloadCopy.Result.Stopped && !result.cleaned)
        assertArrayEquals(ByteArray(4) { 5 }, File(to, "Show/b.bin").readBytes())
        assertFalse("its own copy was cleaned up", File(to, "Show/a.bin").exists())
    }

    @Test fun aSourceThatChangesDuringTheCopyStopsItAndLeavesNothing() {
        val from = temp.newFolder("from")
        val to = temp.newFolder("to")
        File(from, "Show").mkdirs()
        val a = File(from, "Show/a.bin").apply { writeBytes(ByteArray(10) { 1 }) }
        File(from, "Show/b.bin").writeBytes(ByteArray(10) { 2 })
        val result = LocalPayloadCopy.copy(from, to, listOf("Show/a.bin", "Show/b.bin"), listOf(10L, 10L),
            usableSpace = { Long.MAX_VALUE },
            progress = { if (it == 10L) a.setLastModified(a.lastModified() - 60_000) })
        assertTrue("$result", result is LocalPayloadCopy.Result.Stopped && result.cleaned)
        assertTrue(to.list()!!.isEmpty())
        val short = LocalPayloadCopy.copy(from, to, listOf("Show/a.bin", "Show/b.bin"), listOf(10L, 10L),
            usableSpace = { 10L })
        assertTrue("not enough space is refused before anything", short is LocalPayloadCopy.Result.Refused)
        assertTrue(to.list()!!.isEmpty())
    }

    @Test fun historyReviewAdmitsCurrentV1AndRejectsAnUnrelatedFullIdentityOrGeneration() {
        val f = fixture()
        val device = engine()
        val hash = stoppedSeed(device, f)
        val proof = requireNotNull(device.readVerifiedInfohashes(hash))
        val owner = LocalFolderOwner(proof.identity, proof.nativeRegistration, f.original.path)
        val history = LocalFolderHistory(temp.root)
        history.copy(owner, f.other) { device.copyReviewedPayload(hash, f.other, { false }, {}, owner) }
        val record = history.review(owner, device).single()
        assertTrue(record.contains("Copied 2 files"))
        assertTrue(record.contains("Could not confirm the saved folder"))
        assertTrue(runCatching { history.review(owner.copy(token = "old"), device) }.isFailure)
        val hybrid = owner.copy(identity = owner.identity.copy(v2 = "c".repeat(64)))
        assertTrue(runCatching { history.review(hybrid, device) }.isFailure)
    }

    @Test fun aCompetingClaimAfterCopyPreventsBothSwitchAndCleanup() {
        val f = fixture()
        val device = engine()
        val hash = stoppedSeed(device, f)
        val made = requireNotNull(device.copyStoppedPayload(hash, f.other).first)
        val before = snapshot(f.other)
        val source = temp.newFolder("claim", "Show")
        File(source, "notes.txt").writeBytes(ByteArray(8 * 1024) { 7 })
        File(source, "other.txt").writeBytes(byteArrayOf(1))
        val competing = TorrentBuilder().path(source).pieceSize(16 * 1024)
            .flags(TorrentBuilder.V1_ONLY).generate().entry().bencode()
        val other = device.addStoppedChecked(competing, f.other)
        assertTrue("$other", other is LocalAddResult.AddedStopped)
        assertTrue(device.switchToCopy(made) is LocalMovedFolderRebind.Refused)
        assertEquals(before, snapshot(f.other).filterKeys { it in before })
        assertArrayEquals(f.extra, File(f.other, "Show/notes.txt").readBytes())
    }

    @Test fun aLiveSwitchWithoutAnyDurableDestinationDoesNotAuthorizeRemoval() {
        val f = fixture()
        val device = engine()
        val hash = stoppedSeed(device, f)
        val before = snapshot(f.original)
        val made = requireNotNull(device.copyStoppedPayload(hash, f.other).first)
        val switched = device.switchToCopy(made) as LocalMovedFolderRebind.Rebound
        assertFalse(switched.persisted)
        val result = device.removeOriginalFiles(made)
        assertTrue("$result", result is LocalOriginalRemoval.Refused && "saved transfer" in result.reason)
        assertEquals(before, snapshot(f.original))
        assertArrayEquals(f.extra, File(f.other, "Show/notes.txt").readBytes())
    }

    @Test fun matchingLengthAndTimestampCannotAuthorizeOriginalRemovalOrCleanup() {
        val f = fixture()
        val device = engine(temp.newFolder("state"))
        val hash = stoppedSeed(device, f)
        val made = requireNotNull(device.copyStoppedPayload(hash, f.other).first)
        assertTrue(device.switchToCopy(made) is LocalMovedFolderRebind.Rebound)
        val original = File(f.original, "Show/notes.txt")
        val saved = requireNotNull(LocalExclusiveRename.observe(original.toPath()))
        val changed = f.extra.copyOf().apply { this[0] = (this[0].toInt() xor 1).toByte() }
        original.writeBytes(changed)
        assertTrue(original.setLastModified(saved.identity.modified))
        assertEquals(saved, LocalExclusiveRename.observe(original.toPath()))
        assertTrue(device.removeOriginalFiles(made) is LocalOriginalRemoval.Refused)
        assertArrayEquals(changed, original.readBytes())
        assertArrayEquals(f.extra, File(f.other, "Show/notes.txt").readBytes())
    }

    @Test fun relocationRequiresTheCompleteReceiptAndUnchangedOriginalsThroughSwitch() {
        val f = fixture()
        val device = engine(temp.newFolder("state"))
        val hash = stoppedSeed(device, f)
        val made = requireNotNull(device.copyStoppedPayload(hash, f.other).first)
        val incomplete = made.copy(created = made.created.filter { it.path != "Show/notes.txt" })
        assertTrue(device.switchToCopy(incomplete) is LocalMovedFolderRebind.Refused)
        val notes = File(f.original, "Show/notes.txt")
        val timestamp = Files.getLastModifiedTime(notes.toPath())
        val changed = f.extra.copyOf().apply { this[0]++ }
        notes.writeBytes(changed)
        Files.setLastModifiedTime(notes.toPath(), timestamp)
        assertTrue(device.switchToCopy(made) is LocalMovedFolderRebind.Refused)
        assertEquals(f.original.canonicalFile, File(requireNotNull(device.status(hash)).savePath).canonicalFile)
        assertArrayEquals(changed, notes.readBytes())
        assertArrayEquals(f.extra, File(f.other, "Show/notes.txt").readBytes())
        notes.writeBytes(f.extra)
        Files.setLastModifiedTime(notes.toPath(), timestamp)
        assertTrue(device.switchToCopy(made) is LocalMovedFolderRebind.Rebound)
        assertTrue(device.removeOriginalFiles(incomplete) is LocalOriginalRemoval.Refused)
        assertArrayEquals(f.extra, notes.readBytes())
    }

    @Test fun editedCopyWithOriginalTimestampIsNeitherAdoptedNorUnlinked() {
        val f = fixture()
        val device = engine()
        val hash = stoppedSeed(device, f)
        val made = requireNotNull(device.copyStoppedPayload(hash, f.other).first)
        val path = File(f.other, "Show/notes.txt")
        val saved = requireNotNull(LocalExclusiveRename.observe(path.toPath()))
        val changed = f.extra.copyOf().apply { this[0] = (this[0].toInt() xor 1).toByte() }
        path.writeBytes(changed)
        assertTrue(path.setLastModified(saved.identity.modified))
        assertEquals(saved, LocalExclusiveRename.observe(path.toPath()))
        assertTrue(device.switchToCopy(made) is LocalMovedFolderRebind.Refused)
        val created = made.created.single { it.path == "Show/notes.txt" }
        assertFalse(LocalPayloadCopy.cleanUp(f.other.toPath(), listOf(created)))
        assertArrayEquals(changed, path.readBytes())
        assertEquals(f.original.canonicalFile, File(requireNotNull(device.status(hash)).savePath).canonicalFile)
    }
}
