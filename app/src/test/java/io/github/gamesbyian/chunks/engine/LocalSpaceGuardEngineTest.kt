package io.github.gamesbyian.chunks.engine

import io.github.gamesbyian.chunks.LocalSpaceGuard
import io.github.gamesbyian.chunks.LocalSpaceGuardJournal
import io.github.gamesbyian.chunks.LocalSpaceGuardPolicy
import io.github.gamesbyian.chunks.LocalSpaceGuardPolicy.Mark
import io.github.gamesbyian.chunks.LocalSpaceGuardStore
import io.github.gamesbyian.chunks.LocalStorageLimits
import io.github.gamesbyian.chunks.pauseJournalKey
import java.io.File
import java.net.InetSocketAddress
import kotlin.random.Random
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.libtorrent4j.TorrentBuilder

/**
 * The low-storage hold against real libtorrent on loopback: a downloading transfer is paused
 * once, a completed transfer on the same engine keeps seeding real bytes to a peer, the
 * person's own Resume is respected, and nothing is ever resumed by the guard.
 */
class LocalSpaceGuardEngineTest {
    @get:Rule val temp = TemporaryFolder()
    private val engines = NativeEngineFixtures()

    @Before fun native() = DesktopLibtorrent.ensureLoaded()
    @After fun stop() = engines.close()

    private fun engine() = engines.start(LocalEngineConfig(listenInterfaces = "127.0.0.1:0",
        allowMultipleConnectionsPerIp = true, rateLimitLocalPeers = true))

