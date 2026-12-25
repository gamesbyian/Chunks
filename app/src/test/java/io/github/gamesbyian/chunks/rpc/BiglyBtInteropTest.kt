package io.github.gamesbyian.chunks.rpc

import io.github.gamesbyian.chunks.BiglyStallClient
import io.github.gamesbyian.chunks.RemoteAnnounce
import io.github.gamesbyian.chunks.RemotePeerBans
import io.github.gamesbyian.chunks.RemoteSources
import io.github.gamesbyian.chunks.model.RemoteBackendKind
import io.github.gamesbyian.chunks.model.TorrentIdentity
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A real BiglyBT 4.2.0.0 with XMWebUI from CHUNKS_INTEROP_BIGLYBT_URL/USER/PASS. DOWNLOAD holds the hash of a stopped,
 * incomplete public job, ERRORED of one that an error stopped and whose cause is gone. All other jobs are stopped.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class BiglyBtInteropTest {
    private fun env(name: String) = System.getenv("CHUNKS_INTEROP_${RemoteBackendKind.BIGLYBT.name}_$name").orEmpty()
    private val rpc by lazy {
        assumeTrue("Only with an explicitly configured real client", env("URL").isNotBlank())
        BiglyBtRpc(RemoteCredentials(env("URL"), env("USER"), env("PASS")))
    }
    /** Needs no daemon: which jobs may be started after an error or have their files checked. */
    @Test fun onlyAnErroredDownloadBesideStoppedJobsMayStartAgain() {
        fun job(id: Long, state: Int, status: Int = 0, error: Boolean = false, done: Long = 0) = BiglyBtRpc.Job(
            id.toString().padStart(40, '0'), id, "job$id", "/data", status, true, 100, 100, done, 0, 0,
            catalogIdentity = TorrentIdentity(v1 = id.toString().padStart(40, '0'), v2 = null), registeredAt = 1, hasError = error,
            nativeState = state, forced = false)
        val failed = job(1, 100, error = true)
        val stopped = job(2, 70)
        val running = job(3, 50, status = 4)
        fun restart(target: BiglyBtRpc.Job, vararg others: BiglyBtRpc.Job, instance: String? = "one") =
            BiglyBtRpc.Snapshot("4.2.0.0", "1.3.3", others.toList() + target, instance).permitsRestart(target)
        assertTrue(restart(failed) && restart(failed, stopped))
        assertFalse(restart(failed, running) || restart(failed, stopped, instance = null) || restart(stopped))
        assertFalse(restart(job(4, 100, error = true, done = 100)))
        assertFalse(restart(job(5, 70, error = true)))
        assertTrue(failed.notRunning && stopped.notRunning)
        assertFalse(running.notRunning || job(6, 30, status = 2).notRunning || job(7, 40, status = 5).notRunning)
    }

    private suspend fun client(hash: String) = rpc.transfers().let { now ->
        BiglyBtLifecycleClient(rpc.Reports(now), now.jobs.single { it.catalogIdentity?.v1 == hash })
    }
    private suspend fun <T> asOwner(block: suspend () -> T) = withContext(RemoteWriteOwnerFence { true } + ClientOperationWriteBoundary {}) { block() }

    @Test fun aStoppedJobIsCheckedAndAnErrorIsStartedAgain(): Unit = runBlocking {
        rpc
        val checked = asOwner { ClientOperations(client(env("DOWNLOAD"))).recheck(env("DOWNLOAD")) }
        assertTrue("$checked", checked is ClientOperationOutcome.Pending && checked.observed != null)
        val hash = env("ERRORED")
        val stall = BiglyStallClient(rpc)
        assertTrue(stall.torrents().single { it.hash == hash }.stoppedByError)
        assertEquals(true, stall.torrent(hash)?.stoppedByError)
        assertTrue(stall.supportsAnnounce)
        val again = asOwner { ClientOperations(stall).setStarted(hash, true) }
        assertTrue("$again", again is ClientOperationOutcome.Verified)
        val announced = asOwner { RemoteAnnounce.ask(BiglyStallClient(rpc), "bigly", hash, { true }) }
        assertEquals(RemoteAnnounce.Result.Accepted, announced)
        var facts = requireNotNull(client(hash).trackerStatus(hash))
        for (i in 1..60) { if (facts.working > 0) break; delay(500); facts = requireNotNull(client(hash).trackerStatus(hash)) }
        assertTrue("$facts", facts.total == 2 && facts.working > 0)
        assertEquals(0, client(hash).connectedPeerCount(hash))
        assertEquals(false, client(hash).checkingData(hash))
        assertTrue(requireNotNull(client(hash).freeSpaceFor(hash)) > 0)
        println("CHUNKS_BIGLYBT_FACTS: $facts")
        val origins = requireNotNull(client(hash).peerOrigins(hash))
        assertEquals("BiglyBT's web interface names no peer source", null, origins.found)
        assertEquals(0L, origins.verifiedBytes)
        // O137: the order changes while a job runs, and is put back.
        suspend fun order() = rpc.reviewQueue().roster.rows.map { it.hash.lowercase() }
        val first = order()
        assertFalse(rpc.reviewQueue().roster.allStoppedAndKnown)
        for ((from, move) in listOf(2 to BiglyBtQueueMove.EARLIER, 1 to BiglyBtQueueMove.LATER)) {
            val review = rpc.reviewQueue()
            val moved = asOwner { rpc.moveInQueue(review, review.roster.rows[from - 1], move) }
            assertTrue("$moved", moved is ClientOperationOutcome.Verified)
            assertEquals(if (from == 2) first.reversed() else first, order())
        }
        println("CHUNKS_BIGLYBT_RUNNING_QUEUE: moved=2 restored=true")
        // Another job runs now, and this one still offers its own commands.
        val beside = client(env("DOWNLOAD"))
        assertTrue(beside.session().capabilities.containsAll(
            setOf(ClientCapability.START_STOP, ClientCapability.REMOVE, ClientCapability.RECHECK)))
        assertNotNull(beside.torrent(env("DOWNLOAD")))
        val running = client(hash)
        assertFalse(ClientCapability.RECHECK in running.session().capabilities)
        val stopped = asOwner { ClientOperations(running).setStarted(hash, false) }
        assertTrue("$stopped", stopped is ClientOperationOutcome.Verified)
        println("CHUNKS_BIGLYBT_RECOVERY: checked=true restarted=true announced=true beside_running=true")
    }

    @Test fun trackersAndWebSeedsAreListedAndOneTrackerIsAdded(): Unit = runBlocking {
        val hash = env("DOWNLOAD").also { rpc }
        val client = client(hash)
        val seeds = client.sources(hash, ClientSourceKind.WEB_SEED)
        assertTrue(seeds.entries.isNotEmpty() && !seeds.adds && !seeds.removes)
        val before = client.sources(hash, ClientSourceKind.TRACKER)
        assertTrue(before.entries.isNotEmpty() && before.entries.all { "://" in it.address })
        assertTrue(before.entries.none { row -> seeds.entries.any { it.address == row.address } })
        val address = "http://127.0.0.1:18299/added-${System.nanoTime()}/announce"
        val result = asOwner { RemoteSources.change(client, "bigly", hash, ClientSourceKind.TRACKER, before, address, null) }
        assertEquals(RemotePeerBans.Result.Verified, result)
        assertEquals(before.entries.size + 1, client(hash).sources(hash, ClientSourceKind.TRACKER).entries.size)
        println("CHUNKS_BIGLYBT_SOURCES: trackers=${before.entries.size} webseeds=${seeds.entries.size} added=true")
    }

    @Test fun theBlocklistIsSwitchedAndItsAddressChanged(): Unit = runBlocking {
        rpc
        val editor = PeerFilterEditor(BiglyBtPeerFilter(rpc) { true })
        val first = requireNotNull(editor.read())
        for (on in listOf(!first.on, first.on)) {
            val outcome = editor.apply(requireNotNull(editor.read()), PeerFilterField.ON, PeerFilterTarget.Switch(on))
            assertTrue("$outcome", outcome is SettingEditOutcome.Verified)
        }
        val outcome = editor.apply(requireNotNull(editor.read()), PeerFilterField.SOURCE, PeerFilterTarget.Source(env("BLOCKLIST")))
        assertTrue("$outcome", outcome is SettingEditOutcome.Verified)
        var rules: Long? = null
        for (i in 1..10) { rules = editor.read()?.rules; if (rules == 2L) break; delay(500) }
        assertEquals(2L, rules)
        println("CHUNKS_BIGLYBT_BLOCKLIST: switched=true rules=$rules")
    }
}
