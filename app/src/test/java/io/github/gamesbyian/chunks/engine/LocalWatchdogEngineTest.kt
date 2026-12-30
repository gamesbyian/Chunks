package io.github.gamesbyian.chunks.engine

import io.github.gamesbyian.chunks.LocalCompletionWatches
import io.github.gamesbyian.chunks.observeDownloadFailure
import io.github.gamesbyian.chunks.LocalWatchdog
import io.github.gamesbyian.chunks.LocalWatchdogJournal
import io.github.gamesbyian.chunks.LocalWatchdogPolicy
import java.io.File
import java.net.InetSocketAddress
import kotlin.random.Random
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.libtorrent4j.TorrentBuilder

/**
 * F12.11 with real libtorrent: a watched download hits a real write error (its folder is replaced by a file), the
 * engine reports an engine error that a retry may act on, the watchdog waits out its cooldown, and once the folder
 * is back its one journaled Start is verified and verified pieces arrive again. A transfer the person paused is
 * never started, even past the cooldown.
 */
class LocalWatchdogEngineTest {
    @get:Rule val temp = TemporaryFolder()
    private val engines = NativeEngineFixtures()

    @Before fun native() = DesktopLibtorrent.ensureLoaded()
    @After fun stop() = engines.close()

    private fun engine(address: String) = engines.start(LocalEngineConfig(listenInterfaces = "$address:0",
        allowMultipleConnectionsPerIp = true, rateLimitLocalPeers = true, minReconnectSeconds = 1))