    private fun wait(timeoutMs: Long, condition: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) { if (condition()) return; Thread.sleep(100) }
        throw AssertionError("Timed out")
    }

    private class MemoryJournal(var settings: LocalSpaceGuardPolicy.Settings) : LocalSpaceGuardJournal {
        var marks: Map<String, Mark> = emptyMap()
        var failWrites = false
        val writes = ArrayList<Map<String, Mark>>()
        override fun read() = LocalSpaceGuardStore.State(settings, marks, null)
        override fun writeMarks(marks: Map<String, Mark>, freeBytes: Long?): Boolean {
            if (failWrites) return false
            this.marks = marks; writes += marks; return true
        }
    }

    private fun torrentOf(dir: File, name: String, bytes: Int, seed: Int): ByteArray {
        val root = File(dir, name).apply { mkdirs() }
        File(root, "$name.bin").writeBytes(ByteArray(bytes).also { Random(seed).nextBytes(it) })
        return TorrentBuilder().path(root).pieceSize(16 * 1024).flags(TorrentBuilder.V1_ONLY).generate().entry().bencode()
    }

    @Test fun spaceFinderReadsOnlyTheBoundedBackingPathsFromTheNativeRoster() {
        val place = temp.newFolder("space")
        val device = engine()
        val first = device.addStopped(torrentOf(place, "first", 32_768, 11), place) as LocalAddResult.AddedStopped
        val second = device.addStopped(torrentOf(place, "second", 32_768, 12), place) as LocalAddResult.AddedStopped
        val limited = requireNotNull(device.completeStoragePaths(1) { true })
        assertEquals(listOf(first.status.infoHash, second.status.infoHash), limited.map { it.status.infoHash })
        assertEquals(listOf("first/first.bin"), limited.first().paths)
        assertTrue(limited.first().complete)
        assertTrue(limited.last().paths.isEmpty())
        assertFalse(limited.last().complete)
        assertTrue(limited.all { it.status.trackers == null })
        val full = requireNotNull(device.completeStoragePaths(2) { true })
        assertTrue(full.all { it.complete })
        assertEquals(listOf("first/first.bin", "second/second.bin"), full.flatMap { it.paths })
        assertEquals(null, device.completeStoragePaths(2) { false })
    }

    @Test fun holdsTheDownloadOnceKeepsSeedingAndRespectsTheUsersResume() {
        val seedDir = temp.newFolder("seed")
        val completeTorrent = torrentOf(seedDir, "complete", 1024 * 1024, 11)
        val wantedTorrent = torrentOf(temp.newFolder("elsewhere"), "wanted", 1024 * 1024, 12)

        val device = engine()
        device.setRateLimits(LocalRateLimits(uploadBytesPerSecond = 64 * 1024))
        val complete = (device.addStopped(completeTorrent, seedDir) as LocalAddResult.AddedStopped).status.infoHash
        device.resume(complete)
        wait(30_000) { device.status(complete)?.state == LocalTransferState.SEEDING }
        // A download with no peers: running, incomplete, writing nothing yet.
        val downloading = (device.addStopped(wantedTorrent, temp.newFolder("downloads")) as LocalAddResult.AddedStopped).status.infoHash
        device.resume(downloading)
        wait(30_000) { device.status(downloading)?.state == LocalTransferState.DOWNLOADING }

        val pauses = ArrayList<String>()
        var free = 10L * LocalSpaceGuardPolicy.GIB
        val journal = MemoryJournal(LocalSpaceGuardPolicy.Settings(enabled = true, floorBytes = 2 * LocalSpaceGuardPolicy.GIB))
        val port = LocalSpaceGuard.Port { reviewed ->
            pauses += reviewed.infoHash
            device.pauseIfMatching(reviewed) { LocalSpaceGuard.mayPause(journal, it) { free } }.outcome
        }

        // Plenty of space: nothing happens.
        assertEquals(0, LocalSpaceGuard.tick(journal, port, device.list()) { free }.newlyHeld)
        assertTrue(pauses.isEmpty())

        // Below the floor: only the incomplete download is paused, and the mark was durable first.
        free = 512L * 1024 * 1024
        assertEquals(1, LocalSpaceGuard.tick(journal, port, device.list()) { free }.newlyHeld)
        assertEquals(listOf(downloading), pauses)
        assertEquals(mapOf(downloading to Mark.ATTEMPT), journal.writes.first { it.isNotEmpty() })
        assertEquals(Mark.HELD, journal.marks[downloading])
        assertTrue(device.status(downloading)!!.stopped)
        assertFalse("completed transfer keeps sharing", device.status(complete)!!.stopped)

        // The completed transfer still uploads real verified bytes to a peer while space is low.
        val peer = engine()
        peer.addStopped(completeTorrent, temp.newFolder("peer"), listOf(InetSocketAddress("127.0.0.1", device.listenPort())))
        peer.resume(complete)
        wait(60_000) { (peer.status(complete)?.doneBytes ?: 0) >= 64 * 1024 }
        assertEquals("ticks while low never pause the seeding transfer or re-pause",
            0, LocalSpaceGuard.tick(journal, port, device.list()) { free }.newlyHeld)
        assertEquals(1, pauses.size)

        // The guard never resumes: still held while space stays low.
        repeat(3) { LocalSpaceGuard.tick(journal, port, device.list()) { free } }
        assertTrue(device.status(downloading)!!.stopped)

        // The person resumes it anyway: that override is respected while space is low.
        device.resume(downloading)
        wait(30_000) { device.status(downloading)?.stopped == false }
        repeat(3) { LocalSpaceGuard.tick(journal, port, device.list()) { free } }
        assertEquals(Mark.OVERRIDE, journal.marks[downloading])
        assertEquals("no second pause after an override", 1, pauses.size)
        assertFalse(device.status(downloading)!!.stopped)

        // Space recovers above the hysteresis: the override ends, so a later shortage can hold it again.
        free = 3L * LocalSpaceGuardPolicy.GIB
        LocalSpaceGuard.tick(journal, port, device.list()) { free }
        assertTrue(journal.marks.isEmpty())
        free = 100L * 1024 * 1024
        wait(30_000) { device.status(downloading)?.state == LocalTransferState.DOWNLOADING }
        assertEquals(1, LocalSpaceGuard.tick(journal, port, device.list()) { free }.newlyHeld)
        assertEquals(2, pauses.size)
        println("CHUNKS_LOCAL_SPACE_GUARD: held=1 seeded_bytes=${peer.status(complete)?.doneBytes} pauses=${pauses.size}")
    }

    @Test fun recoveredSpaceAndAReplacementGenerationDeclineTheJournaledPause() {
        val device = engine()
        val torrent = torrentOf(temp.newFolder("source"), "generation", 256 * 1024, 51)
        val place = temp.newFolder("target")
        val original = (device.addStopped(torrent, place) as LocalAddResult.AddedStopped).status
        val hash = original.infoHash
        device.resume(hash)
        wait(30_000) { device.status(hash)?.state == LocalTransferState.DOWNLOADING }
        val budget = MemoryJournal(LocalSpaceGuardPolicy.Settings(enabled = true))
        val recovered = LocalSpaceGuard.Port { reviewed ->
            assertEquals(Mark.ATTEMPT, budget.marks[hash])
            device.pauseIfMatching(reviewed) {
                LocalSpaceGuard.mayPause(budget, it) { 10L * LocalSpaceGuardPolicy.GIB }
            }.outcome
        }
        assertEquals(0, LocalSpaceGuard.tick(budget, recovered, device.list()) { 0L }.newlyHeld)
        assertTrue(budget.marks.isEmpty())
        assertFalse(device.status(hash)!!.stopped)

        val replaced = LocalSpaceGuard.Port { reviewed ->
            assertEquals(original.nativeReviewToken, reviewed.nativeReviewToken)
            assertTrue(device.removeKeepingData(hash))
            val deadline = System.nanoTime() + 5_000_000_000L
            var added = device.addStopped(torrent, place)
            while (added is LocalAddResult.Refused && System.nanoTime() < deadline) {
                Thread.sleep(30)
                added = device.addStopped(torrent, place)
            }
            val replacement = (added as LocalAddResult.AddedStopped).status
            assertTrue(replacement.nativeReviewToken != reviewed.nativeReviewToken)
            assertEquals(LocalCommandOutcome.VERIFIED, device.resume(hash).outcome)
            device.pauseIfMatching(reviewed) { error("A replacement never reaches the storage check") }.outcome
        }
        assertEquals(0, LocalSpaceGuard.tick(budget, replaced, device.list()) { 0L }.newlyHeld)
        assertTrue(budget.marks.isEmpty())
        assertFalse(device.status(hash)!!.stopped)
    }

    @Test fun offUnknownSpaceOrAnUnsavableMarkPausesNothing() {
        val device = engine()
        val t = torrentOf(temp.newFolder("src"), "x", 256 * 1024, 3)
        val hash = (device.addStopped(t, temp.newFolder("dl")) as LocalAddResult.AddedStopped).status.infoHash
        device.resume(hash)
        wait(30_000) { device.status(hash)?.state == LocalTransferState.DOWNLOADING }
        val pauses = ArrayList<String>()
        val port = object : LocalSpaceGuard.Port {
            override fun pause(reviewed: LocalTransferStatus): LocalCommandOutcome { pauses += reviewed.infoHash; return device.pauseIfMatching(reviewed) { true }.outcome }
        }
        val off = MemoryJournal(LocalSpaceGuardPolicy.Settings(enabled = false))
        LocalSpaceGuard.tick(off, port, device.list()) { 0L }
        val unknown = MemoryJournal(LocalSpaceGuardPolicy.Settings(enabled = true))
        LocalSpaceGuard.tick(unknown, port, device.list()) { null }
        val unsaved = MemoryJournal(LocalSpaceGuardPolicy.Settings(enabled = true)).apply { failWrites = true }
        LocalSpaceGuard.tick(unsaved, port, device.list()) { 0L }
        assertTrue(pauses.isEmpty())
        assertFalse(device.status(hash)!!.stopped)
        // An uncertain pause is recorded and never sent again.
        val uncertain = MemoryJournal(LocalSpaceGuardPolicy.Settings(enabled = true))
        val flaky = object : LocalSpaceGuard.Port {
            override fun pause(reviewed: LocalTransferStatus): LocalCommandOutcome { pauses += reviewed.infoHash; return LocalCommandOutcome.UNCERTAIN }
        }
        LocalSpaceGuard.tick(uncertain, flaky, device.list()) { 0L }
        assertEquals(Mark.ATTEMPT, uncertain.marks[hash])
        repeat(3) { LocalSpaceGuard.tick(uncertain, flaky, device.list()) { 0L } }
        assertEquals(1, pauses.size)
    }

    @Test fun aSavedLimitHoldsOnlyTheDownloadThatWouldPassItUntilThePersonResumes() {
        val seedDir = temp.newFolder("limit-seed")
        val completeTorrent = torrentOf(seedDir, "limit-complete", 256 * 1024, 31)
        val large = torrentOf(temp.newFolder("limit-large"), "limit-large", 1024 * 1024, 32)
        val small = torrentOf(temp.newFolder("limit-small"), "limit-small", 128 * 1024, 33)
        val device = engine()
        fun start(torrent: ByteArray, folder: File, state: LocalTransferState): String {
            val hash = (device.addStopped(torrent, folder) as LocalAddResult.AddedStopped).status.infoHash
            device.resume(hash)
            wait(30_000) { device.status(hash)?.state == state }
            return hash
        }
        val target = temp.newFolder("limit-downloads")
        val complete = start(completeTorrent, seedDir, LocalTransferState.SEEDING)
        val largeHash = start(large, target, LocalTransferState.DOWNLOADING)
        val smallHash = start(small, target, LocalTransferState.DOWNLOADING)
        val journal = MemoryJournal(LocalSpaceGuardPolicy.Settings(enabled = false, enforceLimits = true))
        var cap = 512L * 1024
        fun verdicts() = LocalStorageLimits.project(listOf(LocalStorageLimits.Limit(listOf(target), cap, 0L)),
            device.list().filter { !it.stopped && LocalSpaceGuardPolicy.incomplete(it) }.map {
                LocalStorageLimits.Demand(it.pauseJournalKey(), it.savePath, it.wantedBytes - it.doneBytes,
                    journal.marks[it.pauseJournalKey()] == Mark.OVERRIDE)
            }, emptySet())
        var stillOver = false
        val port = LocalSpaceGuard.Port { reviewed ->
            device.pauseIfMatching(reviewed) { latest -> LocalSpaceGuard.mayPause(journal, latest, overLimit = { stillOver }) { null } }.outcome
        }
        fun tick() = LocalSpaceGuard.tick(journal, port, device.list(), verdicts()) { null }

        assertEquals("a limit cleared before dispatch declines the pause", 0, tick().newlyHeld)
        assertFalse(device.status(largeHash)!!.stopped)
        assertTrue(journal.marks.isEmpty())
        stillOver = true
        val held = tick()
        assertEquals(1, held.newlyHeld)
        assertEquals(1, held.limitHeld)
        assertTrue(device.status(largeHash)!!.stopped)
        assertFalse("the smaller download still fits", device.status(smallHash)!!.stopped)
        assertFalse("seeding is unaffected", device.status(complete)!!.stopped)

        cap = 8L * 1024 * 1024
        assertEquals("room never resumes a download by itself", 0, tick().newlyHeld)
        assertTrue(device.status(largeHash)!!.stopped)
        cap = 512L * 1024
        device.resume(largeHash)
        wait(30_000) { device.status(largeHash)?.state == LocalTransferState.DOWNLOADING }
        repeat(3) { tick() }
        assertEquals(Mark.OVERRIDE, journal.marks[largeHash])
        assertFalse(device.status(largeHash)!!.stopped)
        cap = 8L * 1024 * 1024
        tick()
        assertFalse("the override ends once it fits", largeHash in journal.marks)
    }
}
