package io.github.gamesbyian.chunks

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.media.CompletionHandoff
import io.github.gamesbyian.chunks.model.RemoteBackendKind
import io.github.gamesbyian.chunks.rpc.ClientRunState
import io.github.gamesbyian.chunks.rpc.ClientTorrent
import io.github.gamesbyian.chunks.rpc.RemoteCredentials
import io.github.gamesbyian.chunks.rpc.TorrentClient
import io.github.gamesbyian.chunks.rpc.TorrentClientKind
import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

private fun h(n: Int) = "%040x".format(n)

@RunWith(RobolectricTestRunner::class)
class RemoteBackgroundMonitorTest {
    private val context = ApplicationProvider.getApplicationContext<android.content.Context>()
    private fun saved(endpoint: String, user: String = "user") = RememberedRemoteProtocolProfiles.Profile(
        io.github.gamesbyian.chunks.model.RemoteBackendIdentity.of(RemoteBackendKind.QBITTORRENT, endpoint, user, null).value,
        RemoteBackendKind.QBITTORRENT, "Seedbox", RemoteCredentials(endpoint, user, "pass"), null, 1000L)
    private val profile = saved("https://seedbox.example/")

    /** Reads only: every other call fails the test. */
    private class Client : TorrentClient {
        override val kind = TorrentClientKind.QBITTORRENT
        val listed = linkedMapOf<String, ClientTorrent>()
        var down = false
        var reads = 0
        var beforeList: () -> Unit = {}
        var totals: io.github.gamesbyian.chunks.rpc.ClientTrafficTotals? = null
        var beforeTraffic: () -> Unit = {}
        override suspend fun trafficTotals() = totals.also { beforeTraffic() }
        var jobs: io.github.gamesbyian.chunks.rpc.ClientJobTraffic? = null
        var jobTrafficReads = 0
        override suspend fun jobTraffic() = jobs.also { jobTrafficReads++ }
        override suspend fun session() = error("read-only")
        override suspend fun torrents(): List<ClientTorrent> {
            reads++
            beforeList()
            if (down) throw IOException("down")
            return listed.values.toList()
        }
        override suspend fun torrent(hash: String) = error("read-only")
        override suspend fun files(hash: String) = error("read-only")
        override suspend fun add(request: io.github.gamesbyian.chunks.rpc.ClientAddRequest) = error("read-only")
        override suspend fun setStarted(hash: String, started: Boolean) = error("read-only")
        override suspend fun remove(hash: String, deleteData: Boolean) = error("read-only")
        override suspend fun setFilePriorities(hash: String, priorities: Map<Int, io.github.gamesbyian.chunks.rpc.ClientFilePriority>) = error("read-only")
        override suspend fun setLocation(hash: String, directory: String, moveData: Boolean) = error("read-only")
        override suspend fun recheck(hash: String) = error("read-only")
        fun put(n: Int, done: Long = 10, state: ClientRunState = ClientRunState.SEEDING) {
            listed[h(n)] = ClientTorrent(h(n), "private name $n", state, 10, done, 0, 0, "/dl")
        }
    }

    private val notices = mutableListOf<RemoteBackgroundMonitor.Found>()
    private var saved = listOf(profile)
    private var locked = false
    private var unread = false

    @Before fun setUp() {
        context.getSharedPreferences("chunks_remote_background_monitor_v1", 0).edit().clear().commit()
    }

    private fun run(client: Client) = runBlocking {
        RemoteBackgroundMonitor.runOnce(context, profiles = { saved }, clientFor = { client }, locked = { locked },
            shown = { unread }, notify = { notices += it })
    }

    private fun entry() = RemoteBackgroundMonitor.Store(context).entries().single()

    @Test fun anEmptyMonitorDoesNotReadSavedCredentials() = kotlinx.coroutines.runBlocking {
        assertTrue(RemoteBackgroundMonitor.Store(context).reset())
        val result = RemoteBackgroundMonitor.runOnce(context,
            profiles = { error("An empty monitor does not need any saved profile") })
        assertTrue(result.isEmpty())
    }

    @Test fun aSupersededLoginDiscardsThePendingInventoryAndRetiresTheBatch() {
        val nextProfile = saved("https://next-seedbox.example/")
        saved = listOf(profile, nextProfile)
        val store = RemoteBackgroundMonitor.Store(context)
        for (candidate in saved) assertTrue(store.set(candidate.id, CompletionHandoff.clientBinding(candidate)))
        val client = Client().apply {
            put(1)
            beforeList = RemoteCredentialLock::invalidate
        }

        run(client)

        assertEquals(1, client.reads)
        assertTrue(store.entries().all { it.lastAttemptMillis == 0L && it.lastSuccessMillis == 0L })
        assertTrue(notices.isEmpty())
    }

    @Test fun aSupersededTrafficReadCannotDispatchTheFallbackRequest() {
        val store = RemoteBackgroundMonitor.Store(context)
        assertTrue(store.set(profile.id, CompletionHandoff.clientBinding(profile)))
        assertTrue(store.setTraffic(profile.id, true))
        val client = Client().apply { beforeTraffic = RemoteCredentialLock::invalidate }

        run(client)

        assertEquals(1, client.reads)
        assertEquals(0, client.jobTrafficReads)
    }

    @Test fun repeatedObservationsReuseDecodingAndSeeExternalEdits() {
        val name = "chunks_remote_background_monitor_v1"
        val prefs = context.getSharedPreferences(name, Context.MODE_PRIVATE)
        var unavailable = false
        val intermittentlyReadable = object : SharedPreferences by prefs {
            override fun getString(key: String?, defValue: String?): String? {
                if (unavailable) throw IllegalStateException("fixture read failure")
                return prefs.getString(key, defValue)
            }
        }
        val reader = RemoteBackgroundMonitor.Store(object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
                if (name == "chunks_remote_background_monitor_v1") intermittentlyReadable
                else super.getSharedPreferences(name, mode)
        })
        val writer = RemoteBackgroundMonitor.Store(context)
        assertTrue(writer.set(profile.id, CompletionHandoff.clientBinding(profile)))
        val before = reader.entries()
        assertTrue(before === reader.entries())
        assertTrue(writer.setAutomation(profile.id, true))
        val after = reader.entries()
        assertTrue(after.single().automation)
        assertTrue(after === reader.entries())

