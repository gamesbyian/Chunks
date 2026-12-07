package io.github.gamesbyian.chunks.engine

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
 * TRANSFER-FILE-RECOVERY, Local whole-folder case, against real libtorrent: a seeding job's
 * folder is moved outside Chunks; the read-only finder locates it, the approved rebind changes
 * only the save folder (no file moved, created or deleted), the stopped recheck verifies every
 * piece from the moved bytes, the new folder survives an engine restart and the job seeds again.
 */
class LocalMovedFolderRebindEngineTest {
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

    private class Fixture(val places: File, val original: File, val torrent: ByteArray, val episode: ByteArray, val extra: ByteArray)

    private fun fixture(): Fixture {
        val places = temp.newFolder("Chunks Downloads")
        val original = File(places, "Primary").apply { mkdirs() }
        val show = File(original, "Show").apply { mkdirs() }
        val episode = ByteArray(200 * 1024 + 123).also { Random(11).nextBytes(it) }
        val extra = ByteArray(90 * 1024).also { Random(12).nextBytes(it) }
        File(show, "Season 1").mkdirs()
        File(show, "Season 1/Show.S01E01.mkv").writeBytes(episode)
        File(show, "notes.txt").writeBytes(extra)
        val torrent = TorrentBuilder().path(show).pieceSize(16 * 1024).flags(TorrentBuilder.V1_ONLY)
            .generate().entry().bencode()
        return Fixture(places, original, torrent, episode, extra)
    }

    private fun competingTorrent(): ByteArray {
        val show = temp.newFolder("torrent source", "Show")
        File(show, "notes.txt").writeBytes(ByteArray(8 * 1024) { 7 })
        File(show, "other.txt").writeBytes(byteArrayOf(1))
        return TorrentBuilder().path(show).pieceSize(16 * 1024).flags(TorrentBuilder.V1_ONLY)
            .generate().entry().bencode()
    }

    @Test fun aMovedFolderIsFoundReboundWithoutTouchingFilesVerifiedAndSeedsAfterRestart() {
        val f = fixture()
        val state = temp.newFolder("state")
        val device = engine(state)
        val hash = (device.addStoppedChecked(f.torrent, f.original) as LocalAddResult.AddedStopped).status.infoHash
        assertEquals(LocalCommandOutcome.VERIFIED, device.resume(hash).outcome)
        wait(30_000) { device.status(hash)?.state == LocalTransferState.SEEDING }
        assertEquals(LocalCommandOutcome.VERIFIED, device.pause(hash).outcome)

        // Nothing moved yet: the finder refuses to call this a moved folder.
        assertTrue(device.findMovedFolder(hash, listOf(f.places)) is LocalMovedFolderFinder.Result.NotMoved)

        // The person reorganizes outside Chunks.
        val archive = File(f.places, "Archive/TV").also { assertTrue(it.parentFile!!.mkdirs()) }
        assertTrue(f.original.renameTo(archive))
        val before = snapshot(f.places)

        val found = device.findMovedFolder(hash, listOf(f.places)) as LocalMovedFolderFinder.Result.Found
        val candidate = found.candidates.single()
        assertEquals(archive.canonicalFile, candidate.saveFolder.canonicalFile)
        assertEquals(2, candidate.complete)
        assertEquals("the scan is read-only", before, snapshot(f.places))

        val rebound = device.rebindMovedFolder(hash, candidate) as LocalMovedFolderRebind.Rebound
        assertTrue(rebound.persisted)
        assertTrue(rebound.untouched)
        assertEquals("no file was moved, created or deleted", before, snapshot(f.places))
        assertFalse("the old folder was not recreated", File(f.original, "Show").exists())
        assertEquals(archive.canonicalPath, File(device.status(hash)!!.savePath).canonicalPath)
        assertTrue(device.status(hash)!!.stopped)

        val checked = device.recheckStopped(hash, 60_000)
        assertEquals(LocalCommandOutcome.VERIFIED, checked.outcome)
        assertEquals("every piece verified from the moved bytes", 1_000_000, checked.status!!.progressPpm)
        assertTrue(checked.status!!.stopped)
        assertEquals(before, snapshot(f.places))

        val competing = competingTorrent()
        assertTrue(device.addStoppedChecked(competing, archive) is LocalAddResult.Refused)
        assertTrue(f.original.mkdir())
        assertTrue(device.addStoppedChecked(competing, f.original) is LocalAddResult.AddedStopped)
        assertEquals(LocalCommandOutcome.VERIFIED, device.resume(hash).outcome)
        wait(30_000) { device.status(hash)?.state == LocalTransferState.SEEDING }

        // The new folder survives an engine restart, and the job seeds from it.
        device.close(); engines.remove(device)
        val again = engine(state)
        wait(20_000) { again.status(hash) != null }
        assertEquals(archive.canonicalPath, File(again.status(hash)!!.savePath).canonicalPath)
        again.resume(hash)
        wait(60_000) { again.status(hash)?.state == LocalTransferState.SEEDING }
        assertArrayEquals(f.episode, File(archive, "Show/Season 1/Show.S01E01.mkv").readBytes())
        assertArrayEquals(f.extra, File(archive, "Show/notes.txt").readBytes())
        assertFalse(File(f.original, "Show").exists())
        println("CHUNKS_MOVED_FOLDER_REBIND: hash=$hash files=2 verified_ppm=${checked.status!!.progressPpm} restart=seeding")
    }

