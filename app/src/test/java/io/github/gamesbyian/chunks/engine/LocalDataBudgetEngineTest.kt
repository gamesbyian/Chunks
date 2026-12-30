package io.github.gamesbyian.chunks.engine

import io.github.gamesbyian.chunks.LocalDataBudget
import io.github.gamesbyian.chunks.LocalDataBudgetJournal
import io.github.gamesbyian.chunks.LocalDataBudgetPolicy
import io.github.gamesbyian.chunks.LocalDataBudgetPolicy.Mark
import io.github.gamesbyian.chunks.LocalDataBudgetStore
import java.io.File
import java.net.InetSocketAddress
import java.time.ZoneOffset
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
 * F05.05 against real libtorrent on loopback: real payload bytes from a peer are counted,
 * reaching the limit pauses each running transfer once, the person's Resume is respected,
 * the monthly reset never resumes anything, and an unmetered network is not counted.
 */
class LocalDataBudgetEngineTest {
    @get:Rule val temp = TemporaryFolder()
    private val engines = ArrayList<LocalTorrentEngine>()
    private val zone = ZoneOffset.UTC

    @Before fun native() = DesktopLibtorrent.ensureLoaded()
    @After fun stop() { engines.forEach { it.close() } }

    private fun engine() = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0",
        allowMultipleConnectionsPerIp = true, rateLimitLocalPeers = true)).also { it.start(); engines += it }

    private fun wait(timeoutMs: Long, condition: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) { if (condition()) return; Thread.sleep(100) }
        throw AssertionError("Timed out")
    }

    private class MemoryJournal(var settings: LocalDataBudgetPolicy.Settings) : LocalDataBudgetJournal {
        var usage: LocalDataBudgetPolicy.Usage? = null
        var marks: Map<String, Mark> = emptyMap()
        val writes = ArrayList<Map<String, Mark>>()
        override fun read() = LocalDataBudgetStore.State(settings, usage, marks)
        override fun writeIfCurrent(expected: LocalDataBudgetStore.State, usage: LocalDataBudgetPolicy.Usage?,
            marks: Map<String, Mark>): Boolean {
            if (read() != expected) return false
            this.usage = usage; this.marks = marks; writes += marks; return true
        }
    }

    private fun torrentOf(dir: File, name: String, bytes: Int, seed: Int): ByteArray {
        val root = File(dir, name).apply { mkdirs() }
        File(root, "$name.bin").writeBytes(ByteArray(bytes).also { Random(seed).nextBytes(it) })
        return TorrentBuilder().path(root).pieceSize(16 * 1024).flags(TorrentBuilder.V1_ONLY).generate().entry().bencode()
    }

    @Test fun realBytesAreCountedTheLimitPausesOnceAndNothingIsResumedByTheReset() {
        val seedDir = temp.newFolder("seed")
        val wanted = torrentOf(seedDir, "wanted", 4 * 1024 * 1024, 21)
        val sharingDir = temp.newFolder("sharing")
        val sharing = torrentOf(sharingDir, "sharing", 256 * 1024, 22)

        val seeder = engine()
        seeder.setRateLimits(LocalRateLimits(uploadBytesPerSecond = 256 * 1024))
        val hash = (seeder.addStopped(wanted, seedDir) as LocalAddResult.AddedStopped).status.infoHash
        seeder.resume(hash)
        wait(30_000) { seeder.status(hash)?.state == LocalTransferState.SEEDING }

        val device = engine()
        val shared = (device.addStopped(sharing, sharingDir) as LocalAddResult.AddedStopped).status.infoHash
        device.resume(shared)
        wait(30_000) { device.status(shared)?.state == LocalTransferState.SEEDING }
        device.addStopped(wanted, temp.newFolder("downloads"), listOf(InetSocketAddress("127.0.0.1", seeder.listenPort())))

        val pauses = ArrayList<String>()
        val limit = 512L * 1024
        val journal = MemoryJournal(LocalDataBudgetPolicy.Settings(enabled = true, limitBytes = limit, meteredOnly = false))
        val start = System.currentTimeMillis()
        var now = start
        val port = LocalDataBudget.Port { reviewed ->
            pauses += reviewed.infoHash
            device.pauseIfMatching(reviewed) {
                LocalDataBudget.mayPause(journal, it, now, null, zone)
            }.outcome
        }
        // The first observation is the baseline: nothing from before counting is charged.
        assertEquals(0, LocalDataBudget.tick(journal, port, device.list(), now, readMetered = { null }, zone = zone).newlyHeld)
        assertEquals(0L, journal.usage!!.usedBytes)

        device.resume(hash)
        var held = 0
        val end = System.currentTimeMillis() + 60_000
        while (held == 0 && System.currentTimeMillis() < end) {
            Thread.sleep(200); now = System.currentTimeMillis()
            held = LocalDataBudget.tick(journal, port, device.list(), now, readMetered = { null }, zone = zone).newlyHeld
        }
        val used = journal.usage!!.usedBytes
        val observed = device.status(hash)!!
        assertTrue("limit reached by counted payload: $used", used >= limit)
        assertTrue("never counts more than libtorrent's payload counters",
            used <= observed.payloadDownloadedBytes + observed.payloadUploadedBytes + device.status(shared)!!.payloadUploadedBytes)
        assertTrue("real verified bytes arrived before the hold", observed.doneBytes > 0)
        assertTrue("the hold came before the download finished", observed.doneBytes < observed.wantedBytes)
        assertEquals("both running transfers are paused once, the mark durable first",
            setOf(hash, shared), pauses.toSet())
        assertEquals(setOf(Mark.ATTEMPT), journal.writes.first { it.isNotEmpty() }.values.toSet())
        assertTrue(device.status(hash)!!.stopped); assertTrue(device.status(shared)!!.stopped)

        // Repeated ticks never re-pause; the person's Resume is respected for the rest of the period.
        repeat(3) { LocalDataBudget.tick(journal, port, device.list(), now, { null }, zone) }
        device.resume(hash)
        wait(30_000) { device.status(hash)?.stopped == false }
        repeat(3) { now += 1_000; LocalDataBudget.tick(journal, port, device.list(), now, { null }, zone) }
        assertEquals(Mark.OVERRIDE, journal.marks[hash])
        assertEquals(2, pauses.size)
        assertFalse(device.status(hash)!!.stopped)

        // The next period starts a new count and forgets the holds, but resumes nothing.
        now = LocalDataBudgetPolicy.nextReset(journal.usage!!.periodStartMillis, zone) + 1_000
        LocalDataBudget.tick(journal, port, device.list(), now, { null }, zone)
        assertTrue(journal.marks.isEmpty())
        assertTrue(journal.usage!!.usedBytes < limit)
        assertTrue("the reset does not resume the held sharing transfer", device.status(shared)!!.stopped)
        println("CHUNKS_LOCAL_DATA_BUDGET: used=$used limit=$limit verified=${observed.doneBytes} pauses=${pauses.size}")
    }

    @Test fun anUnmeteredNetworkIsNotCountedWhenOnlyMeteredDataCounts() {
        val seedDir = temp.newFolder("seed")
        val wanted = torrentOf(seedDir, "w", 1024 * 1024, 31)
        val seeder = engine()
        val hash = (seeder.addStopped(wanted, seedDir) as LocalAddResult.AddedStopped).status.infoHash
        seeder.resume(hash)
        wait(30_000) { seeder.status(hash)?.state == LocalTransferState.SEEDING }
        val device = engine()
        device.addStopped(wanted, temp.newFolder("dl"), listOf(InetSocketAddress("127.0.0.1", seeder.listenPort())))
        val journal = MemoryJournal(LocalDataBudgetPolicy.Settings(enabled = true, limitBytes = 64L * 1024, meteredOnly = true))
        val port = object : LocalDataBudget.Port {
            override fun pause(reviewed: LocalTransferStatus): LocalCommandOutcome = throw AssertionError("nothing may be paused")
        }
        LocalDataBudget.tick(journal, port, device.list(), System.currentTimeMillis(), readMetered = { false }, zone = zone)
        device.resume(hash)
        wait(60_000) {
            LocalDataBudget.tick(journal, port, device.list(), System.currentTimeMillis(), readMetered = { false }, zone = zone)
            device.status(hash)?.state == LocalTransferState.SEEDING
        }
        assertEquals(0L, journal.usage!!.usedBytes)
        assertFalse(device.status(hash)!!.stopped)
    }
}
