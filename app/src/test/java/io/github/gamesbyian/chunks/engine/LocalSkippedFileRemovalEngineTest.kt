package io.github.gamesbyian.chunks.engine

import io.github.gamesbyian.chunks.LocalArchiveCleanupIntents
import io.github.gamesbyian.chunks.LocalArchiveSourceCleanup
import java.io.File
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
 * STORAGE-AND-EXTRACTION O054 engine primitive against real libtorrent: a stopped job deletes
 * only exact files it skips. Wanted, changed, running and otherwise claimed files are kept, and
 * after deletion the job keeps its other files, seeds them and never recreates the deleted ones.
 */
class LocalSkippedFileRemovalEngineTest {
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

    private class Fixture(val root: File, val torrent: ByteArray, val video: ByteArray)

    private fun fixture(): Fixture {
        val root = temp.newFolder("Chunks Downloads")
        val release = File(root, "Release").apply { mkdirs() }
        File(release, "release.part1.rar").writeBytes(Random(1).nextBytes(64 * 1024 + 17))
        File(release, "release.part2.rar").writeBytes(Random(2).nextBytes(40 * 1024 + 5))
        val video = Random(3).nextBytes(120 * 1024 + 9)
        File(release, "release.sample.mkv").writeBytes(video)
        val torrent = TorrentBuilder().path(release).pieceSize(16 * 1024).flags(TorrentBuilder.V1_ONLY)
            .generate().entry().bencode()
        return Fixture(root, torrent, video)
    }

    private fun stoppedSeed(device: LocalTorrentEngine, f: Fixture): String {
        val hash = (device.addStoppedChecked(f.torrent, f.root) as LocalAddResult.AddedStopped).status.infoHash
        assertEquals(LocalCommandOutcome.VERIFIED, device.resume(hash).outcome)
        wait(30_000) { device.status(hash)?.state == LocalTransferState.SEEDING }
        assertEquals(LocalCommandOutcome.VERIFIED, device.pause(hash).outcome)
        return hash
    }

    private fun identities(f: Fixture, review: LocalStoppedFilePriorityReview) = review.files
        .filter { it.path.endsWith(".rar") }
        .associate { it.index to requireNotNull(LocalExclusiveRename.observe(File(f.root, it.path).toPath())).identity }

    private fun skipArchive(device: LocalTorrentEngine, hash: String): LocalStoppedFilePriorityReview {
        // A pause settles asynchronously before the stopped priority review is offered.
        wait(10_000) { device.readStoppedFilePriorities(hash) != null }
        val review = requireNotNull(device.readStoppedFilePriorities(hash))
        val desired = review.files.associate { it.index to if (it.path.endsWith(".rar")) 0 else it.priority }
        assertEquals(LocalFileBatchOutcome.VERIFIED, device.applyStoppedFilePriorities(review, desired))
        return review
    }