    @Test fun anAlreadyReservedDestinationRefusesTheRebind() {
        val f = fixture()
        val device = engine()
        val hash = (device.addStoppedChecked(f.torrent, f.original) as LocalAddResult.AddedStopped).status.infoHash
        val moved = File(f.places, "Moved").apply { mkdirs() }
        assertTrue(File(f.original, "Show").renameTo(File(moved, "Show")))
        val candidate = (device.findMovedFolder(hash, listOf(f.places)) as LocalMovedFolderFinder.Result.Found).candidates.single()
        val before = snapshot(f.places)
        assertTrue(device.addStoppedChecked(competingTorrent(), moved) is LocalAddResult.AddedStopped)
        assertEquals(LocalMovedFolderRebind.Refused("Payload shared by another transfer"),
            device.rebindMovedFolder(hash, candidate))
        assertEquals(f.original.canonicalPath, File(device.status(hash)!!.savePath).canonicalPath)
        assertEquals(before, snapshot(f.places))
    }

    @Test fun anUnconfirmedRebindRetainsBothClaimsAndRefusesFurtherNativeWriters() {
        val f = fixture()
        val device = engine()
        val hash = (device.addStoppedChecked(f.torrent, f.original) as LocalAddResult.AddedStopped).status.infoHash
        val moved = File(f.places, "Moved").apply { mkdirs() }
        assertTrue(File(f.original, "Show").renameTo(File(moved, "Show")))
        val candidate = (device.findMovedFolder(hash, listOf(f.places)) as LocalMovedFolderFinder.Result.Found).candidates.single()
        val before = snapshot(f.places)

        assertTrue(device.rebindMovedFolder(hash, candidate, readbackTimeoutMs = 0) is LocalMovedFolderRebind.Uncertain)
        wait(5_000) { device.status(hash)?.savePath == moved.canonicalPath }
        assertEquals(LocalCommandOutcome.REFUSED, device.resume(hash).outcome)
        assertEquals(LocalCommandOutcome.REFUSED, device.recheckStopped(hash).outcome)
        assertTrue(device.rebindMovedFolder(hash, candidate) is LocalMovedFolderRebind.Refused)
        val review = device.status(hash)!!
        assertEquals(LocalDeleteDataDispatch.REFUSED, device.removeWithDataIfMatching(
            hash, review.name, review.savePath, review.nativeReviewToken!!).dispatch)
        val competing = competingTorrent()
        for (place in listOf(f.original, moved)) {
            val refused = device.addStoppedChecked(competing, place) as LocalAddResult.Refused
            assertTrue(refused.reason, refused.reason.contains("reserves"))
        }
        assertEquals(before, snapshot(f.places))
    }

    @Test fun anUnreservedStoppedJobHoldsBothClaimsBeforePostingARebind() {
        val f = fixture()
        val device = engine()
        val hash = (device.addStopped(f.torrent, f.original) as LocalAddResult.AddedStopped).status.infoHash
        val moved = File(f.places, "Moved").apply { mkdirs() }
        assertTrue(File(f.original, "Show").renameTo(File(moved, "Show")))
        val candidate = (device.findMovedFolder(hash, listOf(f.places)) as LocalMovedFolderFinder.Result.Found)
            .candidates.single()
        val before = snapshot(f.places)

        assertTrue(device.rebindMovedFolder(hash, candidate, readbackTimeoutMs = 0) is LocalMovedFolderRebind.Uncertain)
        wait(5_000) { device.status(hash)?.savePath == moved.canonicalPath }
        val competing = competingTorrent()
        for (place in listOf(f.original, moved)) {
            val refused = device.addStoppedChecked(competing, place) as LocalAddResult.Refused
            assertTrue(refused.reason, refused.reason.contains("reserves"))
        }
        assertEquals(before, snapshot(f.places))
    }

    @Test fun aFileThatChangedAfterTheScanRefusesTheRebind() {
        val f = fixture()
        val device = engine()
        val hash = (device.addStopped(f.torrent, f.original) as LocalAddResult.AddedStopped).status.infoHash
        val archive = File(f.places, "Elsewhere").apply { mkdirs() }
        assertTrue(File(f.original, "Show").renameTo(File(archive, "Show")))
        val candidate = (device.findMovedFolder(hash, listOf(f.places)) as LocalMovedFolderFinder.Result.Found).candidates.single()
        File(archive, "Show/notes.txt").writeBytes(ByteArray(10))
        val result = device.rebindMovedFolder(hash, candidate)
        assertTrue(result.toString(), result is LocalMovedFolderRebind.Refused)
        assertEquals(f.original.canonicalPath, File(device.status(hash)!!.savePath).canonicalPath)
    }