    private fun wait(timeoutMs: Long, what: () -> String = { "" }, condition: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) { if (condition()) return; Thread.sleep(100) }
        throw AssertionError("Timed out ${what()}")
    }

    private class Journal : LocalWatchdogJournal {
        var saved: Map<String, LocalWatchdogPolicy.Watch> = emptyMap()
        override fun read() = saved
        override fun write(watches: Map<String, LocalWatchdogPolicy.Watch>): Boolean { saved = watches; return true }
    }

    @Test fun aWatchedDownloadIsStartedOnceAfterARealWriteErrorAndProgressesAgain() {
        val src = File(temp.newFolder("src"), "payload").apply { mkdirs() }
        File(src, "a.bin").writeBytes(ByteArray(8 * 1024 * 1024).also { Random(21).nextBytes(it) })
        val torrent = TorrentBuilder().path(src).pieceSize(16 * 1024).flags(TorrentBuilder.V1_ONLY).generate().entry().bencode()
        val seeder = engine("127.0.0.2")
        seeder.setRateLimits(LocalRateLimits(uploadBytesPerSecond = 512 * 1024))
        val seedHash = (seeder.addStopped(torrent, src.parentFile) as LocalAddResult.AddedStopped).status.infoHash
        seeder.resume(seedHash)
        wait(30_000) { seeder.status(seedHash)?.state == LocalTransferState.SEEDING }
        val seed = InetSocketAddress("127.0.0.2", seeder.listenPort())

        val device = engine("127.0.0.1")
        val dl = temp.newFolder("dl")
        val hash = (device.addStopped(torrent, dl, listOf(seed)) as LocalAddResult.AddedStopped).status.infoHash
        val journal = Journal()
        val registration = requireNotNull(device.status(hash)).nativeReviewToken
        assertTrue(LocalWatchdog.watch(journal, hash, registration))
        var sent = 0
        val port = LocalWatchdog.Port { review, allow ->
            sent++
            device.resumeAfterWatchdogError(review, readbackTimeoutMs = 5_000, conditionsPermit = allow)?.outcome
        }
        fun tick(now: Long) = LocalWatchdog.tick(journal, port, device.list(), now, online = { true })

        assertEquals(LocalCommandOutcome.VERIFIED, device.resume(hash).outcome)
        wait(30_000) { device.status(hash)!!.doneBytes >= 512 * 1024 }
        tick(0)
        assertTrue("armed once seen running", journal.saved.getValue(hash).armed)

        val alerts = LocalCompletionWatches()
        val running = requireNotNull(device.status(hash))
        val files = requireNotNull(device.readFilePriorities(hash, 10_000)).filter { it.wanted }.map { it.index }
        assertTrue(alerts.watch(running, files, LocalCompletionWatches.Rule("Disk error", onError = true)))
        assertEquals(null, device.observeDownloadFailure(hash, registration))
        val folder = File(dl, "payload")
        folder.deleteRecursively(); folder.writeText("not a folder")
        wait(30_000, { "${device.status(hash)}" }) { device.status(hash)!!.let { it.stopped && it.error != null } }
        val failed = device.status(hash)!!
        assertTrue("a write error is the engine's, not a safety refusal: ${failed.error}", failed.retryableError)
        assertEquals(null, device.observeDownloadFailure(hash, "replacement"))
        var notices = 0
        repeat(2) {
            alerts.observe(listOf(failed), readCompletion = { error("No completion signal") },
                readFailure = { device.observeDownloadFailure(it.hash, it.generation) },
                deliverFailure = { notices += it; true }) { error("No completion notification") }
        }
        assertEquals(1, notices)
        assertEquals(LocalCompletionWatches.Outcome.FAILURE_DELIVERED, alerts.outcomes.value[LocalCompletionWatches.key(failed)])
        tick(1_000)
        tick(1_000 + LocalWatchdogPolicy.COOLDOWN_MS - 1)
        assertEquals("nothing is sent inside the cooldown", 0, sent)

        folder.delete(); folder.mkdirs()
        val stale = failed.copy(nativeReviewToken = failed.nativeReviewToken + ":retired")
        assertEquals(LocalCommandOutcome.REFUSED,
            device.resumeAfterWatchdogError(stale, readbackTimeoutMs = 0) { error("Stale command reached dispatch") }?.outcome)
        val differentPlace = failed.copy(savePath = folder.resolveSibling("retired-place").path)
        assertEquals(LocalCommandOutcome.REFUSED,
            device.resumeAfterWatchdogError(differentPlace, readbackTimeoutMs = 0) {
                error("A different saved Place reached dispatch")
            }?.outcome)
        assertEquals(null, device.resumeAfterWatchdogError(failed, readbackTimeoutMs = 0) { false })
        assertTrue(device.status(hash)?.retryableError == true)
        assertTrue(device.status(hash)?.stopped == true)
        val result = tick(1_000 + LocalWatchdogPolicy.COOLDOWN_MS)
        assertEquals("one Start", 1, sent)
        assertEquals(1, result.started)
        val after = journal.saved.getValue(hash)
        assertEquals(1, after.attempts)
        assertFalse(after.pending)
        assertEquals(null, after.ended)
        assertEquals(null, device.status(hash)!!.error)
        // Start re-hashes what is on disk (the files are gone) and forgets remembered peers (#2114): reconnect.
        device.connectPeer(hash, seed)
        wait(60_000, { "${device.status(hash)}" }) { device.status(hash)!!.doneBytes >= 256 * 1024 }
        tick(2_000 + LocalWatchdogPolicy.COOLDOWN_MS)
        val progressed = device.status(hash)!!.doneBytes

        device.pause(hash)
        wait(10_000) { device.status(hash)?.stopped == true }
        tick(3_000 + LocalWatchdogPolicy.COOLDOWN_MS)
        tick(3_000 + 3 * LocalWatchdogPolicy.COOLDOWN_MS)
        assertEquals("a person's Pause is never undone", 1, sent)
        assertEquals(true, device.status(hash)?.stopped)
        assertNotNull(journal.saved[hash])
        // The controller can miss the removal if the same hash is added before its next poll.
        assertTrue(device.removeKeepingData(hash))
        val replacement = device.addStopped(torrent, temp.newFolder("same-definition-replacement")) as LocalAddResult.AddedStopped
        assertEquals(hash, replacement.status.infoHash)
        assertTrue(registration != replacement.status.nativeReviewToken)
        assertEquals(LocalWatchdog.TickResult(0, 0), tick(3_000 + 4 * LocalWatchdogPolicy.COOLDOWN_MS))
        assertEquals(LocalWatchdogPolicy.Ended.REVIEW_REQUIRED, journal.saved[hash]?.ended)
        assertEquals(1, sent)
        println("CHUNKS_LOCAL_WATCHDOG: error=${failed.error} retryable=true starts=$sent verified_after_retry=$progressed " +
            "paused_respected=true replacement_requires_review=true")
    }
}