    @Test fun onlyExactSkippedFilesOfAStoppedJobAreDeletedAndTheRestIsKeptAfterRestart() {
        val f = fixture()
        val state = temp.newFolder("state")
        val device = engine(state)
        val hash = stoppedSeed(device, f)
        val wanted = requireNotNull(device.readStoppedFilePriorities(hash))
        val volumes = identities(f, wanted)

        // Wanted files are never deleted.
        val stillWanted = device.removeSkippedStoppedFiles(hash, wanted.registration, wanted.place, volumes)
        assertTrue("$stillWanted", stillWanted is LocalOriginalRemoval.Refused)
        assertTrue(File(f.root, "Release/release.part1.rar").exists())

        val skipped = skipArchive(device, hash)
        // A later volume changed since review must keep even the earlier unchanged volume.
        val part1 = File(f.root, "Release/release.part1.rar")
        val changed = volumes.mapValues { (index, identity) ->
            if (skipped.files.single { it.index == index }.path.endsWith("part2.rar"))
                identity.copy(modified = identity.modified - 60_000) else identity
        }
        val refused = device.removeSkippedStoppedFiles(hash, skipped.registration, skipped.place, changed)
        assertTrue("$refused", refused is LocalOriginalRemoval.Refused)
        assertTrue(part1.exists())
        // A stale registration or another Place changes nothing.
        assertTrue(device.removeSkippedStoppedFiles(hash, "stale", skipped.place, volumes) is LocalOriginalRemoval.Refused)
        assertTrue(device.removeSkippedStoppedFiles(hash, skipped.registration, temp.root.path, volumes) is LocalOriginalRemoval.Refused)

        val done = device.removeSkippedStoppedFiles(hash, skipped.registration, skipped.place, volumes)
        assertTrue("$done", done is LocalOriginalRemoval.Removed)
        assertEquals(2, (done as LocalOriginalRemoval.Removed).files)
        assertEquals(64L * 1024 + 17 + 40 * 1024 + 5, done.bytes)
        assertFalse(part1.exists())
        assertFalse(File(f.root, "Release/release.part2.rar").exists())
        assertArrayEquals(f.video, File(f.root, "Release/release.sample.mkv").readBytes())
        assertTrue(device.status(hash)!!.stopped)

        // Started again: the shared boundary piece lost the deleted volume's bytes, so the job asks
        // for it again instead of claiming to seed; the deleted volumes are never recreated.
        assertEquals(LocalCommandOutcome.VERIFIED, device.resume(hash).outcome)
        wait(30_000) { device.status(hash)?.let { it.state == LocalTransferState.DOWNLOADING && it.error == null } == true }
        assertTrue(device.status(hash)!!.progressPpm < 1_000_000)
        assertEquals(LocalCommandOutcome.VERIFIED, device.pause(hash).outcome)
        device.close(); engines.remove(device)
        val again = engine(state)
        wait(20_000) { again.status(hash) != null }
        assertEquals(LocalCommandOutcome.VERIFIED, again.resume(hash).outcome)
        Thread.sleep(1_000)
        assertFalse("a skipped, deleted volume is never recreated", part1.exists())
        assertFalse(File(f.root, "Release/release.part2.rar").exists())
        assertEquals(listOf(0, 0), again.readFilePriorities(hash, 16)!!.filter { it.path.endsWith(".rar") }.map { it.priority })
        assertArrayEquals(f.video, File(f.root, "Release/release.sample.mkv").readBytes())
        println("CHUNKS_ARCHIVE_SOURCE_CLEANUP_ENGINE: hash=$hash deleted=2 kept=sample restart=${again.status(hash)?.state} ppm=${again.status(hash)?.progressPpm}")
    }

    @Test fun liveSkipCannotDeleteAgainstAnOlderWantedCheckpointOrAConflictingPendingRecord() {
        val f = fixture()
        val state = temp.newFolder("state")
        val device = engine(state)
        val key = stoppedSeed(device, f)
        assertTrue(device.saveResumeDataFor(key))
        val store = LocalTorrentEngine::class.java.getDeclaredField("checkpoints").apply {
            isAccessible = true
        }.get(device).let { requireNotNull((it as LocalResumeCheckpoints).store) }
        val wanted = requireNotNull(store.current(key))
        val skipped = skipArchive(device, key)
        val volumes = identities(f, skipped)
        val saved = requireNotNull(store.current(key))
        fun refuse() {
            assertTrue(device.removeSkippedStoppedFiles(key, skipped.registration, skipped.place, volumes)
                is LocalOriginalRemoval.Refused)
            assertEquals(volumes, identities(f, skipped))
            assertArrayEquals(f.video, File(f.root, "Release/release.sample.mkv").readBytes())
        }
        store.save(key, wanted)
        refuse()
        store.save(key, saved)
        val pending = LocalPendingMagnets(File(state, "pending-magnets"))
        assertTrue(pending.record(key, "magnet:?xt=urn:btih:$key&so=0", f.root))
        refuse()
        assertTrue(pending.present(key))
    }

    @Test fun aRunningJobKeepsTheFilesAndSkippedFilesStayClaimed() {
        val f = fixture()
        // Skipping files needs the saved snapshot, as in production.
        val device = engine(temp.newFolder("state"))
        val hash = stoppedSeed(device, f)
        val skipped = skipArchive(device, hash)
        val volumes = identities(f, skipped)

        assertEquals(LocalCommandOutcome.VERIFIED, device.resume(hash).outcome)
        val running = device.removeSkippedStoppedFiles(hash, skipped.registration, skipped.place, volumes)
        assertTrue("$running", running is LocalOriginalRemoval.Refused)
        assertEquals(LocalCommandOutcome.VERIFIED, device.pause(hash).outcome)

        // Skipped files stay claimed by this job: another job cannot be registered on them.
        val source = temp.newFolder("other source", "Release")
        File(f.root, "Release/release.part1.rar").copyTo(File(source, "release.part1.rar"))
        File(source, "other.txt").writeBytes(byteArrayOf(4))
        val competing = TorrentBuilder().path(source).pieceSize(16 * 1024).flags(TorrentBuilder.V1_ONLY)
            .generate().entry().bencode()
        val competingAdd = device.addStoppedChecked(competing, f.root)
        assertFalse("$competingAdd", competingAdd is LocalAddResult.AddedStopped)
        assertTrue(File(f.root, "Release/release.part1.rar").exists())
        assertTrue(File(f.root, "Release/release.part2.rar").exists())
    }