        unavailable = true
        assertNull(reader.entriesOrNull())
        assertFalse(reader.setAutomation(profile.id, false))
        assertTrue(writer.entries().single().automation)
        unavailable = false
        assertTrue(after === reader.entries())

        assertTrue(prefs.edit().putString("entries", "[").commit())
        assertNull(reader.entriesOrNull())
        assertFalse(reader.setAutomation(profile.id, false))
        assertEquals("[", prefs.getString("entries", null))
        assertTrue(writer.reset())
        assertTrue(reader.entries().isEmpty())
    }

    @Test fun onlyEnabledClientsAreReadAndOnlyNewCompletionsAndErrorsNotify() {
        val client = Client()
        client.put(1)
        run(client)
        assertEquals(0, client.reads)
        assertTrue(RemoteBackgroundMonitor.Store(context).set(profile.id, CompletionHandoff.clientBinding(profile)))
        // The first check records the client as it is.
        run(client)
        assertTrue(notices.isEmpty())
        client.put(2, done = 5, state = ClientRunState.DOWNLOADING)
        client.put(3)
        client.put(4, done = 5, state = ClientRunState.ERROR)
        run(client)
        assertEquals(listOf(RemoteBackgroundMonitor.Found(profile.id, "Seedbox", 1, 1)), notices)
        assertEquals("1 transfer finished, 1 new error on Seedbox.", RemoteBackgroundMonitor.notice(notices.single()))
        unread = true
        run(client)
        assertEquals(1, notices.size)
        assertEquals("4 transfers, 2 complete, 1 with errors", entry().summary)
        assertFalse(RemoteBackgroundMonitor.notice(notices.single()).contains("private name"))
        // While that notification is unread, the next one adds to it; a v2-only transfer counts too.
        client.listed["b".repeat(64)] = ClientTorrent("b".repeat(64), "v2", ClientRunState.SEEDING, 10, 10, 0, 0, "/dl")
        run(client)
        assertEquals(RemoteBackgroundMonitor.Found(profile.id, "Seedbox", 2, 1), notices.last())
        unread = false
        client.put(5)
        run(client)
        assertEquals(RemoteBackgroundMonitor.Found(profile.id, "Seedbox", 1, 0), notices.last())
    }

    @Test fun eachKindOfNoticeCanBeTurnedOffAndIsNotReplayed() {
        val client = Client()
        val store = RemoteBackgroundMonitor.Store(context)
        assertFalse(store.setAlerts(profile.id, RemoteBackgroundMonitor.Alerts()))
        assertTrue(store.set(profile.id, CompletionHandoff.clientBinding(profile)))
        run(client)
        assertTrue(store.setAlerts(profile.id, RemoteBackgroundMonitor.Alerts(finished = false)))
        client.put(1)
        run(client)
        assertTrue(notices.isEmpty())
        client.put(2)
        client.put(3, done = 5, state = ClientRunState.ERROR)
        run(client)
        assertEquals(RemoteBackgroundMonitor.Found(profile.id, "Seedbox", 0, 1), notices.single())
        assertTrue(store.setAlerts(profile.id, RemoteBackgroundMonitor.Alerts()))
        run(client)
        assertEquals("what finished meanwhile is not notified later", 1, notices.size)
    }

    @Test fun anAlertChangedDuringAListUsesTheCurrentChoiceAndKeepsTheObservation() {
        val client = Client()
        val store = RemoteBackgroundMonitor.Store(context)
        val defaults = RemoteBackgroundMonitor.Alerts()
        assertTrue(store.set(profile.id, CompletionHandoff.clientBinding(profile)))
        run(client)
        client.put(1)
        run(client)
        unread = true
        client.put(2)
        client.put(3, done = 5, state = ClientRunState.ERROR)
        client.beforeList = { assertTrue(store.setAlerts(profile.id, defaults.copy(finished = false))) }

        run(client)

        assertEquals(RemoteBackgroundMonitor.Found(profile.id, "Seedbox", 0, 1), notices.last())
        assertEquals(listOf(h(1), h(2)), entry().complete)
        assertFalse(entry().alerts.finished)
        client.beforeList = {}
        assertTrue(store.setAlerts(profile.id, defaults))
        run(client)
        assertEquals(2, notices.size)
        client.put(4)
        run(client)
        assertEquals(RemoteBackgroundMonitor.Found(profile.id, "Seedbox", 1, 1), notices.last())
    }

    @Test fun anUnreachableAlertTurnedOffDuringAListDoesNotPost() {
        val client = Client().apply { down = true }
        val store = RemoteBackgroundMonitor.Store(context)
        val told = mutableListOf<String?>()
        fun check() = runBlocking {
            RemoteBackgroundMonitor.runOnce(context, profiles = { saved }, clientFor = { client }, locked = { false },
                shown = { false }, notify = {}, connection = { _, label -> told += label })
        }
        assertTrue(store.set(profile.id, CompletionHandoff.clientBinding(profile)))
        assertTrue(store.setAlerts(profile.id, RemoteBackgroundMonitor.Alerts(unreachable = true)))
        check()
        client.beforeList = { assertTrue(store.setAlerts(profile.id, RemoteBackgroundMonitor.Alerts())) }

        check()

        assertEquals(RemoteBackgroundMonitor.UNREACHABLE_AFTER, entry().failures)
        assertFalse(entry().unreachableNotified)
        assertTrue(told.isEmpty())
    }

    @Test fun aLostConnectionNotifiesOnceAfterTwoMissedChecksAndClearsWhenItAnswers() {
        val client = Client()
        val store = RemoteBackgroundMonitor.Store(context)
        val told = mutableListOf<String?>()
        var stopped = false
        fun check() = runBlocking {
            RemoteBackgroundMonitor.runOnce(context, cancelled = { stopped && client.reads > 0 }, profiles = { saved },
                clientFor = { client }, locked = { false }, shown = { false }, notify = {}, connection = { _, label -> told += label })
        }
        assertTrue(store.set(profile.id, CompletionHandoff.clientBinding(profile)))
        client.down = true
        repeat(3) { check() }
        assertTrue("off unless chosen", told.isEmpty())
        client.down = false
        check()
        assertTrue(store.setAlerts(profile.id, RemoteBackgroundMonitor.Alerts(unreachable = true)))
        client.down = true
        check()
        assertTrue(told.isEmpty())
        client.reads = 0
        stopped = true
        check()
        assertEquals("a stopped check does not count", 1, entry().failures)
        stopped = false
        repeat(3) { check() }
        assertEquals(listOf<String?>("Seedbox"), told)
        client.down = false
        check()
        check()
        assertEquals(listOf("Seedbox", null), told)
        assertEquals(0, entry().failures)
    }

    @Test fun aClientThatCountsOnlyPerJobStillGetsATrafficHistory() {
        val client = Client()
        val store = RemoteBackgroundMonitor.Store(context)
        val history = RemoteTrafficHistory.Store(context)
        val binding = CompletionHandoff.clientBinding(profile)
        var clock = 1_000_000_000L
        val hour = 3_600_000L
        fun check(run: String, vararg jobs: Pair<String, Long?>) = runBlocking {
            clock += hour
            client.jobs = io.github.gamesbyian.chunks.rpc.ClientJobTraffic(run, jobs.toMap())
            RemoteBackgroundMonitor.runOnce(context, profiles = { saved }, clientFor = { client }, locked = { locked },
                shown = { unread }, notify = { notices += it }, now = { clock })
        }
        fun day() = RemoteTrafficHistory.report(history.samples(profile.id, binding), clock, 24 * hour)
        assertTrue(store.set(profile.id, binding) && store.setTraffic(profile.id, true))
        check("one", "a" to 50L, "b" to 10L)
        // A count found for the first time can come from an earlier run. A job that leaves takes nothing away.
        check("one", "a" to 90L, "c" to 400L)
        assertEquals(40L, day().uploaded)
        check("one", "c" to 405L, "d" to null)
        // A paused job has no count. It goes on from its last one; one never seen running starts where it is found.
        check("one", "c" to null, "d" to 7_000L)
        check("one", "c" to 415L, "d" to 7_001L)
        val before = day()
        assertEquals(listOf(56L, 4 * hour), listOf(before.uploaded, before.coveredMillis))
        assertEquals(0, before.resets)
        assertNull("the client does not report received bytes", before.downloaded)
        assertFalse("downloaded" in RemoteTrafficHistory.describe("Day", before))
        // Another run of the client: its numbers say nothing about the earlier ones.
        check("two", "c" to 900L)
        check("two", "c" to 901L)
        assertEquals(listOf(57L, 1L, 5 * hour), listOf(day().uploaded, day().resets.toLong(), day().coveredMillis))
        // A restart is a gap even when nothing had been counted yet.
        assertTrue(store.setTraffic(profile.id, false) && store.setTraffic(profile.id, true))
        check("three", "c" to 5L)
        check("four", "c" to 5L)
        assertEquals(listOf(0L, 1L, 0L), listOf(day().uploaded, day().resets.toLong(), day().coveredMillis))
        // An older per-job history counted progress as downloaded bytes, so it is not shown or continued.
        val prefs = context.getSharedPreferences("chunks_remote_traffic_history_v1", android.content.Context.MODE_PRIVATE)
        prefs.edit().putString(profile.id, """{"b":"$binding","s":[[${clock - hour},0,0,"SESSION"],[$clock,900,5,"SESSION"]],""" +
            """"j":{"r":"four","t":{"c":[900,5]}}}""").commit()
        assertTrue(history.samples(profile.id, binding).isEmpty())
        check("four", "c" to 9L)
        check("four", "c" to 11L)
        assertEquals(listOf<Long?>(null, 2L, hour), day().let { listOf(it.downloaded, it.uploaded, it.coveredMillis) })
        assertTrue(store.setTraffic(profile.id, false))
        assertTrue(history.samples(profile.id, binding).isEmpty())
    }

    @Test fun aTrafficHistoryIsKeptOnlyWhenChosenAndCountsOnlyUnbrokenRuns() {
        val client = Client()
        val store = RemoteBackgroundMonitor.Store(context)
        val history = RemoteTrafficHistory.Store(context)
        val binding = CompletionHandoff.clientBinding(profile)
        val session = io.github.gamesbyian.chunks.rpc.ClientTrafficTotals.Scope.SESSION
        var clock = 1_000_000_000L
        fun check(down: Long, up: Long) = runBlocking {
            client.totals = io.github.gamesbyian.chunks.rpc.ClientTrafficTotals(down, up, session)
            RemoteBackgroundMonitor.runOnce(context, profiles = { saved }, clientFor = { client }, locked = { locked },
                shown = { unread }, notify = { notices += it }, now = { clock })
        }
        assertFalse(store.setTraffic(profile.id, true))
        assertTrue(store.set(profile.id, binding))
        check(100, 10)
        assertTrue(history.samples(profile.id, binding).isEmpty())
        assertTrue(store.setTraffic(profile.id, true))
        val hour = 3_600_000L
        check(1_000, 100)
        clock += hour; check(3_000, 400)
        // A restart: the counter drops and that step is not counted.
        clock += hour; check(500, 50)
        clock += hour; check(1_500, 150)
        // A check that could not read the counters leaves a gap and nothing else.
        clock += hour; client.totals = null
        runBlocking { RemoteBackgroundMonitor.runOnce(context, profiles = { saved }, clientFor = { client }, now = { clock },
            locked = { false }, shown = { false }, notify = {}) }
        assertEquals(4, history.samples(profile.id, binding).size)
        val day = RemoteTrafficHistory.report(history.samples(profile.id, binding), clock, 24 * hour)
        assertEquals(3_000L, day.downloaded)
        assertEquals(400L, day.uploaded)
        assertEquals(2 * hour, day.coveredMillis)
        assertEquals(1, day.resets)
        val text = RemoteTrafficHistory.describe("Last 24 hours", day)
        assertTrue(text, text.startsWith("Last 24 hours: at least 2.9 KiB downloaded, at least 400 bytes uploaded."))
        assertTrue(text.contains("One client restart"))
        // A clock moved back keeps the history; a sample only lands once the choice is still on.
        val kept = history.samples(profile.id, binding)
        assertFalse(store.addTraffic(profile.id, binding, RemoteTrafficHistory.Sample(clock - 10 * hour, 1, 1, session)))
        assertEquals(kept, history.samples(profile.id, binding))
        assertFalse(store.addTraffic(profile.id, "other", RemoteTrafficHistory.Sample(clock + 1, 1, 1, session)))
        // Another account at the same saved id never sees these samples; a status update keeps the choice.
        assertTrue(history.samples(profile.id, "other").isEmpty())
        assertTrue(entry().traffic)
        // Turning the history off deletes it.
        assertTrue(store.setTraffic(profile.id, false))
        assertTrue(history.samples(profile.id, binding).isEmpty())
        assertFalse(store.addTraffic(profile.id, binding, RemoteTrafficHistory.Sample(clock + 1, 1, 1, session)))
        assertTrue(history.samples(profile.id, binding).isEmpty())
        assertTrue(store.setTraffic(profile.id, true))
        clock += hour; check(2_000, 200)
        assertEquals(1, history.samples(profile.id, binding).size)
        assertTrue(store.set(profile.id, null))
        assertTrue(history.samples(profile.id, binding).isEmpty())
    }

    @Test fun trafficWindowsCountOnlyCompleteIntervalsAndIgnoreFutureSamples() {
        val session = io.github.gamesbyian.chunks.rpc.ClientTrafficTotals.Scope.SESSION
        fun sample(at: Long, bytes: Long, run: Int = 0) =
            RemoteTrafficHistory.Sample(at, bytes, bytes, session, run)
        val samples = listOf(
            sample(10, 20), sample(35, 180), sample(30, 100), sample(40, 200, 1), sample(51, 999, 1)
        )
        val short = RemoteTrafficHistory.Report(80, 80, 5, 20, 1, session)
        val long = RemoteTrafficHistory.Report(160, 160, 25, 40, 1, session)
        assertEquals(listOf(long, short, long),
            RemoteTrafficHistory.reports(samples, now = 50, periodsMillis = listOf(40, 20, 40)))
    }

    /** Live qBittorrent (CHUNKS_INTEROP_QBITTORRENT_*) and Deluge (CHUNKS_INTEROP_DELUGE_URL/PASS) counters through the production clients. */
    @Test fun liveClientsReportTheirOwnSessionCounters() = runBlocking {
        val qb = System.getenv("CHUNKS_INTEROP_QBITTORRENT_URL").orEmpty()
        val deluge = System.getenv("CHUNKS_INTEROP_DELUGE_URL").orEmpty()
        org.junit.Assume.assumeTrue(qb.isNotEmpty() || deluge.isNotEmpty())
        if (qb.isNotEmpty()) {
            val totals = requireNotNull(io.github.gamesbyian.chunks.rpc.QBittorrentClient(RemoteCredentials(qb,
                System.getenv("CHUNKS_INTEROP_QBITTORRENT_USER").orEmpty(), System.getenv("CHUNKS_INTEROP_QBITTORRENT_PASS").orEmpty())).trafficTotals())
            assertEquals(io.github.gamesbyian.chunks.rpc.ClientTrafficTotals.Scope.SESSION, totals.scope)
            println("qBittorrent session totals: ${totals.downloadedBytes} down, ${totals.uploadedBytes} up")
        }
        if (deluge.isNotEmpty()) {
            val credentials = RemoteCredentials(deluge, "", System.getenv("CHUNKS_INTEROP_DELUGE_PASS").orEmpty())
            val daemon = io.github.gamesbyian.chunks.rpc.DelugeReadOnlyRpc(credentials, "unselected").registeredDaemonIds().single()
            val totals = requireNotNull(io.github.gamesbyian.chunks.rpc.RemoteTorrentClients.create(RemoteBackendKind.DELUGE,
                credentials, daemon).trafficTotals())
            assertEquals(io.github.gamesbyian.chunks.rpc.ClientTrafficTotals.Scope.SESSION, totals.scope)
            println("Deluge session totals: ${totals.downloadedBytes} down, ${totals.uploadedBytes} up")
        }
    }

    @Test fun anUnreachableChangedOrLockedClientIsReportedAndNotRead() {
        val client = Client()
        assertTrue(RemoteBackgroundMonitor.Store(context).set(profile.id, CompletionHandoff.clientBinding(profile)))
        client.down = true
        run(client)
        assertEquals("The last background check could not reach this client.", entry().problem)
        assertEquals(0L, entry().lastSuccessMillis)
        client.down = false
        run(client)
        assertNull(entry().problem)
        val reads = client.reads
        locked = true
        run(client)
        assertTrue(entry().problem!!.contains("transfer lock"))
        locked = false
        // The same saved ID with other details: its identity no longer matches, so it is not read.
        saved = listOf(profile.copy(credentials = RemoteCredentials("https://other.example/", "user", "pass")))
        run(client)
        assertTrue(entry().problem!!.contains("no longer verified"))
        assertEquals(reads, client.reads)
        // A forgotten client loses its choice and the job is cancelled.
        saved = emptyList()
        run(client)
        assertTrue(RemoteBackgroundMonitor.Store(context).entries().isEmpty())
        assertNull(context.getSystemService(android.app.job.JobScheduler::class.java).getPendingJob(RemoteBackgroundMonitor.JOB_ID))
        // An unreadable store is not rewritten by a toggle or a check.
        context.getSharedPreferences("chunks_remote_background_monitor_v1", 0).edit().putString("entries", "[{}]").commit()
        assertFalse(RemoteBackgroundMonitor.Store(context).set(profile.id, CompletionHandoff.clientBinding(profile)))
        assertTrue(run(client).isEmpty())
        assertTrue(RemoteBackgroundMonitor.Store(context).reset())
    }

    @Test fun backgroundAutomationRunsOnlyWithItsOwnConsentAndStopsWhenThatConsentEnds() {
        val client = Client()
        val calls = mutableListOf<String>()
        var revokeDuring = false
        fun go() = runBlocking {
            RemoteBackgroundMonitor.runOnce(context, profiles = { saved }, clientFor = { client }, locked = { locked },
                shown = { false }, notify = {}, automate = { p, _, owner ->
                    calls += p.id
                    if (revokeDuring) RemoteBackgroundMonitor.Store(context).setAutomation(p.id, false)
                    assertEquals(!revokeDuring, owner())
                    // A write under the fence is refused once the consent is gone.
                    if (revokeDuring) try {
                        io.github.gamesbyian.chunks.rpc.RemoteWriteOwnerFence.check()
                        fail("fence must refuse")
                    } catch (_: kotlinx.coroutines.CancellationException) { calls += "fenced" }
                })
        }
        assertTrue(RemoteBackgroundMonitor.Store(context).set(profile.id, CompletionHandoff.clientBinding(profile)))
        go()
        assertTrue(calls.isEmpty())
        assertFalse(RemoteBackgroundMonitor.Store(context).setAutomation("unknown", true))
        assertTrue(RemoteBackgroundMonitor.Store(context).setAutomation(profile.id, true))
        go()
        assertEquals(listOf(profile.id), calls)
        locked = true
        go()
        assertEquals(1, calls.size)
        locked = false
        revokeDuring = true
        go()
        assertEquals(listOf(profile.id, profile.id, "fenced"), calls)
        assertFalse(entry().automation)
        go()
        assertEquals(3, calls.size)
        assertTrue(RemoteBackgroundMonitor.Store(context).setAutomation(profile.id, true))
        revokeDuring = false
        // The foreground pass for this client holds the gate: the background never overlaps it.
        requireNotNull(AutomationGate.tryAcquire(profile.id)).use { go() }
        assertEquals(3, calls.size)
        // A saved client edited during the pass is not automated with the old reading.
        runBlocking {
            var reads = 0
            RemoteBackgroundMonitor.runOnce(context, profiles = { if (reads++ == 0) saved else saved.map { it.copy(label = "edited") } },
                clientFor = { client }, locked = { false }, shown = { false }, notify = {}, automate = { p, _, _ -> calls += p.id })
        }
        assertEquals(3, calls.size)
        // An observation saved after the switch changed keeps the switch as the person left it.
        val before = entry()
        assertTrue(RemoteBackgroundMonitor.Store(context).setAutomation(profile.id, false))
        assertTrue(RemoteBackgroundMonitor.Store(context).update(before, before.copy(summary = "later")))
        assertEquals("later", entry().summary)
        assertFalse(entry().automation)
    }

    @Test fun anUnreadableRosterKeepsTheChoiceWhileAForgottenClientLosesIt() {
        val store = RemoteBackgroundMonitor.Store(context)
        assertTrue(store.set(profile.id, CompletionHandoff.clientBinding(profile)) && store.setTraffic(profile.id, true))
        fun go(readable: Boolean) = runBlocking {
            RemoteBackgroundMonitor.runOnce(context, profiles = { failed -> if (!readable) failed(); emptyList() },
                clientFor = { error("nothing is read") })
        }
        go(readable = false)
        assertTrue(entry().traffic)
        assertEquals("The saved login could not be read.", entry().problem)
        go(readable = true)
        assertTrue(store.entries().isEmpty())
    }

    @Test fun chosenPhoneConditionsHoldOnlyThisClientsAutomationAndStopItMidway() {
        val client = Client()
        val store = RemoteBackgroundMonitor.Store(context)
        var device = DeviceTransferConditions(wifi = false, unmetered = false, charging = true, batteryPercent = 50)
        var ran = 0
        fun go(during: () -> Unit = {}) = runBlocking {
            RemoteBackgroundMonitor.runOnce(context, profiles = { saved }, clientFor = { client }, locked = { false },
                shown = { false }, notify = { notices += it }, phone = { device }, automate = { _, _, owner ->
                    ran++
                    assertTrue(owner())
                    during()
                    assertEquals(device.charging == true, owner())
                })
        }
        assertFalse(store.setPhone(profile.id, true, true))
        assertTrue(store.set(profile.id, CompletionHandoff.clientBinding(profile)) && store.setAutomation(profile.id, true))
        go()
        assertEquals("the device's state is never assumed to matter", 1, ran)
        assertTrue(store.setPhone(profile.id, unmetered = true, charging = true))
        client.put(1)
        go()
        assertEquals(1, ran)
        assertEquals("an unmetered connection", entry().waitingFor)
        assertEquals("monitoring itself goes on", 1, notices.single().completed)
        device = device.copy(unmetered = null)
        go()
        assertEquals("an unknown state waits", 1, ran)
        device = device.copy(unmetered = true)
        go { device = device.copy(charging = false) }
        assertEquals(2, ran)
        assertNull(entry().waitingFor)
        device = device.copy(charging = false)
        go()
        assertEquals("charging", entry().waitingFor)
        // A result saved after the person changed the conditions is kept, with their choice.
        val before = entry()
        assertTrue(store.setPhone(profile.id, false, false))
        assertTrue(store.update(before, before.copy(summary = "later")))
        assertFalse(entry().phone.enabled)
        assertEquals("later", entry().summary)
        assertNull(entry().waitingFor)
    }

    @Test fun theJobIsScheduledOnlyWhileAClientIsEnabledAndSurvivesARestart() {
        val scheduler = context.getSystemService(android.app.job.JobScheduler::class.java)
        assertTrue(RemoteBackgroundMonitor.sync(context))
        assertNull(scheduler.getPendingJob(RemoteBackgroundMonitor.JOB_ID))
        assertTrue(RemoteBackgroundMonitor.Store(context).set(profile.id, CompletionHandoff.clientBinding(profile)))
        assertTrue(RemoteBackgroundMonitor.sync(context))
        val job = requireNotNull(scheduler.getPendingJob(RemoteBackgroundMonitor.JOB_ID))
        assertTrue(job.isPersisted && job.isPeriodic && job.intervalMillis == RemoteBackgroundMonitor.INTERVAL_MS)
        assertTrue(RemoteBackgroundMonitor.Store(context).set(profile.id, null))
        assertTrue(RemoteBackgroundMonitor.sync(context))
        assertNull(scheduler.getPendingJob(RemoteBackgroundMonitor.JOB_ID))
    }

    /** qBittorrent from CHUNKS_INTEROP_QBITTORRENT_URL/USER/PASS saving to CHUNKS_INTEROP_QBITTORRENT_SAVE. */
    @Test fun liveQBittorrentBackgroundCheckReportsANewCompletion() = runBlocking {
        val url = System.getenv("CHUNKS_INTEROP_QBITTORRENT_URL").orEmpty()
        val save = System.getenv("CHUNKS_INTEROP_QBITTORRENT_SAVE").orEmpty()
        org.junit.Assume.assumeTrue(url.isNotEmpty() && save.startsWith("/"))
        val user = System.getenv("CHUNKS_INTEROP_QBITTORRENT_USER").orEmpty()
        val live = saved(url, user).copy(credentials = RemoteCredentials(url, user,
            System.getenv("CHUNKS_INTEROP_QBITTORRENT_PASS").orEmpty()))
        assertTrue(RemoteBackgroundMonitor.Store(context).set(live.id, CompletionHandoff.clientBinding(live)))
        fun check() = runBlocking { RemoteBackgroundMonitor.runOnce(context, profiles = { listOf(live) }, locked = { false },
            shown = { false }, notify = { notices += it }) }
        check()
        assertNull(entry().problem)
        val client = io.github.gamesbyian.chunks.rpc.QBittorrentClient(live.credentials)
        val ops = io.github.gamesbyian.chunks.rpc.ClientOperations(client, 40, 500)
        val name = "chunks-monitor-" + System.nanoTime().toString(36)
        val bytes = ByteArray(40_000).also(java.security.SecureRandom()::nextBytes)
        val dir = java.io.File(save, name).apply { mkdirs() }
        java.io.File(dir, "x.bin").writeBytes(bytes)
        val built = io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder.build(
            io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder.Request(name,
                listOf(io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder.Entry(listOf("x.bin"), bytes.size.toLong()) { bytes.inputStream() }),
                pieceLength = 16 * 1024))
        ops.add(io.github.gamesbyian.chunks.rpc.ClientAddRequest(
            io.github.gamesbyian.chunks.rpc.ClientAddSource.TorrentFile(built.torrent), null, startNow = false))
        try {
            client.recheck(built.infoHashV1)
            repeat(40) {
                val row = client.torrent(built.infoHashV1)
                if (row != null && CompletionHandoff.complete(row, client.kind)) return@repeat
                kotlinx.coroutines.delay(250)
            }
            check()
            assertEquals(1, notices.single().completed)
            println("PROBE monitor ${entry().summary} notice=${RemoteBackgroundMonitor.notice(notices.single())}")
        } finally {
            println("PROBE remove ${ops.remove(built.infoHashV1, deleteData = true)::class.simpleName}")
            dir.deleteRecursively()
        }
    }

    private fun aria(endpoint: String, secret: String = "secret") = RememberedRemoteProtocolProfiles.Profile(
        io.github.gamesbyian.chunks.model.RemoteBackendIdentity.of(RemoteBackendKind.ARIA2, endpoint, "", null).value,
        RemoteBackendKind.ARIA2, "aria2", RemoteCredentials(endpoint, "", secret), null, 1000L)

    @Test fun aria2IsObservedReadOnlyAndOnlyItsHandoffsAreAutomated() {
        val ariaProfile = aria("https://aria.example/jsonrpc")
        assertTrue(RemoteBackgroundMonitor.eligible(ariaProfile))
        assertFalse(RemoteBackgroundMonitor.automatable(ariaProfile))
        assertFalse(RemoteBackgroundMonitor.eligible(ariaProfile.copy(delugeDaemonHostId = "x")))
        saved = listOf(ariaProfile)
        fun obs(n: Int, ppm: Int, error: Boolean = false) = io.github.gamesbyian.chunks.model.UnifiedTransferObservation(
            io.github.gamesbyian.chunks.model.UnifiedTransferKey.of(io.github.gamesbyian.chunks.model.EnvironmentId(ariaProfile.id), h(n)),
            "n$n", "n$n", 10, ppm, true, 0, 0, 0, hasError = error, reportedSaveFolder = "/dl")
        var seen = listOf(obs(1, 500_000))
        val automated = mutableListOf<String>()
        fun list(p: RememberedRemoteProtocolProfiles.Profile,
                 read: suspend () -> List<io.github.gamesbyian.chunks.model.UnifiedTransferObservation>): TorrentClient {
            assertEquals(RemoteBackendKind.ARIA2, p.backend)
            return io.github.gamesbyian.chunks.media.InventoryReadClient(TorrentClientKind.ARIA2, read = read)
        }
        fun go() = runBlocking {
            RemoteBackgroundMonitor.runOnce(context, profiles = { saved }, clientFor = { p -> list(p) { seen } }, locked = { false }, shown = { false }, notify = { notices += it },
                automate = { p, c, _ ->
                    assertTrue(c is io.github.gamesbyian.chunks.media.InventoryReadClient)
                    assertTrue(runCatching { c.add(io.github.gamesbyian.chunks.rpc.ClientAddRequest(
                        io.github.gamesbyian.chunks.rpc.ClientAddSource.Magnet("magnet:?xt=urn:btih:${h(9)}"), null, false)) }.isFailure)
                    automated += p.id
                })
        }
        assertTrue(RemoteBackgroundMonitor.Store(context).set(ariaProfile.id, CompletionHandoff.clientBinding(ariaProfile)))
        assertTrue(RemoteBackgroundMonitor.Store(context).setAutomation(ariaProfile.id, true))
        go()
        assertTrue(notices.isEmpty())
        seen = listOf(obs(1, 1_000_000), obs(2, 300_000, error = true))
        go()
        assertEquals(1, notices.single().completed)
        assertEquals(1, notices.single().errors)
        assertEquals("2 transfers, 1 complete, 1 with errors", entry().summary)
        // The automation step gets a list-only client for aria2, never a command client.
        assertEquals(listOf(ariaProfile.id, ariaProfile.id), automated)
        // A client's own read deadline marks it unreachable and the check goes on to the next client.
        val typed = saved("https://other.example/")
        assertTrue(RemoteBackgroundMonitor.Store(context).set(typed.id, CompletionHandoff.clientBinding(typed)))
        saved = listOf(ariaProfile, typed)
        val other = Client()
        runBlocking {
            RemoteBackgroundMonitor.runOnce(context, profiles = { saved }, clientFor = { p -> if (p.id == typed.id) other else
                    list(p) { kotlinx.coroutines.withTimeout(1) { kotlinx.coroutines.delay(1_000) }; seen } },
                locked = { false }, shown = { false }, notify = { notices += it })
        }
        assertEquals("The last background check could not reach this client.",
            RemoteBackgroundMonitor.Store(context).entries().first { it.profileId == ariaProfile.id }.problem)
        assertEquals(1, other.reads)
    }

    /** The production reader against an authenticated rTorrent endpoint: reads only, private metadata downloads left out. */
    @Test fun rtorrentIsMonitoredFromItsWholeSessionWithItsOwnTotalCounters() = runBlocking {
        var hidden = 0
        var challenge = true
        var done = 5L
        var counters = 1_000L to 100L
        var failed = 0L
        val seen = java.util.Collections.synchronizedSet(LinkedHashSet<String>())
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        fun xml(value: Any): String = when (value) {
            is Long -> "<value><i8>$value</i8></value>"
            is List<*> -> value.joinToString("", "<value><array><data>", "</data></array></value>") { xml(it!!) }
            else -> "<value><string>$value</string></value>"
        }
        server.createContext("/RPC2") { exchange ->
            val request = exchange.requestBody.bufferedReader().readText()
            val method = Regex("<methodName>([^<]+)</methodName>").find(request)!!.groupValues[1]
            if (challenge && exchange.requestHeaders.getFirst("Authorization") == null) {
                exchange.responseHeaders.add("WWW-Authenticate", "Basic realm=\"Fixture\"")
                exchange.sendResponseHeaders(401, -1); exchange.close(); return@createContext
            }
            seen += method
            fun row(n: Int, size: Long, completed: Long, meta: Long, failed: Long = 0) =
                listOf(h(n), "private name $n", size, completed, 1L, "/dl", 0L, 0L, 0L, meta, failed, 0L, 0L, 0L, 0L, 0L, 0L, "", 0L, "")
            val body = "<methodResponse><params><param>" + xml(when (method) {
                "view.size_not_visible" -> hidden.toLong()
                // A magnet still fetching metadata reports a small finished size.
                "d.multicall2" -> listOf(row(1, 10, 10, 0, failed), row(2, 10, done, 0), row(3, 1, 1, 1))
                "system.multicall" -> listOf(listOf(counters.first), listOf(counters.second))
                else -> error("unexpected $method")
            }) + "</param></params></methodResponse>"
            exchange.sendResponseHeaders(200, body.toByteArray().size.toLong())
            exchange.responseBody.use { it.write(body.toByteArray()) }
        }
        server.start()
        try {
            val endpoint = "http://127.0.0.1:${server.address.port}/RPC2"
            val rt = RememberedRemoteProtocolProfiles.Profile(RememberedRemoteProfileRoster.identityOf(endpoint, "user"),
                RemoteBackendKind.RTORRENT, "Seedbox", RemoteCredentials(endpoint, "user", "pass"), null, 1000L)
            assertTrue(RemoteBackgroundMonitor.eligible(rt))
            assertFalse("an unusable address is skipped, not thrown", RemoteBackgroundMonitor.eligible(
                rt.copy(credentials = RemoteCredentials("http://seedbox.example/RPC2?x=1", "user", "pass"))))
            assertFalse("never verified, never read", RemoteBackgroundMonitor.eligible(rt.copy(lastVerifiedAtMillis = 0)))
            val store = RemoteBackgroundMonitor.Store(context)
            val binding = CompletionHandoff.clientBinding(rt)
            assertTrue(store.set(rt.id, binding) && store.setTraffic(rt.id, true) && store.setAutomation(rt.id, true))
            var clock = 1_000_000_000L
            val automated = mutableListOf<String>()
            assertTrue("handoffs, but no feed intake", RemoteBackgroundMonitor.handsOff(rt) && !RemoteBackgroundMonitor.automatable(rt))
            suspend fun check() = RemoteBackgroundMonitor.runOnce(context, profiles = { listOf(rt) }, now = { clock },
                shown = { false }, notify = { notices += it }, automate = { p, _, _ -> automated += p.id })
            check()
            assertEquals("2 transfers, 1 complete, 0 with a failed file check", entry().summary)
            assertTrue(notices.isEmpty())
            done = 10; clock += 1_800_000; counters = 5_000L to 700L
            check()
            assertEquals(1, notices.single().completed)
            assertEquals(listOf(rt.id, rt.id), automated)
            // The one error rTorrent lists: a started transfer whose file check could not finish.
            failed = 1; clock += 1_800_000
            check()
            assertEquals(1, notices.last().errors)
            assertTrue(entry().summary, entry().summary!!.endsWith("1 with a failed file check"))
            failed = 0; notices.subList(1, notices.size).clear(); automated.removeAt(automated.lastIndex)
            val report = RemoteTrafficHistory.report(RemoteTrafficHistory.Store(context).samples(rt.id, binding), clock, 86_400_000)
            assertEquals(4_000L to 600L, report.downloaded to report.uploaded)
            assertEquals(setOf("view.size_not_visible", "d.multicall2", "system.multicall"), seen.toSet())
            // The person's lock for this exact account applies in the background too.
            val scope = io.github.gamesbyian.chunks.privacy.RemoteTransferPrivacyScope.fromAccount(endpoint, "user")!!
            val privacy = io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore(context)
            assertTrue(privacy.setMode(scope, io.github.gamesbyian.chunks.privacy.TransferLockMode.ONCE_PER_PROCESS, false))
            seen.clear(); check()
            assertTrue(entry().problem!!.contains("transfer lock") && seen.isEmpty())
            assertTrue(privacy.setMode(scope, io.github.gamesbyian.chunks.privacy.TransferLockMode.NEVER, true))
            // A filtered session or a server that no longer asks for the login proves nothing.
            hidden = 1; check()
            assertEquals("The last background check could not reach this client.", entry().problem)
            hidden = 0; challenge = false; check()
            assertEquals("The last background check could not reach this client.", entry().problem)
            assertEquals(1, notices.size)
        } finally { server.stop(0) }
    }

    /** aria2 1.37.0 from CHUNKS_INTEROP_ARIA2_URL/SECRET downloading into CHUNKS_INTEROP_ARIA2_DIR. */
    @Test fun liveAria2BackgroundCheckReportsANewCompletion() = runBlocking {
        val url = System.getenv("CHUNKS_INTEROP_ARIA2_URL").orEmpty()
        val dir = System.getenv("CHUNKS_INTEROP_ARIA2_DIR").orEmpty()
        org.junit.Assume.assumeTrue(url.isNotEmpty() && dir.startsWith("/"))
        val secret = System.getenv("CHUNKS_INTEROP_ARIA2_SECRET").orEmpty()
        val live = aria(url, secret)
        saved = listOf(live)
        assertTrue(RemoteBackgroundMonitor.Store(context).set(live.id, CompletionHandoff.clientBinding(live)))
        fun check() = runBlocking { RemoteBackgroundMonitor.runOnce(context, profiles = { saved }, locked = { false },
            shown = { false }, notify = { notices += it }) }
        fun rpc(method: String, vararg params: Any): org.json.JSONObject {
            val body = org.json.JSONObject().put("jsonrpc", "2.0").put("id", "t").put("method", method)
                .put("params", org.json.JSONArray().put("token:$secret").apply { params.forEach { put(it) } })
            val connection = java.net.URL(url).openConnection() as java.net.HttpURLConnection
            connection.requestMethod = "POST"; connection.doOutput = true
            connection.outputStream.use { it.write(body.toString().toByteArray()) }
            // aria2 answers a JSON-RPC error with HTTP 400 and the error object in the body.
            val stream = if (connection.responseCode >= 400) connection.errorStream else connection.inputStream
            return org.json.JSONObject(stream.use { it.readBytes().decodeToString() })
        }
        check()
        assertNull(entry().problem)
        val name = "chunks-aria-monitor-" + System.nanoTime().toString(36)
        val bytes = ByteArray(40_000).also(java.security.SecureRandom()::nextBytes)
        val folder = java.io.File(dir, name).apply { mkdirs() }
        java.io.File(folder, "x.bin").writeBytes(bytes)
        val built = io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder.build(
            io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder.Request(name,
                listOf(io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder.Entry(listOf("x.bin"), bytes.size.toLong()) { bytes.inputStream() }),
                pieceLength = 16 * 1024))
        val gid = rpc("aria2.addTorrent", android.util.Base64.encodeToString(built.torrent, android.util.Base64.NO_WRAP),
            org.json.JSONArray(), org.json.JSONObject().put("check-integrity", "true").put("dir", dir)).getString("result")
        try {
            repeat(40) {
                val status = rpc("aria2.tellStatus", gid, org.json.JSONArray().put("completedLength").put("totalLength"))
                    .getJSONObject("result")
                if (status.getString("totalLength") != "0" && status.getString("completedLength") == status.getString("totalLength")) return@repeat
                kotlinx.coroutines.delay(250)
            }
            check()
            assertNull(entry().problem)
            assertEquals(1, notices.single().completed)
            println("PROBE aria2 monitor ${entry().summary} notice=${RemoteBackgroundMonitor.notice(notices.single())}")
            check()
            assertEquals(1, notices.size)
        } finally {
            println("PROBE remove ${rpc("aria2.forceRemove", gid).optString("result")}")
            // Leave no finished result behind in the daemon's history.
            for (attempt in 0 until 20) { if (rpc("aria2.removeDownloadResult", gid).has("result")) break; kotlinx.coroutines.delay(100) }
            folder.deleteRecursively()
            // aria2 keeps a copy of uploaded metadata as <hash>.torrent in its folder.
            java.io.File(dir, "${built.infoHashV1}.torrent").delete()
        }
    }
}
