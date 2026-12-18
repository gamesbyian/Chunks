package io.github.gamesbyian.chunks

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
        var totals: io.github.gamesbyian.chunks.rpc.ClientTrafficTotals? = null
        override suspend fun trafficTotals() = totals
        override suspend fun session() = error("read-only")
        override suspend fun torrents(): List<ClientTorrent> { reads++; if (down) throw IOException("down"); return listed.values.toList() }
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
        val gate = AutomationGate.forProfile(profile.id)
        assertTrue(gate.tryLock())
        go()
        gate.unlock()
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
        fun go() = runBlocking {
            RemoteBackgroundMonitor.runOnce(context, profiles = { saved }, clientFor = { error("no typed client for aria2") },
                readOther = { seen }, locked = { false }, shown = { false }, notify = { notices += it },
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
            RemoteBackgroundMonitor.runOnce(context, profiles = { saved }, clientFor = { other },
                readOther = { kotlinx.coroutines.withTimeout(1) { kotlinx.coroutines.delay(1_000) }; seen },
                locked = { false }, shown = { false }, notify = { notices += it })
        }
        assertEquals("The last background check could not reach this client.",
            RemoteBackgroundMonitor.Store(context).entries().first { it.profileId == ariaProfile.id }.problem)
        assertEquals(1, other.reads)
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