    /** Stopping after the skip, with one volume already gone, leaves exactly the rest to finish after a restart. */
    @Test fun anInterruptedArchiveDeletionIsFinishedAfterRestartFromUnchangedVolumesOnly() {
        val f = fixture()
        val state = temp.newFolder("state")
        val intents = temp.root.toPath().resolve("intents")
        val device = engine(state)
        val hash = stoppedSeed(device, f)
        wait(10_000) { device.readStoppedFilePriorities(hash) != null }
        val review = requireNotNull(device.readStoppedFilePriorities(hash))
        fun sha(bytes: ByteArray) = java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }
        val operation = "a".repeat(32)
        val record = LocalArchiveCleanupIntents.Record(LocalArchiveCleanupIntents.newId(),
            io.github.gamesbyian.chunks.model.TorrentIdentity(hash, null), review.place, operation,
            review.files.filter { it.path.endsWith(".rar") }.map {
                LocalArchiveCleanupIntents.Volume(it.index, it.path, it.sizeBytes, sha(File(f.root, it.path).readBytes()))
            })
        assertTrue(LocalArchiveCleanupIntents.write(intents, record))
        assertTrue("wanted volumes are not an unfinished deletion",
            LocalArchiveCleanupIntents.interrupted(intents, device, hash).isEmpty())
        skipArchive(device, hash)
        val part1 = File(f.root, "Release/release.part1.rar")
        val part2 = File(f.root, "Release/release.part2.rar")
        assertTrue(part1.delete())
        device.close(); engines.remove(device)

        val again = engine(state)
        wait(20_000) { LocalArchiveCleanupIntents.interrupted(intents, again, hash).isNotEmpty() }
        val origin = LocalArchiveCleanupIntents.interrupted(intents, again, hash).single()
        assertEquals(record, origin.record)
        fun check(outputs: (String) -> Pair<String, Long>) = LocalArchiveSourceCleanup.checkInterrupted(
            intents, again, origin, { false }, outputs)
        val eligible = check { assertEquals(operation, it); "video.mkv" to 9L } as LocalArchiveSourceCleanup.Check.Eligible
        assertEquals(listOf("Release/release.part2.rar"), eligible.volumes.map { it.path })

        assertTrue(check {
            part1.writeBytes(ByteArray(1))
            "video.mkv" to 9L
        } is LocalArchiveSourceCleanup.Check.NotEligible)
        assertTrue(part1.delete())
        LocalArchiveCleanupIntents.settle(intents, record.id)
        assertTrue(check { error("A missing intent must be refused before reading output") } is LocalArchiveSourceCleanup.Check.NotEligible)
        assertTrue(LocalArchiveCleanupIntents.write(intents, record))

        // The same size with other bytes is not the file that was extracted.
        val original = part2.readBytes()
        part2.writeBytes(ByteArray(original.size))
        assertTrue(check { "video.mkv" to 9L } is LocalArchiveSourceCleanup.Check.NotEligible)
        assertTrue("changed since the check", LocalArchiveSourceCleanup.deleteSkipped(again, eligible, intents, record.id)
            is LocalArchiveSourceCleanup.Removal.Refused)
        assertTrue(part2.exists())
        part2.writeBytes(original)

        val fresh = check { "video.mkv" to 9L } as LocalArchiveSourceCleanup.Check.Eligible
        assertEquals(LocalArchiveSourceCleanup.Removal.Removed(1, original.size.toLong()),
            LocalArchiveSourceCleanup.deleteSkipped(again, fresh, intents, record.id))
        assertFalse(part2.exists())
        assertArrayEquals(f.video, File(f.root, "Release/release.sample.mkv").readBytes())
        assertTrue(LocalArchiveCleanupIntents.interrupted(intents, again, hash).isEmpty())
        assertEquals(null, LocalArchiveCleanupIntents.read(intents, record.id))
    }
}
