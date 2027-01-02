package io.github.gamesbyian.chunks.engine

import io.github.gamesbyian.chunks.EngineLocalDetailsPort
import io.github.gamesbyian.chunks.LocalRenamedFileCheck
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
 * TRANSFER-FILE-RECOVERY, Local per-file reattachment against real libtorrent: one file of a
 * stopped seeding job is renamed outside Chunks (a Plex-style name) and an unrelated same-size
 * file appears at the declared name. The reviewed relink changes no file, survives a cold
 * restart through the retained exact map, verifies the renamed bytes, and the job then serves
 * them to a real peer. Wrong bytes stay unverified and Start stays refused.
 */
class LocalFileRelinkEngineTest {
    @get:Rule val temp = TemporaryFolder()
    private val engines = ArrayList<LocalTorrentEngine>()

    @Before fun native() = DesktopLibtorrent.ensureLoaded()
    @After fun stop() { engines.forEach { runCatching { it.close() } } }

    private fun engine(state: File? = null) = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0",
        allowMultipleConnectionsPerIp = true, enableDht = false, enableLsd = false, enablePortMapping = false,
        stateDirectory = state)).also { it.start(); engines += it }

    private fun wait(timeoutMs: Long, condition: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) { if (condition()) return; Thread.sleep(100) }
        throw AssertionError("Timed out")
    }

    private fun snapshot(root: File): Map<String, Pair<Long, Long>> =
        root.walkTopDown().filter { it.isFile }.associate { it.relativeTo(root).path to (it.length() to it.lastModified()) }

    private class Fixture(val place: File, val torrent: ByteArray, val episode: ByteArray, val notes: ByteArray)

    private val declared = "Show/Season 1/Show.S01E01.1080p.WEB.x264-GRP.mkv"
    private val renamed = "Show/Season 1/Show - S01E01 - Pilot.1080p.WEB.x264-GRP.mkv"

    private fun fixture(): Fixture {
        val place = temp.newFolder("Chunks Downloads")
        val show = File(place, "Show").apply { mkdirs() }
        // Odd sizes so pieces span the boundary between the two files.
        val episode = ByteArray(200 * 1024 + 123).also { Random(21).nextBytes(it) }
        val notes = ByteArray(90 * 1024 + 7).also { Random(22).nextBytes(it) }
        File(place, declared).apply { parentFile.mkdirs() }.writeBytes(episode)
        File(show, "notes.txt").writeBytes(notes)
        val torrent = TorrentBuilder().path(show).pieceSize(16 * 1024).flags(TorrentBuilder.V1_ONLY)
            .generate().entry().bencode()
        return Fixture(place, torrent, episode, notes)
    }

    /** Seed, stop, then rename the episode outside Chunks and plant a same-size canary. */
    private fun stoppedAfterExternalRename(device: LocalTorrentEngine, f: Fixture, renamedBytes: ByteArray? = null,
                                             verifyOnAdd: Boolean = false): String {
        val hash = (device.addStoppedChecked(f.torrent, f.place) as LocalAddResult.AddedStopped).status.infoHash
        if (verifyOnAdd) {
            assertTrue(device.beginStoppedVerification(hash))
            wait(30_000) { device.status(hash)?.let {
                it.stopped && !it.stopsAfterCheck && it.state == LocalTransferState.SEEDING
            } == true }
            assertFalse(device.beginStoppedVerification(hash))
        }
        assertEquals(LocalCommandOutcome.VERIFIED, device.resume(hash).outcome)
        wait(30_000) { device.status(hash)?.state == LocalTransferState.SEEDING }
        assertEquals(LocalCommandOutcome.VERIFIED, device.pause(hash).outcome)
        Files.move(File(f.place, declared).toPath(), File(f.place, renamed).toPath())
        renamedBytes?.let { File(f.place, renamed).writeBytes(it) }
        File(f.place, declared).writeBytes(ByteArray(f.episode.size) { 0x5A })
        return hash
    }

    /** The identity the UI carries from its last descriptor check to the engine's commit. */
    private fun checked(f: Fixture, index: Int, path: String = renamed) =
        mapOf(index to requireNotNull(LocalBackingIdentity.of(File(f.place, path).toPath())))

    private fun episodeIndex(device: LocalTorrentEngine, hash: String) =
        device.files(hash)!!.single { it.path == declared || it.path == renamed }.index

    @Test fun secondReattachmentKeepsTheFirstReviewedSiblingAndRejectsItsReplacement() {
        val f = fixture()
        val state = temp.newFolder("state")
        val device = engine(state)
        val hash = stoppedAfterExternalRename(device, f)
        val port = EngineLocalDetailsPort(device)
        fun review() = requireNotNull(LocalRenamedFileCheck.capture(port, hash, withSibling = true))
            .single { it.window.path == "Show/notes.txt" }
        val stale = review()
        val index = episodeIndex(device, hash)
        fun attach(i: Int, path: String): LocalFileRelink {
            val row = requireNotNull(device.status(hash))
            return device.relinkFiles(hash, row.nativeReviewToken, row.savePath, mapOf(i to path), checked(f, i, path))
        }
        assertTrue((attach(index, renamed) as LocalFileRelink.Relinked).verified)
        assertFalse(stale.current(port))
        val second = review()
        assertEquals(renamed, second.window.siblings.single().path)
        val next = "Show/readme.txt"
        Files.move(File(f.place, second.window.path).toPath(), File(f.place, next).toPath())
        val original = File(f.place, renamed)
        val held = File(f.place, "saved")
        Files.move(original.toPath(), held.toPath())
        original.writeBytes(f.episode)
        assertEquals(null, LocalRenamedFileCheck.capture(port, hash, withSibling = true))
        assertTrue(attach(second.window.index, next) is LocalFileRelink.Refused)
        assertTrue(original.delete())
        Files.move(held.toPath(), original.toPath())
        val before = snapshot(f.place)
        assertTrue((attach(review().window.index, next) as LocalFileRelink.Relinked).verified)
        assertTrue(device.saveResumeDataFor(hash))
        device.close()
        engines.remove(device)
        val cold = engine(state)
        assertEquals(setOf(renamed, next), requireNotNull(cold.files(hash)).map { it.path }.toSet())
        assertEquals(before, snapshot(f.place))
        assertArrayEquals(f.notes, File(f.place, next).readBytes())
        assertArrayEquals(f.episode, original.readBytes())
        assertTrue(requireNotNull(cold.status(hash)).stopped)
    }

    @Test fun reattachDeclaredNameAfterMappingKeepsBothIndependentCopiesAndProofCold() {
        val f = fixture()
        val state = temp.newFolder("state")
        val device = engine(state)
        val hash = stoppedAfterExternalRename(device, f)
        val index = episodeIndex(device, hash)
        fun attach(path: String): LocalFileRelink {
            val review = requireNotNull(device.status(hash))
            return device.relinkFiles(hash, review.nativeReviewToken, review.savePath,
                mapOf(index to path), checked(f, index, path))
        }
        val first = attach(renamed)
        assertTrue(first is LocalFileRelink.Relinked && first.verified)
        // The user independently restores a copy and selects it for reattachment.
        File(f.place, declared).writeBytes(f.episode)
        val before = snapshot(f.place)
        val returned = attach(declared)
        assertTrue("$returned", returned is LocalFileRelink.Relinked && returned.verified)
        assertTrue(device.saveResumeDataFor(hash))
        device.close()
        engines.remove(device)
        val cold = engine(state)
        wait(20_000) { cold.status(hash) != null }
        val row = requireNotNull(cold.status(hash))
        assertTrue(row.stopped)
        assertEquals(declared, cold.files(hash)!!.single { it.index == index }.path)
        assertEquals(LocalDeleteDataDispatch.REFUSED, cold.removeWithDataIfMatching(
            hash, row.name, row.savePath, row.nativeReviewToken).dispatch)
        assertEquals(before, snapshot(f.place))
        assertArrayEquals(f.episode, File(f.place, declared).readBytes())
        assertArrayEquals(f.episode, File(f.place, renamed).readBytes())
    }

    @Test fun aRenamedFileIsReattachedVerifiedRestoredColdAndServedToARealPeer() {
        val f = fixture()
        val state = temp.newFolder("state")
        val device = engine(state)
        val hash = stoppedAfterExternalRename(device, f, verifyOnAdd = true)
        assertFalse("Start must not rearm the implicit Add check", device.beginStoppedVerification(hash))
        val index = episodeIndex(device, hash)
        val before = snapshot(f.place)
        val review = device.status(hash)!!

        val result = device.relinkFiles(hash, review.nativeReviewToken, review.savePath, mapOf(index to renamed), checked(f, index))
        result as LocalFileRelink.Relinked
        assertEquals(LocalCommandOutcome.VERIFIED, result.check)
        assertTrue("every mapped file verified", result.verified)
        assertEquals(1_000_000, result.status!!.progressPpm)
        assertTrue(result.status!!.stopped)
        assertEquals("no file was moved, created or deleted", before, snapshot(f.place))
        assertEquals(renamed, device.files(hash)!!.single { it.index == index }.path)
        assertTrue("the old review is stale", device.status(hash)!!.nativeReviewToken != review.nativeReviewToken)

        // A different torrent may not claim the reattached backing name.
        val other = File(temp.newFolder("other source"), "Show").apply { mkdirs() }
        File(other, "Season 1").mkdirs()
        File(other, "Season 1/Show - S01E01 - Pilot.1080p.WEB.x264-GRP.mkv").writeBytes(ByteArray(10) { 1 })
        val competing = TorrentBuilder().path(other).pieceSize(16 * 1024).flags(TorrentBuilder.V1_ONLY)
            .generate().entry().bencode()
        assertTrue(device.addStoppedChecked(competing, f.place) is LocalAddResult.Refused)

        // Delete data is not offered for a reattached layout.
        val current = device.status(hash)!!
        assertEquals(LocalDeleteDataDispatch.REFUSED, device.removeWithDataIfMatching(
            hash, current.name, current.savePath, current.nativeReviewToken).dispatch)
        assertEquals(before, snapshot(f.place))

        // Cold restart: the retained exact map, not the lossy native export, is admitted.
        device.close(); engines.remove(device)
        val again = engine(state)
        wait(20_000) { again.status(hash) != null }
        assertTrue(again.restoreProblems.toString(), again.restoreProblems.isEmpty())
        assertEquals(renamed, again.files(hash)!!.single { it.index == index }.path)
        assertEquals(LocalCommandOutcome.VERIFIED, again.resume(hash).outcome)
        wait(30_000) { again.status(hash)?.state == LocalTransferState.SEEDING }
        assertEquals(before, snapshot(f.place))

        // A real peer downloads the declared layout from the renamed bytes.
        val peer = engine()
        val target = temp.newFolder("peer")
        val added = peer.addStopped(f.torrent, target, listOf(InetSocketAddress("127.0.0.1", again.listenPort())))
        val peerHash = (added as LocalAddResult.AddedStopped).status.infoHash
        assertEquals(LocalCommandOutcome.VERIFIED, peer.resume(peerHash).outcome)
        wait(60_000) { peer.status(peerHash)?.progressPpm == 1_000_000 }
        assertTrue(peer.flushCompletedForLibraryRead(peerHash, 30_000L))
        assertArrayEquals(f.episode, File(target, declared).readBytes())
        assertArrayEquals(f.notes, File(target, "Show/notes.txt").readBytes())
        assertTrue("the declared-name canary is untouched",
            File(f.place, declared).readBytes().all { it == 0x5A.toByte() })
        assertArrayEquals(f.episode, File(f.place, renamed).readBytes())
        println("CHUNKS_FILE_RELINK: hash=$hash index=$index verified_ppm=${result.status!!.progressPpm} restart=seeding peer=complete")
    }

    @Test fun shareModeAndPendingReattachmentCannotSupersedeEachOthersSavedChoices() {
        val f = fixture()
        val state = temp.newFolder("state")
        val device = engine(state)
        val hash = stoppedAfterExternalRename(device, f)
        val index = episodeIndex(device, hash)
        val row = requireNotNull(device.status(hash))
        val original = device.files(hash)!!.map { it.priority }
        fun attach() = device.relinkFiles(hash, row.nativeReviewToken, row.savePath, mapOf(index to renamed),
            checked(f, index))
        assertEquals(LocalShareModeOutcome.ENTERED, device.enterShareMode(row))
        assertTrue(attach() is LocalFileRelink.Refused)
        assertEquals(row.nativeReviewToken, device.status(hash)?.nativeReviewToken)
        assertEquals(LocalShareModeOutcome.EXITED, device.exitShareMode(row))
        assertEquals(original, device.files(hash)!!.map { it.priority })
        File(f.place, renamed).writeBytes(ByteArray(f.episode.size))
        val pending = attach() as LocalFileRelink.Relinked
        assertFalse(pending.verified)
        val stopped = requireNotNull(device.status(hash))
        assertEquals(LocalShareModeOutcome.CHANGED, device.enterShareMode(stopped))
        val file = device.files(hash)!!.single { it.index == index }
        assertEquals(LocalCommandOutcome.REFUSED, device.setFileWanted(hash, file, false))
        assertEquals(LocalFileBatchOutcome.STALE_REVIEW, device.setFilePriority(hash, file, 1))
        assertEquals(original, device.files(hash)!!.map { it.priority })
        assertEquals(LocalCommandOutcome.REFUSED, device.resume(hash).outcome)
        File(f.place, renamed).writeBytes(f.episode)
        assertEquals(LocalCommandOutcome.VERIFIED, device.recheckRegistration(stopped).outcome)
        val confirmed = requireNotNull(device.status(hash))
        assertEquals(LocalShareModeOutcome.ENTERED, device.enterShareMode(confirmed))
        assertEquals(LocalShareModeOutcome.EXITED, device.exitShareMode(confirmed))
        assertEquals(original, device.files(hash)!!.map { it.priority })
        swapForEqualBytes(f)
        assertEquals(LocalShareModeOutcome.CHANGED, device.enterShareMode(confirmed))
        assertEquals(LocalCommandOutcome.REFUSED, device.setFileWanted(hash, device.reviewFile(hash, index), false))
        assertArrayEquals(f.episode, File(f.place, renamed).readBytes())
        assertArrayEquals(ByteArray(f.episode.size) { 0x5A }, File(f.place, declared).readBytes())
    }

    @Test fun wrongBytesStayUnverifiedAndStartStaysRefusedAcrossRestart() {
        val f = fixture()
        val state = temp.newFolder("state")
        val device = engine(state)
        val corrupted = f.episode.copyOf().also { it[70_000] = (it[70_000] + 1).toByte() }
        val hash = stoppedAfterExternalRename(device, f, renamedBytes = corrupted)
        val index = episodeIndex(device, hash)
        val review = device.status(hash)!!
        val result = device.relinkFiles(hash, review.nativeReviewToken, review.savePath, mapOf(index to renamed), checked(f, index))
        result as LocalFileRelink.Relinked
        assertFalse(result.verified)
        assertTrue(result.status!!.progressPpm < 1_000_000)
        assertEquals(LocalCommandOutcome.REFUSED, device.resume(hash).outcome)
        assertTrue(device.status(hash)!!.error!!.contains("Recheck"))

        device.close(); engines.remove(device)
        val again = engine(state)
        wait(20_000) { again.status(hash) != null }
        assertEquals(LocalCommandOutcome.REFUSED, again.resume(hash).outcome)
        assertTrue(again.status(hash)!!.stopped)
        assertArrayEquals(corrupted, File(f.place, renamed).readBytes())
        assertTrue(File(f.place, declared).readBytes().all { it == 0x5A.toByte() })

        // Repairing the bytes and an explicit stopped Recheck files then permits Start.
        File(f.place, renamed).writeBytes(f.episode)
        assertEquals(LocalCommandOutcome.VERIFIED, again.recheckStopped(hash, 60_000).outcome)
        assertEquals(LocalCommandOutcome.VERIFIED, again.resume(hash).outcome)
        wait(30_000) { again.status(hash)?.state == LocalTransferState.SEEDING }
    }

    @Test fun lostDescriptorProofAtTheCommitFenceRestoresTheHandleAndDoesNotCommitAMap() {
        val f = fixture()
        val state = temp.newFolder("state")
        val device = engine(state)
        val hash = stoppedAfterExternalRename(device, f)
        val index = episodeIndex(device, hash)
        val review = requireNotNull(device.status(hash))
        val before = snapshot(f.place)
        var checks = 0
        val refused = device.relinkFiles(hash, review.nativeReviewToken, review.savePath,
            mapOf(index to renamed), checked(f, index)) { ++checks == 1 }
        assertTrue(refused is LocalFileRelink.Refused)
        assertEquals(2, checks)
        assertEquals(before, snapshot(f.place))
        assertEquals(review.nativeReviewToken, device.status(hash)?.nativeReviewToken)
        assertEquals(declared, device.files(hash)!!.single { it.index == index }.path)
        assertTrue(device.relinkFiles(hash, review.nativeReviewToken, review.savePath,
            mapOf(index to renamed), checked(f, index)) is LocalFileRelink.Relinked)
    }

    @Test fun unsafeOrStaleRelinksChangeNothing() {
        val f = fixture()
        val state = temp.newFolder("state")
        val device = engine(state)
        val hash = stoppedAfterExternalRename(device, f)
        val index = episodeIndex(device, hash)
        val review = device.status(hash)!!
        var before = snapshot(f.place)
        fun refused(map: Map<Int, String>, token: String = review.nativeReviewToken, path: String = review.savePath) {
            val identities = map.mapValues { (i, p) ->
                LocalBackingIdentity.of(File(f.place, p).toPath()) ?: LocalBackingIdentity(0, 0, 0) }
            val result = device.relinkFiles(hash, token, path, map, identities)
            assertTrue("$map -> $result", result is LocalFileRelink.Refused)
            assertEquals(before, snapshot(f.place))
            assertEquals(declared, device.files(hash)!!.single { it.index == index }.path)
        }
        refused(mapOf(index to renamed), token = "stale")
        refused(mapOf(index to renamed), path = f.place.parentFile.absolutePath)
        refused(mapOf(index to "Show/notes.txt"))
        refused(mapOf(index to "Show/Season 1/missing.mkv"))
        refused(mapOf(index to "../outside.mkv"))
        refused(mapOf(index to "show/Season 1/x.mkv"))
        refused(mapOf(index + 99 to renamed))
        // A second link to the same bytes is shared backing, not an exclusive file.
        val link = File(f.place, "Show/Season 1/linked.mkv")
        Files.createLink(link.toPath(), File(f.place, renamed).toPath())
        before = snapshot(f.place)
        refused(mapOf(index to renamed))
        assertTrue(link.delete())
        // A running job is refused.
        File(f.place, declared).delete()
        Files.move(File(f.place, renamed).toPath(), File(f.place, declared).toPath())
        assertEquals(LocalCommandOutcome.VERIFIED, device.resume(hash).outcome)
        wait(30_000) { device.status(hash)?.state == LocalTransferState.SEEDING }
        val running = device.status(hash)!!
        assertTrue(device.relinkFiles(hash, running.nativeReviewToken, running.savePath,
            mapOf(index to declared), checked(f, index, declared)) is LocalFileRelink.Refused)
        // Nothing durable changed: a cold restart restores the declared layout.
        device.close(); engines.remove(device)
        val again = engine(state)
        wait(20_000) { again.status(hash) != null }
        assertEquals(declared, again.files(hash)!!.single { it.index == index }.path)
        assertTrue(again.restoreProblems.isEmpty())
    }

    @Test fun aPathReplacedAfterItsCheckIsRefusedAndNothingChanges() {
        val f = fixture()
        val state = temp.newFolder("state")
        val device = engine(state)
        val hash = stoppedAfterExternalRename(device, f)
        val index = episodeIndex(device, hash)
        val review = device.status(hash)!!
        val identity = checked(f, index)
        // Same name, same bytes and length, different file: the checked descriptor is gone.
        val staged = File(f.place, "Show/Season 1/.staged")
        staged.writeBytes(f.episode)
        Files.move(staged.toPath(), File(f.place, renamed).toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        val before = snapshot(f.place)
        val result = device.relinkFiles(hash, review.nativeReviewToken, review.savePath, mapOf(index to renamed), identity)
        assertTrue("$result", result is LocalFileRelink.Refused)
        assertEquals(before, snapshot(f.place))
        assertEquals(declared, device.files(hash)!!.single { it.index == index }.path)
        assertEquals(review.nativeReviewToken, device.status(hash)!!.nativeReviewToken)
        // Identities must cover exactly the proposed files.
        assertTrue(device.relinkFiles(hash, review.nativeReviewToken, review.savePath, mapOf(index to renamed),
            emptyMap()) is LocalFileRelink.Refused)
        device.close(); engines.remove(device)
        val again = engine(state)
        wait(20_000) { again.status(hash) != null }
        assertEquals(declared, again.files(hash)!!.single { it.index == index }.path)
    }

    @Test fun aCommitThatThrowsKeepsBothLayoutsFencedUntilTheRecordIsReopened() {
        val f = fixture()
        val state = temp.newFolder("state")
        val device = engine(state)
        val hash = stoppedAfterExternalRename(device, f)
        val index = episodeIndex(device, hash)
        val review = device.status(hash)!!
        val before = snapshot(f.place)
        device.relinkCommitFault = { throw java.io.IOException("commit outcome unknown") }
        val result = device.relinkFiles(hash, review.nativeReviewToken, review.savePath, mapOf(index to renamed), checked(f, index))
        device.relinkCommitFault = null
        assertTrue("$result", result is LocalFileRelink.Uncertain)
        assertEquals(before, snapshot(f.place))
        // The old handle can neither Start, Recheck, be removed nor overwrite the possible new map.
        assertEquals(LocalCommandOutcome.REFUSED, device.resume(hash).outcome)
        assertTrue(device.status(hash)!!.error!!.contains("Restart"))
        assertEquals(LocalCommandOutcome.REFUSED, device.recheckStopped(hash, 5_000).outcome)
        val current = device.status(hash)!!
        assertFalse(device.removeKeepingDataIfMatching(hash, current.name, current.savePath, current.nativeReviewToken))
        assertTrue(device.relinkFiles(hash, current.nativeReviewToken, current.savePath, mapOf(index to renamed),
            checked(f, index)) is LocalFileRelink.Refused)
        // Another job cannot claim the unconfirmed target name.
        val other = File(temp.newFolder("other source"), "Show").apply { mkdirs() }
        File(other, "Season 1").mkdirs()
        File(other, "Season 1/Show - S01E01 - Pilot.1080p.WEB.x264-GRP.mkv").writeBytes(ByteArray(10) { 1 })
        val competing = TorrentBuilder().path(other).pieceSize(16 * 1024).flags(TorrentBuilder.V1_ONLY)
            .generate().entry().bencode()
        assertTrue(device.addStoppedChecked(competing, f.place) is LocalAddResult.Refused)
        assertEquals(before, snapshot(f.place))
        // The commit did land: reopening the durable record admits the new layout, which no
        // save from the fenced old handle overwrote.
        device.close(); engines.remove(device)
        val again = engine(state)
        wait(20_000) { again.status(hash) != null }
        assertTrue(again.restoreProblems.toString(), again.restoreProblems.isEmpty())
        assertEquals(renamed, again.files(hash)!!.single { it.index == index }.path)
        assertEquals(LocalCommandOutcome.REFUSED, again.resume(hash).outcome)
        assertEquals(LocalCommandOutcome.VERIFIED, again.recheckStopped(hash, 60_000).outcome)
        assertEquals(LocalCommandOutcome.VERIFIED, again.resume(hash).outcome)
        wait(30_000) { again.status(hash)?.state == LocalTransferState.SEEDING }
        assertArrayEquals(f.episode, File(f.place, renamed).readBytes())
    }

    @Test fun aSameBytesReplacementAfterTheCommitStaysUnresolvedThroughColdReopenUntilRestored() {
        val f = fixture()
        val state = temp.newFolder("state")
        val device = engine(state)
        val hash = stoppedAfterExternalRename(device, f)
        val index = episodeIndex(device, hash)
        val review = device.status(hash)!!
        // After the snapshot naming the reviewed inode commits, an equal-byte different file
        // takes the reviewed name. A piece check alone would accept it.
        device.relinkCommitFault = {
            val staged = File(f.place, "Show/Season 1/.staged").apply { writeBytes(f.episode) }
            Files.move(staged.toPath(), File(f.place, renamed).toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        }
        val result = device.relinkFiles(hash, review.nativeReviewToken, review.savePath, mapOf(index to renamed), checked(f, index))
        device.relinkCommitFault = null
        assertTrue("$result", result is LocalFileRelink.Uncertain)
        val replacedAt = snapshot(f.place)
        fun unresolvedAndFenced(engine: LocalTorrentEngine) {
            assertEquals(true, engine.pendingReattachment(hash)?.unresolved)
            assertTrue(engine.status(hash)!!.error!!.contains("no longer the file that was checked"))
            assertEquals(LocalCommandOutcome.REFUSED, engine.resume(hash).outcome)
            assertEquals(LocalCommandOutcome.REFUSED, engine.recheckStopped(hash, 5_000).outcome)
            val current = engine.status(hash)!!
            assertTrue(engine.relinkFiles(hash, current.nativeReviewToken, current.savePath, mapOf(index to renamed),
                checked(f, index)) is LocalFileRelink.Refused)
            // Neither the reviewed name nor the prior declared name can be claimed by another job.
            for (claimed in listOf("Show - S01E01 - Pilot.1080p.WEB.x264-GRP.mkv", "Show.S01E01.1080p.WEB.x264-GRP.mkv")) {
                val other = File(temp.newFolder(), "Show").apply { mkdirs() }
                File(other, "Season 1").mkdirs()
                File(other, "Season 1/$claimed").writeBytes(ByteArray(10) { 1 })
                val competing = TorrentBuilder().path(other).pieceSize(16 * 1024).flags(TorrentBuilder.V1_ONLY)
                    .generate().entry().bencode()
                assertTrue(claimed, engine.addStoppedChecked(competing, f.place) is LocalAddResult.Refused)
            }
            assertEquals(replacedAt, snapshot(f.place))
        }
        unresolvedAndFenced(device)

        device.close(); engines.remove(device)
        val again = engine(state)
        wait(20_000) { again.status(hash) != null }
        assertTrue(again.restoreProblems.toString(), again.restoreProblems.isEmpty())
        assertEquals(renamed, again.files(hash)!!.single { it.index == index }.path)
        unresolvedAndFenced(again)

        // The explicit recovery restores the retained prior snapshot; no file changes.
        val current = again.status(hash)!!
        assertTrue(again.restorePriorLayout(hash, "stale") is LocalFileRelink.Refused)
        val restored = again.restorePriorLayout(hash, current.nativeReviewToken)
        assertTrue("$restored", restored is LocalFileRelink.Relinked)
        assertEquals(null, again.pendingReattachment(hash))
        assertEquals(declared, again.files(hash)!!.single { it.index == index }.path)
        assertEquals(replacedAt, snapshot(f.place))
        again.close(); engines.remove(again)
        val third = engine(state)
        wait(20_000) { third.status(hash) != null }
        assertTrue(third.restoreProblems.isEmpty())
        assertEquals(declared, third.files(hash)!!.single { it.index == index }.path)
        assertEquals(null, third.pendingReattachment(hash))
        assertEquals(replacedAt, snapshot(f.place))
    }

    @Test fun aPendingReattachmentKeepsThePriorLayoutClaimedUntilItsCheckConfirmsIt() {
        val f = fixture()
        val state = temp.newFolder("state")
        val device = engine(state)
        // The reviewed file does not yet hold the right bytes, so the relink's own check
        // cannot confirm it and the layout deterministically stays pending.
        val hash = stoppedAfterExternalRename(device, f, renamedBytes = ByteArray(f.episode.size) { 0x33 })
        val index = episodeIndex(device, hash)
        val review = device.status(hash)!!
        val result = device.relinkFiles(hash, review.nativeReviewToken, review.savePath, mapOf(index to renamed),
            checked(f, index))
        assertTrue("$result", result is LocalFileRelink.Relinked && !result.verified)
        fun competingFor(name: String): ByteArray {
            val other = File(temp.newFolder(), "Show").apply { mkdirs() }
            File(other, "Season 1").mkdirs()
            File(other, "Season 1/$name").writeBytes(ByteArray(10) { 1 })
            return TorrentBuilder().path(other).pieceSize(16 * 1024).flags(TorrentBuilder.V1_ONLY).generate().entry().bencode()
        }
        val priorName = "Show.S01E01.1080p.WEB.x264-GRP.mkv"
        wait(60_000) { device.status(hash)?.state != LocalTransferState.CHECKING }
        // A check that did not verify the mapped file is not a confirmation: still pending, both names claimed.
        assertEquals(false, device.pendingReattachment(hash)?.unresolved)
        assertEquals(LocalCommandOutcome.REFUSED, device.resume(hash).outcome)
        val blocked = device.addStoppedChecked(competingFor(priorName), f.place)
        println("CHUNKS_PENDING_PRIOR_CLAIM: $blocked")
        assertTrue("$blocked", blocked is LocalAddResult.Refused && blocked.reason.contains("reserve"))
        // The right bytes written into the same reviewed file; a confirming stopped check then
        // promotes the layout and only then releases the prior name.
        val before = checked(f, index)
        File(f.place, renamed).writeBytes(f.episode)
        assertEquals(before, checked(f, index))
        assertEquals(LocalCommandOutcome.VERIFIED, device.recheckStopped(hash, 60_000).outcome)
        assertEquals(null, device.pendingReattachment(hash))
        device.close(); engines.remove(device)
        val again = engine(state)
        wait(20_000) { again.status(hash) != null }
        assertEquals(null, again.pendingReattachment(hash))
        assertEquals(LocalCommandOutcome.VERIFIED, again.resume(hash).outcome)
    }

    private fun competingFor(name: String): ByteArray {
        val other = File(temp.newFolder(), "Show").apply { mkdirs() }
        File(other, "Season 1").mkdirs()
        File(other, "Season 1/$name").writeBytes(ByteArray(10) { 1 })
        return TorrentBuilder().path(other).pieceSize(16 * 1024).flags(TorrentBuilder.V1_ONLY).generate().entry().bencode()
    }

    private val priorName = "Show.S01E01.1080p.WEB.x264-GRP.mkv"
    private val renamedName = renamed.substringAfterLast('/')

    private fun assertBothNamesHeld(device: LocalTorrentEngine, f: Fixture, hash: String, removable: Boolean = false) {
        for (name in listOf(priorName, renamedName)) {
            val blocked = device.addStoppedChecked(competingFor(name), f.place)
            assertTrue("$name: $blocked", blocked is LocalAddResult.Refused && blocked.reason.contains("reserve"))
        }
        assertEquals(LocalCommandOutcome.REFUSED, device.resume(hash).outcome)
        // A reopened pending layout may still be removed keeping its files; an unconfirmed one may not.
        if (!removable) assertFalse(device.removeKeepingData(hash))
    }

    @Test fun aConfirmedCheckIsNotReportedVerifiedUntilItsPromotedRecordIsDurable() {
        val f = fixture()
        val state = temp.newFolder("state")
        val device = engine(state)
        val hash = stoppedAfterExternalRename(device, f)
        val index = episodeIndex(device, hash)
        val review = device.status(hash)!!
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        device.promotionSaveFault = { entered.countDown(); release.await() }
        val outcome = java.util.concurrent.atomic.AtomicReference<LocalFileRelink?>()
        val worker = Thread {
            outcome.set(device.relinkFiles(hash, review.nativeReviewToken, review.savePath, mapOf(index to renamed),
                checked(f, index)))
        }.apply { start() }
        assertTrue(entered.await(60, java.util.concurrent.TimeUnit.SECONDS))
        // Held between the confirming check and its durable save: still pending, both names held,
        // no Start, no Remove, no other reattachment change.
        assertEquals(false, device.pendingReattachment(hash)?.unresolved)
        assertBothNamesHeld(device, f, hash)
        assertTrue(device.restorePriorLayout(hash, device.status(hash)!!.nativeReviewToken) is LocalFileRelink.Refused)
        device.promotionSaveFault = null
        release.countDown()
        worker.join(60_000)
        val result = outcome.get()
        assertTrue("$result", result is LocalFileRelink.Relinked && result.verified)
        assertEquals(null, device.pendingReattachment(hash))
        // Only the durable promotion releases the prior name.
        assertTrue(device.addStoppedChecked(competingFor(priorName), f.place) !is LocalAddResult.Refused)
        val blocked = device.addStoppedChecked(competingFor(renamedName), f.place)
        assertTrue("$blocked", blocked is LocalAddResult.Refused)
    }

    @Test fun anOrdinaryCheckpointCannotCommitAPromotionThatHasNotBeenDispatched() {
        val f = fixture()
        val state = temp.newFolder("state")
        val device = engine(state)
        val hash = stoppedAfterExternalRename(device, f)
        val index = episodeIndex(device, hash)
        val review = requireNotNull(device.status(hash))
        var attempted = false
        device.promotionSaveFault = {
            // A completion or lifecycle checkpoint can arrive after staging and
            // before the promotion's own save. It cannot publish that intent.
            attempted = true
            device.saveResumeDataFor(hash)
            throw java.io.IOException("promotion never dispatched")
        }
        val result = device.relinkFiles(hash, review.nativeReviewToken, review.savePath,
            mapOf(index to renamed), checked(f, index))
        assertTrue(attempted)
        assertTrue("$result", result is LocalFileRelink.Relinked && !result.verified)
        device.close()
        engines.remove(device)
        val again = engine(state)
        wait(20_000) { again.status(hash) != null }
        assertEquals(false, again.pendingReattachment(hash)?.unresolved)
        assertBothNamesHeld(again, f, hash, removable = true)
        assertEquals(LocalCommandOutcome.VERIFIED, again.recheckStopped(hash, 60_000).outcome)
        assertEquals(null, again.pendingReattachment(hash))
    }

    @Test fun aFinalSaveThatFailsLeavesTheLayoutUnverifiedWithBothClaimsUntilReopened() {
        val f = fixture()
        val state = temp.newFolder("state")
        val device = engine(state)
        val hash = stoppedAfterExternalRename(device, f)
        val index = episodeIndex(device, hash)
        val review = device.status(hash)!!
        device.promotionSaveFault = { throw java.io.IOException("final save refused") }
        val result = device.relinkFiles(hash, review.nativeReviewToken, review.savePath, mapOf(index to renamed),
            checked(f, index))
        println("CHUNKS_PROMOTION_SAVE_FAILED: $result")
        assertTrue("$result", result is LocalFileRelink.Relinked && !result.verified)
        assertTrue(device.status(hash)!!.error!!.contains("Saving the reattachment did not confirm"))
        assertBothNamesHeld(device, f, hash)
        assertEquals("Its progress is not saved until a restart", 1, device.savingProblem?.needRestart)
        assertEquals(LocalCommandOutcome.REFUSED, device.recheckStopped(hash, 5_000).outcome)
        // A restart reopens what the store holds: the pending record, checked again from scratch.
        device.close(); engines.remove(device)
        val again = engine(state)
        wait(20_000) { again.status(hash) != null }
        assertEquals(false, again.pendingReattachment(hash)?.unresolved)
        assertBothNamesHeld(again, f, hash, removable = true)
        assertEquals(LocalCommandOutcome.VERIFIED, again.recheckStopped(hash, 60_000).outcome)
        assertEquals(null, again.pendingReattachment(hash))
        assertEquals(LocalCommandOutcome.VERIFIED, again.resume(hash).outcome)
    }

    @Test fun readingAnUnchangedPendingPromotionKeepsBothClaimsAndStillRequiresRecheck() {
        val f = fixture()
        val device = engine(temp.newFolder("readback-state"))
        val hash = stoppedAfterExternalRename(device, f)
        val index = episodeIndex(device, hash)
        val review = requireNotNull(device.status(hash))
        device.promotionSaveFault = { throw java.io.IOException("promotion not sent") }
        val result = device.relinkFiles(hash, review.nativeReviewToken, review.savePath, mapOf(index to renamed),
            checked(f, index))
        assertTrue(result is LocalFileRelink.Relinked && !result.verified)
        assertTrue(device.savingProblem?.canCheckLayout == true)
        assertTrue(device.recoverSaving())
        assertEquals(null, device.savingProblem)
        assertBothNamesHeld(device, f, hash, removable = true)
        device.promotionSaveFault = null
        assertEquals(LocalCommandOutcome.VERIFIED, device.recheckStopped(hash, 60_000).outcome)
        assertEquals(null, device.pendingReattachment(hash))
    }

    /** Equal bytes, length and modification time, but a different file. */
    private fun swapForEqualBytes(f: Fixture) {
        val target = File(f.place, renamed)
        val modified = target.lastModified()
        val staged = File(target.parentFile, ".swap").apply { writeBytes(target.readBytes()); setLastModified(modified) }
        Files.move(staged.toPath(), target.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING,
            java.nio.file.StandardCopyOption.ATOMIC_MOVE)
        assertEquals(modified, target.lastModified())
    }

    @Test fun aReplacementWhileThePromotedRecordIsSavedIsNeverConfirmedLiveOrCold() {
        val f = fixture()
        val state = temp.newFolder("state")
        val device = engine(state)
        val hash = stoppedAfterExternalRename(device, f)
        val index = episodeIndex(device, hash)
        val review = device.status(hash)!!
        val reviewed = checked(f, index)
        var swapped = false
        device.promotionSaveFault = { swapForEqualBytes(f); swapped = true }
        val result = device.relinkFiles(hash, review.nativeReviewToken, review.savePath, mapOf(index to renamed), reviewed)
        device.promotionSaveFault = null
        assertTrue(swapped)
        assertTrue(reviewed != checked(f, index))
        println("CHUNKS_PROMOTION_SWAP: $result")
        assertTrue("$result", result is LocalFileRelink.Relinked && !result.verified)
        assertEquals(true, device.pendingReattachment(hash)?.unresolved)
        assertBothNamesHeld(device, f, hash, removable = true)
        // The durable promoted record keeps its prior: a cold reopen is still unresolved.
        device.close(); engines.remove(device)
        val again = engine(state)
        wait(20_000) { again.status(hash) != null }
        assertEquals(true, again.pendingReattachment(hash)?.unresolved)
        assertTrue(again.status(hash)!!.error!!.contains("no longer the file that was checked"))
        assertBothNamesHeld(again, f, hash, removable = true)
        assertEquals(LocalCommandOutcome.REFUSED, again.recheckStopped(hash, 5_000).outcome)
        // Explicit recovery restores the reviewed prior layout.
        val restored = again.restorePriorLayout(hash, again.status(hash)!!.nativeReviewToken)
        assertTrue("$restored", restored is LocalFileRelink.Relinked)
        assertEquals(declared, again.files(hash)!!.single { it.index == index }.path)
        assertEquals(null, again.pendingReattachment(hash))
    }

    @Test fun onlyTheOriginalConfirmedFileCanReturnAfterAColdReplacement() {
        val f = fixture()
        val state = temp.newFolder("state")
        val device = engine(state)
        val hash = stoppedAfterExternalRename(device, f)
        val index = episodeIndex(device, hash)
        val review = requireNotNull(device.status(hash))
        val result = device.relinkFiles(hash, review.nativeReviewToken, review.savePath, mapOf(index to renamed),
            checked(f, index))
        assertTrue("$result", result is LocalFileRelink.Relinked && result.verified)
        val current = requireNotNull(device.status(hash))
        val path = File(f.place, renamed)
        val held = File(f.place, "original")
        Files.move(path.toPath(), held.toPath())
        path.writeBytes(f.episode)
        assertEquals(LocalCommandOutcome.REFUSED, device.recheckRegistration(current).outcome)
        assertEquals(false, device.pendingReattachment(hash)?.canRestore)
        assertEquals(LocalCommandOutcome.REFUSED, device.resume(hash).outcome)
        device.close(); engines.remove(device)
        val cold = engine(state)
        val row = requireNotNull(cold.status(hash))
        assertEquals(LocalCommandOutcome.REFUSED, cold.recheckRegistration(row).outcome)
        assertTrue(path.delete())
        Files.createLink(path.toPath(), held.toPath())
        assertEquals(LocalCommandOutcome.REFUSED, cold.recheckRegistration(row).outcome)
        assertTrue(held.delete())
        assertEquals(LocalCommandOutcome.REFUSED, cold.recheckRegistration(current).outcome)
        assertEquals(LocalCommandOutcome.REFUSED, cold.recheckStopped(hash).outcome)
        assertEquals(LocalCommandOutcome.REFUSED, cold.resume(hash).outcome)
        path.writeBytes(ByteArray(f.episode.size))
        assertEquals(LocalCommandOutcome.UNCERTAIN, cold.recheckRegistration(row).outcome)
        assertEquals(LocalCommandOutcome.REFUSED, cold.resume(hash).outcome)
        path.writeBytes(f.episode)
        val check = cold.recheckRegistration(row)
        assertEquals(LocalCommandOutcome.VERIFIED, check.outcome)
        assertEquals(1_000_000, check.status?.progressPpm)
        assertEquals(null, cold.pendingReattachment(hash))
        assertEquals(LocalCommandOutcome.VERIFIED, cold.resume(hash).outcome)
        assertArrayEquals(f.episode, path.readBytes())
        assertArrayEquals(ByteArray(f.episode.size) { 0x5A }, File(f.place, declared).readBytes())
    }

    @Test fun aConfirmedLayoutStartsOnlyOnItsExactFilesLiveAndCold() {
        val f = fixture()
        val state = temp.newFolder("state")
        val device = engine(state)
        val hash = stoppedAfterExternalRename(device, f)
        val index = episodeIndex(device, hash)
        val review = device.status(hash)!!
        val result = device.relinkFiles(hash, review.nativeReviewToken, review.savePath, mapOf(index to renamed),
            checked(f, index))
        assertTrue("$result", result is LocalFileRelink.Relinked && result.verified)
        assertTrue(device.saveResumeDataFor(hash, 10_000))
        swapForEqualBytes(f)
        assertEquals(LocalCommandOutcome.REFUSED, device.resume(hash).outcome)
        assertTrue(device.status(hash)!!.error!!.contains("no longer the file that was checked"))
        device.close(); engines.remove(device)
        val again = engine(state)
        wait(20_000) { again.status(hash) != null }
        assertEquals(true, again.pendingReattachment(hash)?.unresolved)
        assertEquals(LocalCommandOutcome.REFUSED, again.resume(hash).outcome)
    }

    @Test fun thePriorNameIsReleasedOnlyAfterTheConfirmedRecordIsDurable() {
        val f = fixture()
        val state = temp.newFolder("state")
        val device = engine(state)
        val hash = stoppedAfterExternalRename(device, f)
        val index = episodeIndex(device, hash)
        val review = device.status(hash)!!
        // The first save (promoted, prior kept) lands; the second (confirmed) is held, then fails.
        val saves = java.util.concurrent.atomic.AtomicInteger()
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        device.promotionSaveFault = {
            if (saves.incrementAndGet() == 2) {
                entered.countDown(); release.await()
                throw java.io.IOException("confirmed save refused")
            }
        }
        val outcome = java.util.concurrent.atomic.AtomicReference<LocalFileRelink?>()
        val worker = Thread {
            outcome.set(device.relinkFiles(hash, review.nativeReviewToken, review.savePath, mapOf(index to renamed),
                checked(f, index)))
        }.apply { start() }
        assertTrue(entered.await(60, java.util.concurrent.TimeUnit.SECONDS))
        // The promoted record is durable and matched, but the confirmed one is not yet: the prior
        // name, Start and Remove all stay held.
        assertBothNamesHeld(device, f, hash)
        release.countDown()
        worker.join(60_000)
        device.promotionSaveFault = null
        val result = outcome.get()
        assertTrue("$result", result is LocalFileRelink.Relinked && !result.verified)
        assertTrue(device.status(hash)!!.error!!.contains("Saving the reattachment did not confirm"))
        assertBothNamesHeld(device, f, hash)
        // A reopen finds the durable promoted record, confirms its exact files and only then
        // releases the prior name.
        device.close(); engines.remove(device)
        val again = engine(state)
        wait(20_000) { again.status(hash) != null }
        assertEquals(null, again.pendingReattachment(hash))
        assertTrue(again.addStoppedChecked(competingFor(priorName), f.place) !is LocalAddResult.Refused)
        assertEquals(LocalCommandOutcome.VERIFIED, again.resume(hash).outcome)
    }

    /** Leaves a durable promoted record whose confirmed form was never saved by the live engine. */
    private fun promotedButNotConfirmed(device: LocalTorrentEngine, f: Fixture): String {
        val hash = stoppedAfterExternalRename(device, f)
        val index = episodeIndex(device, hash)
        val review = device.status(hash)!!
        val saves = java.util.concurrent.atomic.AtomicInteger()
        device.promotionSaveFault = {
            if (saves.incrementAndGet() == 2) throw java.io.IOException("confirmed save refused")
        }
        val result = device.relinkFiles(hash, review.nativeReviewToken, review.savePath, mapOf(index to renamed),
            checked(f, index))
        device.promotionSaveFault = null
        assertTrue("$result", result is LocalFileRelink.Relinked && !result.verified)
        return hash
    }

    /** A competing torrent for [name] whose info hash sorts before [than]. */
    private fun lowerHashCompetitor(name: String, than: String): ByteArray {
        for (fill in 1..200) {
            val other = File(temp.newFolder(), "Show").apply { mkdirs() }
            File(other, "Season 1").mkdirs()
            File(other, "Season 1/$name").writeBytes(ByteArray(10) { fill.toByte() })
            val bytes = TorrentBuilder().path(other).pieceSize(16 * 1024).flags(TorrentBuilder.V1_ONLY)
                .generate().entry().bencode()
            if (org.libtorrent4j.TorrentInfo.bdecode(bytes).infoHash().toHex() < than) return bytes
        }
        throw AssertionError("no lower-hash competitor")
    }

    // Owner cold->cold regression: the first reopen's confirmation must be durable before it
    // releases the prior name, so a copy of its store taken before any clean close is coherent.
    @Test fun aColdConfirmationIsDurableBeforeAnotherAddMayTakeThePriorName() {
        val f = fixture()
        val state = temp.newFolder("state")
        val device = engine(state)
        val hash = promotedButNotConfirmed(device, f)
        device.close(); engines.remove(device)
        val first = engine(state)
        wait(20_000) { first.status(hash) != null }
        assertEquals(null, first.pendingReattachment(hash))
        val competitor = first.addStoppedChecked(lowerHashCompetitor(priorName, hash), f.place)
        assertTrue("$competitor", competitor is LocalAddResult.AddedStopped)
        val other = (competitor as LocalAddResult.AddedStopped).status.infoHash
        // The actual app-private state, copied before a clean close could checkpoint anything.
        val copied = temp.newFolder("copied-state")
        state.copyRecursively(copied, overwrite = true)
        val second = engine(copied)
        wait(20_000) { second.status(hash) != null && second.status(other) != null }
        assertEquals(null, second.status(hash)!!.error)
        assertEquals(null, second.pendingReattachment(hash))
        assertEquals(LocalCommandOutcome.VERIFIED, second.resume(hash).outcome)
    }

    @Test fun aColdConfirmationThatCannotBeSavedKeepsBothNamesAndStartRefused() {
        val f = fixture()
        val state = temp.newFolder("state")
        val device = engine(state)
        val hash = promotedButNotConfirmed(device, f)
        device.close(); engines.remove(device)
        val refusing = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0",
            allowMultipleConnectionsPerIp = true, enableDht = false, enableLsd = false, enablePortMapping = false,
            stateDirectory = state)).also { engines += it }
        refusing.promotionSaveFault = { throw java.io.IOException("cold confirmation refused") }
        refusing.start()
        wait(20_000) { refusing.status(hash) != null }
        refusing.promotionSaveFault = null
        assertBothNamesHeld(refusing, f, hash, removable = true)
        // The durable record is still the promoted one, so a later reopen confirms it normally.
        refusing.close(); engines.remove(refusing)
        val again = engine(state)
        wait(20_000) { again.status(hash) != null }
        assertTrue(again.addStoppedChecked(competingFor(priorName), f.place) !is LocalAddResult.Refused)
        assertEquals(LocalCommandOutcome.VERIFIED, again.resume(hash).outcome)
    }

    @Test fun aReplacementDuringTheColdConfirmationSaveStaysUnresolvedAndKeepsBothNames() {
        val f = fixture()
        val state = temp.newFolder("state")
        val device = engine(state)
        val hash = promotedButNotConfirmed(device, f)
        device.close(); engines.remove(device)
        val reopening = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0",
            allowMultipleConnectionsPerIp = true, enableDht = false, enableLsd = false, enablePortMapping = false,
            stateDirectory = state)).also { engines += it }
        // Same bytes and mtime, different inode, swapped just before the confirmed record is written.
        reopening.promotionSaveFault = { swapForEqualBytes(f) }
        reopening.start()
        wait(20_000) { reopening.status(hash) != null }
        reopening.promotionSaveFault = null
        assertTrue(reopening.status(hash)!!.error!!.contains("no longer the file that was checked"))
        assertBothNamesHeld(reopening, f, hash, removable = true)
    }

    @Test fun aReplacementBetweenAdmissionAndCheckIsNeverPromoted() {
        val f = fixture()
        val state = temp.newFolder("state")
        val device = engine(state)
        val hash = stoppedAfterExternalRename(device, f, renamedBytes = ByteArray(f.episode.size) { 0x33 })
        val index = episodeIndex(device, hash)
        val review = device.status(hash)!!
        val result = device.relinkFiles(hash, review.nativeReviewToken, review.savePath, mapOf(index to renamed),
            checked(f, index))
        assertTrue("$result", result is LocalFileRelink.Relinked && !result.verified)
        wait(60_000) { device.status(hash)?.state != LocalTransferState.CHECKING }
        assertEquals(false, device.pendingReattachment(hash)?.unresolved)
        // Equal bytes, different file: the check passes on content, the identity does not.
        val staged = File(f.place, "Show/Season 1/.staged").apply { writeBytes(f.episode) }
        Files.move(staged.toPath(), File(f.place, renamed).toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        // A replaced file is never durably marked verified: no promotion save is even attempted.
        var promotionSaved = false
        device.promotionSaveFault = { promotionSaved = true }
        device.recheckStopped(hash, 60_000)
        device.promotionSaveFault = null
        assertFalse(promotionSaved)
        assertEquals(true, device.pendingReattachment(hash)?.unresolved)
        assertEquals(LocalCommandOutcome.REFUSED, device.resume(hash).outcome)
        device.close(); engines.remove(device)
        val again = engine(state)
        wait(20_000) { again.status(hash) != null }
        assertEquals(true, again.pendingReattachment(hash)?.unresolved)
        assertEquals(LocalCommandOutcome.REFUSED, again.resume(hash).outcome)
    }
}