    @Test fun aSameHashReplacementAtTheSamePlaceCannotUseAnEarlierFolderReview() {
        val f = fixture()
        val device = engine()
        val first = (device.addStoppedChecked(f.torrent, f.original) as LocalAddResult.AddedStopped).status
        val moved = File(f.places, "Moved").apply { mkdirs() }
        assertTrue(File(f.original, "Show").renameTo(File(moved, "Show")))
        val candidate = (device.findMovedFolder(first.infoHash, listOf(f.places)) as LocalMovedFolderFinder.Result.Found)
            .candidates.single()
        val before = snapshot(f.places)
        assertTrue(device.removeKeepingData(first.infoHash))
        val replacement = (device.addStoppedChecked(f.torrent, f.original) as LocalAddResult.AddedStopped).status
        assertEquals(first.infoHash, replacement.infoHash)
        assertTrue(first.nativeReviewToken != replacement.nativeReviewToken)

        val result = device.rebindMovedFolder(first.infoHash, candidate)
        assertTrue(result.toString(), result is LocalMovedFolderRebind.Refused)
        assertEquals(replacement.savePath, device.status(first.infoHash)!!.savePath)
        assertEquals(before, snapshot(f.places))
    }

    @Test fun aFolderReviewCannotFollowTheSameRegistrationToAnotherPlace() {
        val f = fixture()
        val device = engine()
        val hash = (device.addStoppedChecked(f.torrent, f.original) as LocalAddResult.AddedStopped).status.infoHash
        val moved = File(f.places, "Moved").apply { mkdirs() }
        val alternate = File(f.places, "Alternate").apply { mkdirs() }
        assertTrue(File(f.original, "Show").renameTo(File(moved, "Show")))
        assertTrue(File(moved, "Show").copyRecursively(File(alternate, "Show")))
        val reviewed = (device.findMovedFolder(hash, listOf(f.places)) as LocalMovedFolderFinder.Result.Found).candidates
        val first = reviewed.single { it.saveFolder == moved }
        val stale = reviewed.single { it.saveFolder == alternate }
        assertTrue(device.rebindMovedFolder(hash, first) is LocalMovedFolderRebind.Rebound)
        val atFirst = device.status(hash)!!
        assertTrue(File(moved, "Show").renameTo(File(temp.newFolder("other"), "Show")))
        val before = snapshot(f.places)

        val result = device.rebindMovedFolder(hash, stale)
        assertTrue(result.toString(), result is LocalMovedFolderRebind.Refused)
        assertEquals(atFirst.savePath, device.status(hash)!!.savePath)
        assertEquals(atFirst.nativeReviewToken, device.status(hash)!!.nativeReviewToken)
        assertEquals(before, snapshot(f.places))
    }

    @Test fun aRunningJobCannotBeRebound() {
        val f = fixture()
        val device = engine()
        val hash = (device.addStopped(f.torrent, f.original) as LocalAddResult.AddedStopped).status.infoHash
        device.resume(hash)
        wait(30_000) { device.status(hash)?.stopped == false }
        val archive = File(f.places, "Moved").apply { mkdirs() }
        val candidate = LocalMovedFolderFinder.Candidate(archive, 1, 1, 2, emptyList())
        assertTrue(device.rebindMovedFolder(hash, candidate) is LocalMovedFolderRebind.Refused)
        assertEquals(null, device.findMovedFolder(hash, listOf(f.places)))
    }

    @Test fun theRecheckReadsTheMovedBytesSoACorruptedCopyIsNotCountedAsVerified() {
        val f = fixture()
        val device = engine()
        val hash = (device.addStoppedChecked(f.torrent, f.original) as LocalAddResult.AddedStopped).status.infoHash
        val moved = File(f.places, "Moved").apply { mkdirs() }
        assertTrue(File(f.original, "Show").renameTo(File(moved, "Show")))
        // Same size, different bytes: names and sizes match, content does not.
        File(moved, "Show/notes.txt").writeBytes(ByteArray(f.extra.size).also { Random(99).nextBytes(it) })
        val candidate = (device.findMovedFolder(hash, listOf(f.places)) as LocalMovedFolderFinder.Result.Found).candidates.single()
        assertEquals(2, candidate.complete)
        assertTrue(device.rebindMovedFolder(hash, candidate) is LocalMovedFolderRebind.Rebound)
        val checked = device.recheckStopped(hash, 60_000)
        assertEquals(LocalCommandOutcome.VERIFIED, checked.outcome)
        assertTrue("a size match never certifies content: ${checked.status!!.progressPpm}",
            checked.status!!.progressPpm in 1 until 1_000_000)
    }
}
