package io.github.gamesbyian.chunks.media

import io.github.gamesbyian.chunks.receiverEvent

import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.DeviceTransferConditions
import io.github.gamesbyian.chunks.LocalCompletionWatches
import io.github.gamesbyian.chunks.SealingKeys
import io.github.gamesbyian.chunks.ServiceHttp
import io.github.gamesbyian.chunks.ServiceRequestNotSent
import io.github.gamesbyian.chunks.media.CompletionHandoff.State
import io.github.gamesbyian.chunks.rpc.ClientRunState
import io.github.gamesbyian.chunks.rpc.ClientTorrent
import io.github.gamesbyian.chunks.rpc.TorrentClient
import java.io.IOException
import java.net.URI
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

private fun hash(n: Int) = "%040x".format(n)

@RunWith(RobolectricTestRunner::class)
class CompletionHandoffTest {
    private val context = ApplicationProvider.getApplicationContext<android.content.Context>()
    private val apiKey = "0123456789abcdef0123456789abcdef"
    private var now = 1_000_000L

    private class Keys(var broken: Boolean = false) : SealingKeys {
        private var key: SecretKey? = null
        override fun encryptionKey(): SecretKey {
            if (broken) throw IllegalStateException("keystore")
            return key ?: KeyGenerator.getInstance("AES").apply { init(256) }.generateKey().also { key = it }
        }
        override fun decryptionKey() = key
        override fun erase() { key = null }
    }

    /** A Sonarr that accepts copy-only scans and reports them completed. */
    private class Manager : ServiceHttp {
        val scans = mutableListOf<String>()
        var status = "completed"
        var alternatePath: String? = null
        var onCommand: () -> Unit = {}
        var onHealth: () -> Unit = {}
        var unreachable = false
        var loseReply = false
        var rejectPath: String? = null
        private fun command(id: Int) = JSONObject().put("id", id).put("name", "DownloadedEpisodesScan").put("status", status)
            .put("body", JSONObject().put("name", "DownloadedEpisodesScan").put("path", alternatePath ?: scans[id - 1]).put("importMode", "copy"))
            .toString().toByteArray()
        override fun get(uri: URI, headers: Map<String, String>): Pair<Int, ByteArray> {
            if (unreachable) throw ServiceRequestNotSent("Sonarr could not be reached")
            return when {
                uri.rawPath == "/api/v3/system/status" -> if (headers["X-Api-Key"] == null) 401 to ByteArray(0)
                    else 200 to JSONObject().put("appName", "Sonarr").put("version", "4.0.20.3014").toString().toByteArray()
                uri.rawPath == "/api/v3/health" -> { onHealth(); 200 to "[]".toByteArray() }
                uri.rawPath.startsWith("/api/v3/command/") -> { onCommand(); 200 to command(uri.rawPath.substringAfterLast('/').toInt()) }
                else -> 404 to ByteArray(0)
            }
        }
        override fun postJson(uri: URI, headers: Map<String, String>, body: ByteArray,
                             current: () -> Boolean): Pair<Int, ByteArray> {
            if (!current()) throw ServiceRequestNotSent("The handoff changed.")
            val json = JSONObject(body.decodeToString())
            check(json.getString("importMode") == "Copy")
            if (json.getString("path") == rejectPath) return 400 to ByteArray(0)
            scans += json.getString("path")
            if (loseReply) throw IOException("reset")
            return 201 to command(scans.size)
        }
    }

    private class Client(override val kind: io.github.gamesbyian.chunks.rpc.TorrentClientKind =
        io.github.gamesbyian.chunks.rpc.TorrentClientKind.QBITTORRENT) : TorrentClient {
        val listed = linkedMapOf<String, ClientTorrent>()
        override suspend fun session() = error("unused")
        override suspend fun torrents() = listed.values.toList()
        override suspend fun torrent(hash: String) = listed[hash]
        val fileLists = mutableMapOf<String, List<io.github.gamesbyian.chunks.rpc.ClientFile>>()
        override suspend fun files(hash: String) = fileLists[hash] ?: error("unused")
        override suspend fun add(request: io.github.gamesbyian.chunks.rpc.ClientAddRequest) = error("unused")
        override suspend fun setStarted(hash: String, started: Boolean) = error("unused")
        override suspend fun remove(hash: String, deleteData: Boolean) = error("unused")
        override suspend fun setFilePriorities(hash: String, priorities: Map<Int, io.github.gamesbyian.chunks.rpc.ClientFilePriority>) = error("unused")
        override suspend fun setLocation(hash: String, directory: String, moveData: Boolean) = error("unused")
        override suspend fun recheck(hash: String) = error("unused")
        val labelled = mutableMapOf<String, List<String>?>()
        override suspend fun labels(hash: String) = labelled.getOrDefault(hash, emptyList())?.let {
            listOf(io.github.gamesbyian.chunks.rpc.ClientLabelField("category", true, it, it)) }
        fun put(n: Int, done: Long = 100, state: ClientRunState = ClientRunState.SEEDING, dir: String = "/srv/dl") {
            listed[hash(n)] = ClientTorrent(hash(n), "Show $n", state, 100, done, 0, 0, dir)
        }
    }

    private lateinit var keys: Keys
    private lateinit var store: CompletionHandoff.Store
    private lateinit var manager: Manager
    private val rule = CompletionHandoff.Rule("rule-1", "client-1", "binding-1", MediaManagerKind.SONARR, "https://sonarr.example",
        "/srv/dl", "/data/complete")

    @Before fun setUp() {
        context.getSharedPreferences("chunks_completion_handoff_v1", 0).edit().clear().commit()
        keys = Keys()
        store = CompletionHandoff.Store(context, keys)
        manager = Manager()
        assertTrue(store.add(rule, apiKey))
    }

    private fun runner() = CompletionHandoff.Runner(store, { kind ->
        MediaManagerImport(kind, manager, MediaManagerImport.Receipts(), pollDelayMs = 0, polls = 2)
    }, clock = { now })

    private fun tick(client: Client) = runBlocking { runner().tick("client-1", "binding-1", { true }) { client } }

    @Test fun fullDispatchHistoryKeepsTheOldestHashAndRecoversEarlierUnconfirmedIds() {
        val owner = rule.id
        fun record(n: Int) = CompletionHandoff.Record(CompletionHandoff.recordKey(owner, hash(n)), owner,
            hash(n), State.UNCERTAIN, now)
        assertTrue(store.begin(record(6000)))
        assertTrue(store.sent(owner, hash(6000)))
        assertFalse(store.sent(owner, hash(1)))
        // Emulate the old rolling window: the receipt survived but the sent list lost its ID.
        val hashes = org.json.JSONArray((1..5000).map { hash(it) })
        val prefs = context.getSharedPreferences("chunks_completion_handoff_v1", 0)
        assertTrue(prefs.edit().putString("sent", org.json.JSONObject().put(owner, hashes).toString()).commit())
        assertTrue(store.sent(owner, hash(1)))
        assertTrue(store.sent(owner, hash(6000)))
        assertFalse(store.sent("other-owner", hash(6000)))
        assertTrue(store.sent(owner, "d".repeat(64), hash(6000)))
        assertFalse(store.sent(owner, "d".repeat(64), hash(6001)))
        assertEquals(setOf(owner), store.fullHistories())
        assertFalse(store.begin(record(6001)))
        assertTrue(store.clear(includeUnconfirmed = true))
        val reopened = CompletionHandoff.Store(context, keys)
        assertTrue(reopened.journal().isEmpty())
        assertTrue(reopened.sent(owner, hash(1)))
        assertTrue(reopened.sent(owner, hash(6000)))
        assertFalse(reopened.begin(record(6001)))
        assertEquals(0, runBlocking { runner().tick("client-1", "binding-1", { true }) { error("No client read") } })
        assertTrue(manager.scans.isEmpty())
    }

    @Test fun losingClientOwnershipDuringManagerChecksReleasesOnlyTheUnsentClaim() = runBlocking {
        val client = Client()
        val receipts = MediaManagerImport.Receipts()
        val handoff = CompletionHandoff.Runner(store, { kind ->
            MediaManagerImport(kind, manager, receipts, pollDelayMs = 0, polls = 2)
        }, clock = { now })
        var current = true
        suspend fun checkClient() = handoff.tick("client-1", "binding-1", { current }) { client }
        checkClient()
        client.put(6)
        manager.onHealth = { current = false }
        checkClient()
        assertFalse(current)
        assertTrue(manager.scans.isEmpty())
        assertTrue(store.journal().isEmpty())
        assertFalse(store.sent(rule.id, hash(6)))
        manager.onHealth = {}
        current = true
        checkClient()
        checkClient()
        assertEquals(listOf("/data/complete/Show 6"), manager.scans)
        assertEquals(State.COMPLETED, store.journal().single().state)
    }

    @Test fun recheckAcceptedCommandAfterReopenRequiresSameFolderRuleAndReceipt() = runBlocking {
        val client = Client()
        manager.status = "queued"
        suspend fun pass() = runner().tick("client-1", "binding-1", { true }) { client }
        assertEquals(0, pass())
        client.put(5)
        assertEquals(1, pass())
        store = CompletionHandoff.Store(context, keys)
        val saved = store.rules().single()
        val accepted = store.journal().single()
        assertEquals(State.ACCEPTED, accepted.state)
        assertNotNull(accepted.scanBinding)
        assertEquals(State.ACCEPTED, runner().recheck(saved, accepted) { true })
        manager.status = "completed"
        manager.alternatePath = "/data/complete/Show 6"
        assertNull(runner().recheck(saved, accepted) { true })
        manager.alternatePath = null
        assertNull(runner().recheck(saved, accepted.copy(commandId = 2)) { true })
        var current = true
        manager.onCommand = { current = false }
        assertNull(runner().recheck(saved, accepted) { current })
        assertEquals(accepted, store.journal().single())
        assertEquals(State.COMPLETED, runner().recheck(saved, accepted) { true })
        assertNull(runner().recheck(saved, accepted) { true })
        assertEquals(State.COMPLETED, CompletionHandoff.Store(context, keys).journal().single().state)
        assertEquals(0, pass())
        assertEquals(listOf("/data/complete/Show 5"), manager.scans)
    }

    @Test fun firstCheckRecordsCompleteJobsThenEachNewCompletionIsHandedOffOnce() {
        val client = Client()
        client.put(1)
        assertEquals(0, tick(client))
        assertTrue(manager.scans.isEmpty())
        // Still downloading, checking, and complete outside the mapped folder.
        client.put(2, done = 50, state = ClientRunState.DOWNLOADING)
        client.put(3, state = ClientRunState.CHECKING)
        client.put(4, dir = "/other")
        client.put(5)
        assertEquals(1, tick(client))
        assertEquals(listOf("/data/complete/Show 5"), manager.scans)
        assertEquals(State.COMPLETED, store.journal().single { it.hash == hash(5) }.state)
        assertEquals(State.UNMAPPED, store.journal().single { it.hash == hash(4) }.state)
        client.put(2)
        assertEquals(1, tick(client))
        assertEquals(0, tick(client))
        assertEquals(listOf("/data/complete/Show 5", "/data/complete/Show 2"), manager.scans)
        // Cleared records and a removed-then-re-added job never cause a resend.
        assertTrue(store.clear(includeUnconfirmed = true))
        client.listed.remove(hash(5))
        tick(client)
        client.put(5)
        assertEquals(0, tick(client))
        assertEquals(2, manager.scans.size)
    }

    /** O174: two v2 jobs whose digests share the 40 digits that a client lists them by are never one record. */
    @Test fun aV2JobIsRecordedByItsWholeIdentity() {
        val client = Client()
        fun v2(tail: String) = "ab".repeat(20) + tail.repeat(24)
        fun put(tail: String, v1: String? = null) {
            val identity = io.github.gamesbyian.chunks.model.TorrentIdentity(v1, v2(tail))
            client.put(1)
            val row = requireNotNull(client.listed.remove(hash(1)))
            val locator = "ab".repeat(20)
            client.listed[locator] = row.copy(hash = locator, reportedBep52 =
                io.github.gamesbyian.chunks.rpc.QBittorrentReportedIdentity(locator, identity, 10, "/srv/dl"))
        }
        tick(client)
        put("c")
        assertEquals(1, tick(client))
        assertEquals(v2("c"), store.journal().single().hash)
        assertEquals(0, tick(client))
        put("d", hash(9))
        assertEquals("another torrent under the same short name", 1, tick(client))
        assertEquals(io.github.gamesbyian.chunks.model.TorrentIdentity(hash(9), v2("d")).encode(),
            CompletionHandoff.Store(context, keys).journal().first().hash)
        // Records from before this change name such a job by its short name. It is still never sent again.
        assertTrue(store.begin(CompletionHandoff.Record(CompletionHandoff.recordKey(rule.id, "ab".repeat(20)), rule.id,
            "ab".repeat(20), State.UNCERTAIN, now)))
        put("e")
        assertEquals(0, tick(client))
    }

    @Test fun anAria2InventoryCompletionIsHandedOffOnceAndPendingMetadataIsIgnored() {
        val env = io.github.gamesbyian.chunks.model.EnvironmentId("aria")
        fun obs(n: Int, ppm: Int, started: Boolean = true, pending: Boolean? = null) = io.github.gamesbyian.chunks.model.UnifiedTransferObservation(
            io.github.gamesbyian.chunks.model.UnifiedTransferKey.of(env, hash(n)), "Show $n", "Show $n", 100, ppm, started, 0, 0, 0,
            metadataPending = pending, reportedSaveFolder = "/srv/dl")
        var rows = listOf(obs(1, 1_000_000))
        val client = InventoryReadClient(io.github.gamesbyian.chunks.rpc.TorrentClientKind.ARIA2) { rows }
        fun run() = runBlocking { runner().tick("client-1", "binding-1", { true }) { client } }
        assertEquals(0, run())
        // Downloading, waiting for metadata, then a paused complete job and a seeding one.
        rows = listOf(obs(1, 1_000_000), obs(2, 400_000), obs(3, 0, pending = true), obs(4, 1_000_000, started = false),
            obs(5, 1_000_000))
        assertEquals(2, run())
        assertEquals(listOf("/data/complete/Show 4", "/data/complete/Show 5"), manager.scans.sorted())
        assertEquals(0, run())
        assertTrue(runCatching { runBlocking { client.remove(hash(4), false) } }.isFailure)
    }

    @Test fun biglyBtCompletionsAreHandedOffFromItsReadOnlyInventoryAndTheLoopWatchesIt() {
        val methods = java.util.Collections.synchronizedSet(mutableSetOf<String>())
        val rows = java.util.concurrent.CopyOnWriteArrayList<JSONObject>()
        fun job(n: Int, left: Int) = JSONObject().put("hashString", hash(n)).put("id", n).put("name", "Show $n")
            .put("downloadDir", "/srv/dl").put("status", 6).put("metadataPercentComplete", 1.0).put("totalSize", 1024)
            .put("sizeWhenDone", 1024).put("leftUntilDone", left).put("rateDownload", 0).put("rateUpload", 0).put("error", 0)
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/transmission/rpc") { exchange ->
            val json = JSONObject(exchange.requestBody.readBytes().decodeToString().ifEmpty { "{}" })
            val status = when {
                exchange.requestHeaders.getFirst("Authorization") == null -> {
                    exchange.responseHeaders.add("WWW-Authenticate", "Basic realm=\"fixture\""); 401 }
                exchange.requestHeaders.getFirst("X-Transmission-Session-Id") == null -> {
                    exchange.responseHeaders.add("X-Transmission-Session-Id", "fixture-session"); 409 }
                else -> 200
            }
            val method = json.optString("method").also { methods += it }
            val arguments = if (method == "session-get") JSONObject("""{"biglybt-version":"4.2.0.0","version":"1.3.3","rpc-version":17,"az-rpc-version":8}""")
                else JSONObject().put("torrents", org.json.JSONArray(rows.toList()))
            val body = if (status != 200) ByteArray(0) else
                JSONObject().put("result", "success").put("tag", json.opt("tag")).put("arguments", arguments).toString().toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(status, if (body.isEmpty()) -1 else body.size.toLong())
            if (body.isNotEmpty()) exchange.responseBody.use { it.write(body) }
            exchange.close()
        }
        server.start()
        try {
            val credentials = io.github.gamesbyian.chunks.rpc.RemoteCredentials(
                "http://127.0.0.1:${server.address.port}/transmission/rpc", "fixture", "disposable")
            val kind = io.github.gamesbyian.chunks.model.RemoteBackendKind.BIGLYBT
            val profile = io.github.gamesbyian.chunks.RememberedRemoteProtocolProfiles.Profile(
                io.github.gamesbyian.chunks.model.RemoteBackendIdentity.of(kind, credentials.endpoint, credentials.username, null).value,
                kind, "Bigly", credentials, null, 1)
            assertTrue(io.github.gamesbyian.chunks.RemoteBackgroundMonitor.handsOff(profile))
            fun pass() = runBlocking { runner().tick("client-1", "binding-1", { true }) {
                io.github.gamesbyian.chunks.RemoteBackgroundMonitor.reader(profile) } }
            rows += job(1, 0)
            rows += job(2, 512)
            assertEquals("finished before the rule", 0, pass())
            rows[1] = job(2, 0)
            assertEquals(1, pass())
            assertEquals(listOf("/data/complete/Show 2"), manager.scans)
            assertEquals(0, pass())

            // The app's own loop reads the saved client although it has no operations or policies.
            assertTrue(store.add(rule.copy(id = "loop", profileId = profile.id, clientBinding = CompletionHandoff.clientBinding(profile)), apiKey))
            fun known() = store.rules().single { it.id == "loop" }.known
            val live = io.github.gamesbyian.chunks.CombinedReadOnlyProtocolProfile(profile.id, kind, "Bigly", 1) { error("unused") }
            var allowed = false
            val host = object : io.github.gamesbyian.chunks.ProtocolPolicyHost {
                override fun savedProfile(id: String) = profile.takeIf { it.id == id }
                override fun transientProfile() = null
                override val connectInFlight = false
                override fun mayRun() = allowed
            }
            suspend fun loop(millis: Long, done: () -> Boolean) = kotlinx.coroutines.withTimeoutOrNull(millis) {
                val job = launch(kotlinx.coroutines.Dispatchers.IO) {
                    io.github.gamesbyian.chunks.runProtocolPolicyLoop(context, host, listOf(live), mapOf(profile.id to profile), null, 50)
                }
                try { while (!done()) kotlinx.coroutines.delay(50) } finally { job.cancel() }
                true
            }
            runBlocking {
                loop(500) { known() != null }
                assertNull("nothing runs while the app may not act", known())
                allowed = true
                assertEquals(true, loop(10_000) { known() != null })
            }
            assertEquals(setOf(hash(1), hash(2)), known()?.toSet())
            assertEquals(setOf("session-get", "torrent-get"), methods - "")
        } finally { server.stop(0) }
    }

    @Test fun rTorrentPayloadsAreFoundByAnExactReadOfEachNewCompletion() {
        val listed = Client(io.github.gamesbyian.chunks.rpc.TorrentClientKind.RTORRENT)
        val exact = mutableMapOf<String, ClientTorrent>()
        val reads = mutableListOf<String>()
        var down = false
        val client = object : TorrentClient by listed {
            override suspend fun torrent(hash: String): ClientTorrent? {
                reads += hash
                if (down) throw IOException("reset")
                return exact[hash]
            }
        }
        fun pass() = runBlocking { runner().tick("client-1", "binding-1", { true }) { client } }
        fun job(n: Int, listedFolder: String, parent: String = listedFolder, files: List<String> = listOf("a", "b")) {
            listed.put(n, dir = listedFolder)
            exact[hash(n)] = listed.listed.getValue(hash(n)).copy(downloadDirectory = parent)
            listed.fileLists[hash(n)] = files.mapIndexed { i, path -> io.github.gamesbyian.chunks.rpc.ClientFile(i, path, 1, null,
                io.github.gamesbyian.chunks.rpc.ClientFilePriority.NORMAL) }
        }
        pass()
        job(1, "/srv/dl/tv/Show 1", "/srv/dl/tv")
        job(2, "/srv/dl", files = listOf("Show 2"))
        job(3, "/srv/dl/renamed")
        job(4, "/srv/dlx")
        down = true
        assertEquals("nothing is guessed while the client is silent", 0, pass())
        assertTrue(manager.scans.isEmpty() && store.journal().isEmpty())
        down = false; reads.clear()
        assertEquals(2, pass())
        assertEquals(listOf("/data/complete/tv/Show 1", "/data/complete/Show 2"), manager.scans)
        assertEquals("two handoffs at a time", 0, pass())
        assertEquals(setOf(hash(3), hash(4)), store.journal().filter { it.state == State.UNMAPPED }.map { it.hash }.toSet())
        assertFalse("a folder outside the root needs no read", hash(4) in reads)
        // Moved between the list and the exact read: the next check sees one consistent place.
        job(5, "/srv/dl/old/Show 5", "/srv/dl/new")
        assertEquals(0, pass())
        job(5, "/srv/dl/new/Show 5", "/srv/dl/new")
        assertEquals(1, pass())
        assertEquals("/data/complete/new/Show 5", manager.scans.last())
        assertEquals(0, pass())
    }

    /** rTorrent from CHUNKS_INTEROP_RTORRENT_URL/USER/PASS with its payload folder on this machine. */
    @Test fun liveRTorrentCompletionsAreHandedOffOnce() = runBlocking {
        fun env(name: String) = System.getenv("CHUNKS_INTEROP_RTORRENT_$name").orEmpty()
        val save = env("PAYLOAD_DIR").takeIf { it.isNotEmpty() }?.let { java.io.File(it).canonicalPath }.orEmpty()
        org.junit.Assume.assumeTrue(env("URL").isNotEmpty() && save.startsWith("/"))
        val credentials = io.github.gamesbyian.chunks.rpc.RemoteCredentials(env("URL"), env("USER"), env("PASS"))
        val adapter = io.github.gamesbyian.chunks.rpc.RTorrentClientAdapter(io.github.gamesbyian.chunks.rpc.RTorrentRemote(credentials))
        val ops = io.github.gamesbyian.chunks.rpc.ClientOperations(adapter, 60, 500)
        ops.session()
        val profile = io.github.gamesbyian.chunks.RememberedRemoteProtocolProfiles.Profile(
            io.github.gamesbyian.chunks.model.EnvironmentSnapshots.serverId(credentials.endpoint, credentials.username).value,
            io.github.gamesbyian.chunks.model.RemoteBackendKind.RTORRENT, "Live", credentials, null, 1)
        assertTrue(store.remove(rule.id) && store.add(rule.copy(id = "live", clientRoot = save), apiKey))
        fun pass() = runBlocking { runner().tick("client-1", "binding-1", { true }) {
            io.github.gamesbyian.chunks.RemoteBackgroundMonitor.reader(profile) } }
        assertEquals(0, pass())
        val stamp = "chunks-handoff-" + System.nanoTime().toString(36)
        val made = mutableListOf<Pair<String, java.io.File>>()
        try {
            for (folder in listOf(true, false)) {
                val name = if (folder) "$stamp-set" else "$stamp.bin"
                val bytes = ByteArray(40_000).also(java.security.SecureRandom()::nextBytes)
                val target = java.io.File(save, name)
                (if (folder) java.io.File(target.apply { mkdirs() }, "x.bin") else target).writeBytes(bytes)
                val built = io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder.build(
                    io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder.Request(name,
                        listOf(io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder.Entry(
                            listOf(if (folder) "x.bin" else name), bytes.size.toLong()) { bytes.inputStream() }),
                        trackerTiers = listOf(listOf(System.getenv("CHUNKS_INTEROP_TRACKER") ?: "http://127.0.0.1:16969/announce")),
                        pieceLength = 16 * 1024))
                made += built.infoHashV1 to target
                assertFalse(ops.add(io.github.gamesbyian.chunks.rpc.ClientAddRequest(
                    io.github.gamesbyian.chunks.rpc.ClientAddSource.TorrentFile(built.torrent), save, startNow = true)) is io.github.gamesbyian.chunks.rpc.ClientOperationOutcome.Refused)
                repeat(80) { if (adapter.torrent(built.infoHashV1)?.runState != ClientRunState.SEEDING) kotlinx.coroutines.delay(250) }
            }
            assertEquals(2, pass())
            assertEquals(made.map { "/data/complete/" + it.second.name }.toSet(), manager.scans.toSet())
            assertEquals(0, pass())
            // The foreground loop finds the saved client that is this exact connection, and only that one.
            val remote = io.github.gamesbyian.chunks.rpc.RTorrentRemote(credentials)
            assertTrue(store.add(rule.copy(id = "loop", profileId = profile.id, clientRoot = save,
                clientBinding = CompletionHandoff.clientBinding(profile)), apiKey))
            fun loopKnown() = store.rules().single { it.id == "loop" }.known
            io.github.gamesbyian.chunks.handOffCompletions(context, remote, { false }) { listOf(profile) }
            io.github.gamesbyian.chunks.handOffCompletions(context, remote, { true }) { emptyList() }
            assertNull(loopKnown())
            io.github.gamesbyian.chunks.handOffCompletions(context, remote, { true }) { listOf(profile) }
            assertTrue(requireNotNull(loopKnown()).containsAll(made.map { it.first }))
            println("PROBE rTorrent handed off ${manager.scans.size}")
        } finally {
            for ((hash, file) in made) {
                runCatching { adapter.remove(hash, deleteData = false) }
                file.deleteRecursively()
            }
        }
    }

    @Test fun aLostReplyIsNeverResentAndAnUnreachableManagerIsRetriedLater() {
        val client = Client()
        tick(client)
        manager.loseReply = true
        client.put(6)
        assertEquals(1, tick(client))
        assertEquals(State.UNCERTAIN, store.journal().single().state)
        manager.loseReply = false
        store = CompletionHandoff.Store(context, keys)
        val uncertain = store.journal().single()
        val saved = store.rules().single()
        fun candidate(current: () -> Boolean) = runBlocking { runner().compareCandidate(saved, uncertain, 1, current) }
        assertNull(candidate { false })
        manager.alternatePath = "/data/complete/Show 7"
        assertNull(candidate { true })
        manager.alternatePath = null
        var allowed = true
        manager.onCommand = { allowed = false }
        assertNull(candidate { allowed })
        manager.onCommand = {}
        assertEquals(MediaManagerImport.CommandState.COMPLETED, candidate { true })
        assertEquals(uncertain, store.journal().single())
        assertTrue(store.sent(saved.id, hash(6)))
        assertEquals(0, tick(client))
        assertEquals(1, manager.scans.size)
        manager.unreachable = true
        client.put(7)
        tick(client)
        assertEquals(1, manager.scans.size)
        assertNotNull(store.rules().single().lastIssue)
        assertNull(store.journal().singleOrNull { it.hash == hash(7) })
        // Waits for its retry time, then sends.
        manager.unreachable = false
        assertEquals(0, tick(client))
        now += 11 * 60_000
        assertEquals(1, tick(client))
        assertEquals("/data/complete/Show 7", manager.scans.last())
        assertNull(store.rules().single().lastIssue)
    }

    @Test fun aRefusedItemDoesNotBlockLaterOnesAndAChangedClientPausesTheRule() {
        val client = Client()
        tick(client)
        manager.rejectPath = "/data/complete/Show 10"
        client.put(10)
        client.put(11)
        assertEquals(2, tick(client))
        assertEquals(State.REFUSED, store.journal().single { it.hash == hash(10) }.state)
        assertEquals(State.COMPLETED, store.journal().single { it.hash == hash(11) }.state)
        assertNull(store.rules().single().lastIssue)
        assertEquals(0, tick(client))
        // The same saved name now reaches a different server or account.
        client.put(12)
        assertEquals(0, runBlocking { runner().tick("client-1", "binding-2", { true }) { client } })
        assertNotNull(store.rules().single().lastIssue)
        // The refused scan was answered 400 and never queued.
        assertEquals(listOf("/data/complete/Show 11"), manager.scans)
    }

    @Test fun transmissionNeedsSeedingAndAStaleSendingRecordBecomesUnconfirmed() {
        val transmission = Client(io.github.gamesbyian.chunks.rpc.TorrentClientKind.TRANSMISSION)
        tick(transmission)
        transmission.put(13, state = ClientRunState.STOPPED)
        transmission.listed["NOT-A-HASH"] = ClientTorrent("NOT-A-HASH", "y", ClientRunState.SEEDING, 1, 1, 0, 0, "/srv/dl")
        assertEquals(0, tick(transmission))
        assertTrue(store.journal().isEmpty())
        // An earlier process committed this record and died before any reply.
        assertTrue(store.begin(CompletionHandoff.Record(CompletionHandoff.recordKey(rule.id, hash(14)), rule.id, hash(14),
            State.SENDING, now)))
        transmission.put(13)
        assertEquals(1, tick(transmission))
        assertEquals(State.UNCERTAIN, store.journal().single { it.hash == hash(14) }.state)
        assertTrue(store.readable())
    }

    private class Receiver : io.github.gamesbyian.chunks.TorrentLinkTransport {
        val bodies = mutableListOf<String>()
        val signatures = mutableListOf<String?>()
        var status = 204
        var lose = false
        override fun get(uri: URI, addresses: List<java.net.InetAddress>, timeoutMs: Int) = error("No GET")
        override fun postJsonSigned(uri: URI, addresses: List<java.net.InetAddress>, timeoutMs: Int,
            headers: Map<String, String>, body: ByteArray, current: () -> Boolean): io.github.gamesbyian.chunks.TorrentLinkHop {
            check(current() && uri.toString() == "https://hooks.example/chunks")
            assertEquals(listOf("93.184.216.34"), addresses.map { it.hostAddress })
            bodies += body.decodeToString()
            signatures += headers["X-Chunks-Signature"]
            if (lose) throw IOException("Reply lost")
            val code = status
            return object : io.github.gamesbyian.chunks.TorrentLinkHop {
                override val status = code
                override val contentLength = 0L
                override fun header(name: String): String? = null
                override fun body(): java.io.InputStream = ByteArray(0).inputStream()
                override fun close() = Unit
            }
        }
    }

    @Test fun aStandingWebhookAnnouncesEachCompletionOnceWithoutTransferDetails() = standingHook(false)
    @Test fun omittedTimeSurvivesUncertainReceiptsAndReopening() = standingHook(true)

    private fun standingHook(omit: Boolean) {
        val receiver = Receiver()
        var dns = listOf(java.net.InetAddress.getByName("93.184.216.34"))
        val webhook = io.github.gamesbyian.chunks.CompletionWebhook({
            if (store.journal().any { it.state == State.SENDING }) {
                assertFalse(store.clear(true))
                assertFalse(store.reset())
            }
            dns
        }, receiver)
        val review = requireNotNull(webhook.review("Home", "https://hooks.example/chunks"))
        val hook = CompletionHandoff.Rule("hook-1", "client-1", "binding-1", null, review.uri.toString(), "/srv/dl", "",
            label = review.label, pins = review.pins.map { it.hostAddress!! }, omitTime = omit)
        assertTrue(store.remove(rule.id))
        assertTrue(store.add(hook, "s3cret!"))
        val runner = CompletionHandoff.Runner(store, { error("No manager") }, { now }, webhook)
        fun run(client: Client) = runBlocking { runner.tick("client-1", "binding-1", { true }) { client } }
        val client = Client()
        client.put(1)
        run(client)
        client.put(2)
        client.put(3, dir = "/elsewhere")
        assertEquals(1, run(client))
        val body = JSONObject(receiver.bodies.single())
        assertEquals(if (omit) setOf("event", "id") else setOf("event", "time", "id"), body.keys().asSequence().toSet())
        assertEquals("remote_transfer_complete", body.getString("event"))
        assertEquals(CompletionHandoff.eventId("hook-1", hash(2)), body.getString("id"))
        assertFalse(receiver.bodies.single().contains(hash(2)) || receiver.bodies.single().contains("Show"))
        assertTrue(receiver.signatures.single()!!.matches(Regex("sha256=[0-9a-f]{64}")))
        assertEquals(State.DELIVERED, store.journal().single { it.hash == hash(2) }.state)
        assertEquals(0, run(client))
        // A lost reply is never resent; a non-2xx reply is recorded and not resent.
        receiver.lose = true
        client.put(4)
        run(client)
        receiver.lose = false
        receiver.status = 500
        client.put(5)
        run(client)
        assertEquals(State.UNCERTAIN, store.journal().single { it.hash == hash(4) }.state)
        assertEquals(State.UNACKNOWLEDGED, store.journal().single { it.hash == hash(5) }.state)
        assertEquals(0, run(client))
        assertEquals(3, receiver.bodies.size)
        for (n in listOf(2, 4, 5)) {
            val record = store.journal().single { it.hash == hash(n) }
            val sent = JSONObject(receiver.bodies[listOf(2, 4, 5).indexOf(n)]).getString("id")
            assertEquals(omit, record.omitTime)
            assertEquals(receiver.bodies[listOf(2, 4, 5).indexOf(n)], record.copy(atMillis = 42L).reservedBody())
            assertEquals(sent, record.receiverEvent(setOf(hook.id)))
            assertEquals(if (n == 4) null else sent, record.receiverEvent(emptySet()))
            assertNull(record.copy(state = State.UNMAPPED).receiverEvent(setOf(hook.id)))
        }
        // A changed DNS answer sends nothing and pauses the rule; the item is kept for later.
        dns = listOf(java.net.InetAddress.getByName("93.184.216.35"))
        client.put(6)
        assertEquals(1, run(client))
        assertEquals(3, receiver.bodies.size)
        assertNull(store.journal().singleOrNull { it.hash == hash(6) })
        assertTrue(store.rules().single().lastIssue!!.contains("changed"))
        // No answer while offline is reported as such; once the reviewed answer returns, the item is sent.
        dns = emptyList()
        now += 11 * 60_000
        assertEquals(1, run(client))
        assertTrue(store.rules().single().lastIssue!!.contains("could not be resolved"))
        dns = listOf(java.net.InetAddress.getByName("93.184.216.34"))
        now += 21 * 60_000
        assertEquals(1, run(client))
        assertEquals(4, receiver.bodies.size)
        assertEquals(State.UNACKNOWLEDGED, store.journal().single { it.hash == hash(6) }.state)
        assertNull(store.rules().single().lastIssue)
    }

    @Test fun deviceInventoryIsOnlyRequestedForACurrentEligibleRule() {
        val worker = runner()
        var reads = 0
        fun check() = worker.tickDevice({ reads++; emptyList() }, { true }) { false }
        val otherStore = CompletionHandoff.Store(context, keys)
        assertEquals(0, check())
        assertEquals(0, reads)
        val hook = CompletionHandoff.Rule("device-hook", CompletionHandoff.DEVICE, CompletionHandoff.DEVICE,
            null, "https://hooks.example/chunks", "", "", label = "Home", pins = listOf("93.184.216.34"))
        assertTrue(otherStore.add(hook, "test-secret"))
        val saved = otherStore.rules().single { it.device }
        assertTrue(otherStore.advance(saved, saved.copy(nextDueMillis = now + 1)))
        assertEquals(0, check())
        assertEquals(0, reads)
        now++
        assertEquals(0, check())
        assertEquals(1, reads)
        assertTrue(otherStore.remove(hook.id))
        assertEquals(0, check())
        assertEquals(1, reads)
    }

    @Test fun aDeviceWebhookAnnouncesEachVerifiedDownloadOnceAcrossRestarts() {
        val receiver = Receiver()
        val webhook = io.github.gamesbyian.chunks.CompletionWebhook({ listOf(java.net.InetAddress.getByName("93.184.216.34")) }, receiver)
        val review = requireNotNull(webhook.review("Home", "https://hooks.example/chunks"))
        val hook = CompletionHandoff.Rule("hook-1", CompletionHandoff.DEVICE, CompletionHandoff.DEVICE, null, review.uri.toString(),
            "", "", label = review.label, pins = review.pins.map { it.hostAddress!! })
        assertFalse("Managers cannot see this device's folders", store.add(rule.copy(id = "r2", profileId = CompletionHandoff.DEVICE), apiKey))
        assertTrue(store.add(hook, "s3cret!"))
        var verified = true
        var running = true
        // A new store and runner each time, as after a restart.
        fun pass(vararg rows: Pair<Int, Boolean>) = CompletionHandoff.Runner(CompletionHandoff.Store(context, keys),
            { error("No manager") }, { now }, webhook).tickDevice({ rows.map { (n, done) ->
                CompletionHandoff.Runner.DeviceTransfer(hash(n), done, !done) } }, { running }) { verified }
        fun saved() = store.rules().single { it.device }
        pass(1 to true, 2 to false)
        assertEquals("Finished before setup", listOf(hash(1)), saved().known)
        verified = false
        assertEquals(0, pass(1 to true, 2 to true))
        running = false
        verified = true
        assertEquals(0, pass(1 to true, 2 to true))
        running = true
        assertEquals("The engine is still loading", 0, pass())
        assertEquals(1, pass(1 to true, 2 to true))
        assertEquals(0, pass(1 to true, 2 to true))
        val body = JSONObject(receiver.bodies.single())
        assertEquals("selected_files_verified_complete", body.getString("event"))
        assertEquals(setOf("event", "time", "id"), body.keys().asSequence().toSet())
        assertFalse(receiver.bodies.single().contains(hash(2)))
        assertEquals(receiver.bodies.single(), store.journal().single { it.device }.reservedBody())
        // Downloading again is a new completion only for one that was never announced.
        pass(1 to false, 2 to false)
        receiver.lose = true
        assertEquals(1, pass(1 to true, 2 to true))
        assertEquals(0, pass(1 to true, 2 to true))
        assertEquals(State.UNCERTAIN, store.journal().single { it.hash == hash(1) }.state)
        // The remote pass never touches a device rule, and each view clears only its own records.
        val before = saved()
        tick(Client().apply { put(3) })
        assertEquals(before, saved())
        assertTrue(store.clear(includeUnconfirmed = true))
        assertEquals(2, store.journal().count { it.device })
        assertTrue(store.clear(includeUnconfirmed = true, device = true))
        assertEquals(0, store.journal().size)
        assertEquals("Clearing receipts never resends", 0, pass(1 to true, 2 to true))
        assertEquals(2, receiver.bodies.size)
    }

    @Test fun anErrorWebhookAnnouncesEachFailureOnceUntilTheTransferWorksAgain() {
        val receiver = Receiver()
        var dns = listOf(java.net.InetAddress.getByName("93.184.216.34"))
        var resolutions = 0
        val webhook = io.github.gamesbyian.chunks.CompletionWebhook({ resolutions++; dns }, receiver)
        val review = requireNotNull(webhook.review("Home", "https://hooks.example/chunks"))
        assertTrue(runCatching { rule.copy(onError = true) }.isFailure)
        assertTrue(store.remove(rule.id))
        assertTrue(store.add(CompletionHandoff.Rule("hook-e", CompletionHandoff.DEVICE, CompletionHandoff.DEVICE, null, review.uri.toString(),
            "", "", label = review.label, pins = review.pins.map { it.hostAddress!! }, onError = true), "s3cret!"))
        var confirmed = true
        // A new store and runner each time, as after a restart.
        fun pass(failing: Set<Int>, working: Set<Int> = emptySet()) = CompletionHandoff.Runner(CompletionHandoff.Store(context, keys),
            { error("No manager") }, { now }, webhook).tickDevice({ (failing + working).map { n ->
                CompletionHandoff.Runner.DeviceTransfer(hash(n), false, n in working, failing = n in failing) } },
            { true }, { confirmed }) { error("Completion is not read for an error rule") }
        pass(setOf(1), setOf(2, 3))
        assertEquals("Already failing at setup", 0, pass(setOf(1), setOf(2, 3)))
        confirmed = false
        assertEquals("The fresh check shows no error", 0, pass(setOf(1, 2), setOf(3)))
        confirmed = true
        val before = resolutions
        assertEquals(1, pass(setOf(1, 2), setOf(3)))
        assertEquals("one fresh pinned lookup for delivery", before + 1, resolutions)
        assertEquals(0, pass(setOf(1, 2), setOf(3)))
        assertEquals("The engine is still loading", 0, pass(emptySet()))
        assertEquals(0, pass(setOf(1, 2), setOf(3)))
        val body = JSONObject(receiver.bodies.single())
        assertEquals("transfer_error", body.getString("event"))
        assertEquals(setOf("event", "time", "id"), body.keys().asSequence().toSet())
        val saved = store.journal().single()
        assertEquals(receiver.bodies.single(), saved.reservedBody())
        assertFalse("${receiver.bodies} $saved".contains(hash(2)))
        // It worked and failed again: within the hour nothing more is sent, later it is.
        pass(emptySet(), setOf(2))
        assertEquals(0, pass(setOf(2)))
        now += 2 * 3_600_000L
        assertEquals("The same lasting failure", 0, pass(setOf(2)))
        pass(emptySet(), setOf(2))
        assertEquals(1, pass(setOf(2)))
        // Nothing leaves on a changed address, and the failure is kept for later.
        dns = listOf(java.net.InetAddress.getByName("93.184.216.35"))
        pass(setOf(3))
        assertEquals(2, receiver.bodies.size)
        assertTrue(store.rules().single().lastIssue!!.contains("changed"))
        dns = listOf(java.net.InetAddress.getByName("93.184.216.34"))
        now += 3_600_000
        receiver.lose = true
        assertEquals(1, pass(setOf(3)))
        assertEquals("A lost reply is never resent", 0, pass(setOf(3)))
        assertEquals(3, receiver.bodies.size)
        assertEquals(1, store.journal().count { it.state == State.UNCERTAIN })
    }

    @Test fun aRemoteErrorWebhookCoversOnlyItsFolder() {
        val receiver = Receiver()
        val webhook = io.github.gamesbyian.chunks.CompletionWebhook({ listOf(java.net.InetAddress.getByName("93.184.216.34")) }, receiver)
        val review = requireNotNull(webhook.review("Home", "https://hooks.example/chunks"))
        assertTrue(store.remove(rule.id))
        assertTrue(store.add(CompletionHandoff.Rule("hook-e", "client-1", "binding-1", null, review.uri.toString(), "/srv/dl", "",
            label = review.label, pins = review.pins.map { it.hostAddress!! }, onError = true), "s3cret!"))
        val client = Client()
        fun pass() = runBlocking { CompletionHandoff.Runner(store, { error("No manager") }, { now }, webhook)
            .tick("client-1", "binding-1", { true }) { client } }
        fun fail(n: Int) { client.listed[hash(n)] = client.listed.getValue(hash(n)).copy(runState = io.github.gamesbyian.chunks.rpc.ClientRunState.ERROR) }
        client.put(1); client.put(2); client.put(3, dir = "/elsewhere")
        fail(1)
        pass()
        assertEquals("Completions and the earlier error are not announced", 0, pass())
        fail(2); fail(3)
        assertEquals(1, pass())
        assertEquals(0, pass())
        assertEquals("remote_transfer_error", JSONObject(receiver.bodies.single()).getString("event"))
    }

    private fun hereRunner(notices: MutableList<String>, members: MutableList<String>, posts: () -> Boolean = { true }) =
        CompletionHandoff.Runner(store, { error("Nothing is sent") }, clock = { now },
            notify = { rule -> posts().also { if (it) notices += rule.label } },
            collect = { rule, identity, current -> current().also { if (it) members += "${rule.label}:$identity" } })

    @Test fun aClientRuleNotifiesOrCollectsOnlyTransfersWithItsNameAndLabelOnce() = runBlocking {
        assertTrue(store.remove(rule.id))
        val base = CompletionHandoff.Rule("notice", "client-1", "binding-1", null, "", "", "", label = "TV is ready",
            here = CompletionHandoff.Here.NOTICE, match = CompletionHandoff.Match("show 2", "TV"))
        assertTrue(store.add(base, ""))
        assertTrue(store.add(base.copy(id = "shelf", label = "Watch later", here = CompletionHandoff.Here.COLLECTION,
            clientRoot = "/srv/dl", match = null), ""))
        val reopened = CompletionHandoff.Store(context, keys)
        assertEquals(store.rules(), reopened.rules())
        val notices = mutableListOf<String>(); val members = mutableListOf<String>()
        var shown = false
        suspend fun tick(client: Client) = hereRunner(notices, members) { shown }.tick("client-1", "binding-1", { true }) { client }
        val client = Client().apply { put(1); put(2, 10, ClientRunState.DOWNLOADING); put(3, 10, ClientRunState.DOWNLOADING)
            put(20, 10, ClientRunState.DOWNLOADING, "/srv/other") }
        tick(client)
        assertTrue(notices.isEmpty() && members.isEmpty())
        client.labelled[hash(2)] = listOf("tv"); client.labelled[hash(20)] = listOf("Films")
        client.put(2); client.put(3); client.put(20, dir = "/srv/other")
        tick(client)
        assertTrue("notifications are off", notices.isEmpty())
        assertTrue(store.rules().first { it.id == "notice" }.lastIssue!!.contains("notifications"))
        shown = true
        now += 60 * 60_000L
        repeat(3) { tick(client) }
        assertEquals(listOf("TV is ready"), notices)
        assertEquals(listOf("Watch later:${hash(2)}", "Watch later:${hash(3)}"), members)
        assertEquals(setOf(State.NOTIFIED, State.COLLECTED, State.UNMAPPED), store.journal().map { it.state }.toSet())
        assertTrue("nothing to send", store.journal().all { it.webhookAt == null && it.reservedBody() == null })
    }

    @Test fun aNewRuleLeavesOutTheCategoryItsManagerWatchesAndAnOlderOneDoesNot() {
        assertTrue(store.add(rule.copy(id = "new", managed = "tv-sonarr"), apiKey))
        assertEquals("tv-sonarr", CompletionHandoff.Store(context, keys).rules().single { it.id == "new" }.managed)
        assertNull("saved rules keep what they say", store.rules().single { it.id == rule.id }.managed)
        assertTrue(store.remove(rule.id))
        val client = Client()
        tick(client)
        client.put(1); client.put(2); client.put(3)
        client.labelled[hash(1)] = listOf("TV-Sonarr"); client.labelled[hash(2)] = listOf("other"); client.labelled[hash(3)] = null
        tick(client)
        assertEquals("only the one outside the category", listOf("/data/complete/Show 2"), manager.scans)
        assertTrue(store.rules().single().lastIssue!!.contains("did not report labels"))
        // The manager's own transfer is passed over for good, and leaves no record.
        client.labelled[hash(1)] = emptyList(); client.labelled[hash(3)] = listOf("tv-sonarr")
        now += 60 * 60_000L
        repeat(2) { tick(client) }
        assertEquals(1, manager.scans.size)
        assertEquals(listOf(hash(2)), store.journal().map { it.hash })
        assertThrows(IllegalArgumentException::class.java) { rule.copy(managed = "tv", match = CompletionHandoff.Match(label = "TV")) }
        assertThrows(IllegalArgumentException::class.java) { rule.copy(kind = null, managed = "tv") }
    }

    @Test fun anUnreportedLabelWaitsAndAnErrorRuleChecksTheMatchToo() = runBlocking {
        assertTrue(store.remove(rule.id))
        val base = CompletionHandoff.Rule("a", "client-1", "binding-1", null, "", "", "", label = "Films",
            here = CompletionHandoff.Here.NOTICE, match = CompletionHandoff.Match(label = "Films"))
        assertTrue(store.add(base, ""))
        assertTrue(store.add(base.copy(id = "b", label = "Broken films", onError = true), ""))
        val notices = mutableListOf<String>()
        suspend fun tick(client: Client) = hereRunner(notices, mutableListOf()).tick("client-1", "binding-1", { true }) { client }
        val client = Client()
        tick(client)
        client.put(1); client.labelled[hash(1)] = null
        client.put(2, 5, ClientRunState.ERROR); client.put(3, 5, ClientRunState.ERROR); client.labelled[hash(3)] = listOf("Films")
        tick(client)
        assertEquals(listOf("Broken films"), notices)
        assertTrue(store.rules().first { it.id == "a" }.lastIssue!!.contains("did not report labels"))
        client.labelled[hash(1)] = listOf("Films")
        now += 60 * 60_000L
        repeat(2) { tick(client) }
        assertEquals(listOf("Broken films", "Films"), notices)
    }

    @Test fun aDeviceRuleCollectsVerifiedDownloadsByNameUnderTheirOwnIdentity() {
        assertTrue(store.remove(rule.id))
        assertTrue(store.add(CompletionHandoff.Rule("d", CompletionHandoff.DEVICE, CompletionHandoff.DEVICE, null, "", "", "",
            label = "Music", here = CompletionHandoff.Here.COLLECTION, match = CompletionHandoff.Match("flac")), ""))
        val members = mutableListOf<String>()
        fun row(n: Int, name: String, done: Boolean) = CompletionHandoff.Runner.DeviceTransfer(hash(n), done, !done, 1, name = name, identity = "$n".repeat(64))
        fun tick(done: Boolean) = hereRunner(mutableListOf(), members).tickDevice({ listOf(row(1, "Album FLAC", done), row(2, "Album MP3", done)) }, { true }) { true }
        tick(false); tick(true); tick(true)
        assertEquals(listOf("Music:" + "1".repeat(64)), members)
        assertThrows(IllegalArgumentException::class.java) { store.rules().single().copy(match = CompletionHandoff.Match(label = "x")) }
    }

    @Test fun savedConditionsHoldBackAHandoffForGoodAndSurviveReopening() {
        val base = LocalCompletionWatches.Rule.DEFAULT
        val only = base.copy(requireCharging = true, minimumSelectedMiB = 1)
        for (bad in listOf(base, only.copy(offerHandoff = true), only.copy(name = "Mine")))
            assertTrue(runCatching { rule.copy(conditions = bad) }.isFailure)
        assertTrue(store.remove(rule.id))
        assertTrue(store.add(rule.copy(conditions = only), apiKey))
        store = CompletionHandoff.Store(context, keys)
        assertEquals(only, store.rules().single().conditions)
        var charging: Boolean? = true
        fun pass(client: Client) = runBlocking { CompletionHandoff.Runner(store, { kind ->
            MediaManagerImport(kind, manager, MediaManagerImport.Receipts(), pollDelayMs = 0, polls = 2) }, clock = { now },
            device = { DeviceTransferConditions(null, null, charging, null) }).tick("client-1", "binding-1", { true }) { client } }
        val client = Client()
        pass(client)
        fun big(n: Int) { client.put(n); client.listed[hash(n)] = client.listed.getValue(hash(n)).copy(totalBytes = 2L shl 20, completedBytes = 2L shl 20) }
        client.put(1)
        assertEquals("too small", 0, pass(client))
        big(2)
        assertEquals(1, pass(client))
        charging = null
        big(3)
        assertEquals("unknown is not met", 0, pass(client))
        charging = true
        assertEquals("a missed event is not kept for later", 0, pass(client))
        assertEquals(listOf("/data/complete/Show 2"), manager.scans)
        assertEquals(setOf(hash(1), hash(3)), store.journal().filter { it.state == State.CONDITIONS }.map { it.hash }.toSet())
    }

    @Test fun aChangedHandoffKeepsWhatItHandledAndItsKeyAndGoesToTheNewFolder() {
        val client = Client()
        client.put(1)
        tick(client)
        client.put(2)
        assertEquals(1, tick(client))
        val reviewed = store.rules().single()
        val moved = reviewed.copy(managerRoot = "/data/new", conditions = null)
        // A new address needs its key typed again, and the client and event cannot change.
        assertFalse(store.change(reviewed, moved.copy(address = "https://other.example/"), null))
        assertFalse(store.change(reviewed, moved.copy(profileId = "client-2"), apiKey))
        assertFalse(store.change(reviewed.copy(managerRoot = "/elsewhere"), moved, null))
        assertTrue(store.change(reviewed, moved, null))
        store = CompletionHandoff.Store(context, keys)
        assertEquals(moved.managerRoot to reviewed.known, store.rules().single().let { it.managerRoot to it.known })
        assertEquals(apiKey, store.apiKey(reviewed.id))
        assertEquals("nothing earlier is sent again", 0, tick(client))
        client.put(3)
        assertEquals(1, tick(client))
        assertEquals(listOf("/data/complete/Show 2", "/data/new/Show 3"), manager.scans)
        // A new key replaces the sealed one.
        assertTrue(store.change(store.rules().single(), moved, "b".repeat(32)))
        assertEquals("b".repeat(32), CompletionHandoff.Store(context, keys).apiKey(reviewed.id))
        // Confirming another account first records that account as it is.
        assertTrue(store.change(store.rules().single(), moved.copy(clientBinding = "binding-2"), null))
        assertEquals(null, store.rules().single().known)
        // Without a way to seal the new key nothing changes.
        val broken = CompletionHandoff.Store(context, object : io.github.gamesbyian.chunks.SealingKeys {
            override fun encryptionKey(): SecretKey = error("none")
            override fun decryptionKey(): SecretKey? = null
            override fun erase() = Unit
        })
        val before = store.rules()
        assertFalse(broken.change(before.single(), moved.copy(address = "https://other.example/"), "c".repeat(32)))
        assertEquals(before, store.rules())
    }

    @Test fun aDeviceWebhookUsesTheSelectedSizeForItsConditions() {
        val receiver = Receiver()
        val webhook = io.github.gamesbyian.chunks.CompletionWebhook({ listOf(java.net.InetAddress.getByName("93.184.216.34")) }, receiver)
        val review = requireNotNull(webhook.review("Home", "https://hooks.example/chunks"))
        assertTrue(store.add(CompletionHandoff.Rule("hook-1", CompletionHandoff.DEVICE, CompletionHandoff.DEVICE, null, review.uri.toString(),
            "", "", label = review.label, pins = review.pins.map { it.hostAddress!! },
            conditions = LocalCompletionWatches.Rule.DEFAULT.copy(minimumSelectedMiB = 5)), ""))
        fun pass(vararg rows: Pair<Int, Long?>) = CompletionHandoff.Runner(store, { error("No manager") }, { now }, webhook)
            .tickDevice({ rows.map { (n, bytes) -> CompletionHandoff.Runner.DeviceTransfer(hash(n), true, false, bytes) } }, { true }) { true }
        pass()
        assertEquals(1, pass(1 to 1L, 2 to (5L shl 20), 3 to null))
        assertEquals(0, pass(1 to (9L shl 20), 2 to (5L shl 20), 3 to (9L shl 20)))
        assertEquals(1, receiver.bodies.size)
        assertEquals(2, store.journal().count { it.state == State.CONDITIONS })
    }

    /** Plex: the section list and one scan GET per request; nothing else is answered. */
    private class Plex : ServiceHttp {
        var folders = listOf("/data/tv")
        var extra = emptyList<String>()
        var extraKey = "2"
        var status = 200
        var loseReply = false
        val scans = mutableListOf<String>()
        var listedFile = "/data/tv/Show 20/Episode.mkv"
        override fun get(uri: URI, headers: Map<String, String>): Pair<Int, ByteArray> {
            if (uri.path == "/library/sections/1/all") {
                check(headers["X-Plex-Token"] == "plex-token-123")
                check(uri.rawQuery == "type=4&X-Plex-Container-Start=0&X-Plex-Container-Size=25")
                return 200 to """{"MediaContainer":{"librarySectionID":1,"offset":0,"size":1,"totalSize":2,
                    "Metadata":[{"Media":[{"Part":[{"file":"$listedFile"}]}]}]}}""".toByteArray()
            }
            check(uri.path == "/library/sections" && headers["X-Plex-Token"] == "plex-token-123")
            if (status == 401) return 401 to ByteArray(0)
            val locations = org.json.JSONArray().apply { folders.forEach { put(JSONObject().put("path", it)) } }
            val other = org.json.JSONArray().apply { extra.forEach { put(JSONObject().put("path", it)) } }
            return 200 to JSONObject().put("MediaContainer", JSONObject().put("Directory", org.json.JSONArray()
                .put(JSONObject().put("key", "1").put("title", "TV").put("type", "show").put("Location", locations))
                .put(JSONObject().put("key", extraKey).put("title", "Anime").put("type", "show").put("Location", other))))
                .toString().toByteArray()
        }
        override fun get(uri: URI, headers: Map<String, String>, current: () -> Boolean) = get(uri, headers)
        override fun sendGet(uri: URI, headers: Map<String, String>, current: () -> Boolean): Pair<Int, ByteArray> {
            check(uri.rawPath == "/library/sections/1/refresh" && headers["X-Plex-Token"] == "plex-token-123")
            scans += java.net.URLDecoder.decode(uri.rawQuery.removePrefix("path="), "UTF-8")
            if (loseReply) throw IOException("reset")
            return status to ByteArray(0)
        }
    }

    @Test fun aPlexHandoffScansEachNewCompletionsFolderOnceAndNeverClaimsTheResult() {
        assertTrue(store.remove(rule.id))
        val plexRule = CompletionHandoff.Rule("rule-p", "client-1", "binding-1", null, "https://plex.example", "/srv/dl",
            "/data/tv", plexSection = 1)
        assertTrue(store.add(plexRule, "plex-token-123"))
        // The rule survives a reread as a Plex rule, not a webhook.
        assertEquals(1, store.rules().single().plexSection)
        assertFalse(store.rules().single().webhook)
        val plex = Plex()
        val runner = CompletionHandoff.Runner(store, { error("No manager") }, { now }, plex = PlexLibraryScan(plex))
        fun tick(client: Client) = runBlocking { runner.tick("client-1", "binding-1", { true }) { client } }
        val client = Client()
        client.put(1)
        assertEquals(0, tick(client))
        client.put(2)
        client.put(3, dir = "/elsewhere")
        assertEquals(1, tick(client))
        assertEquals(listOf("/data/tv/Show 2"), plex.scans)
        assertEquals(State.PLEX_ACCEPTED, store.journal().single { it.hash == hash(2) }.state)
        assertEquals(State.UNMAPPED, store.journal().single { it.hash == hash(3) }.state)
        assertEquals(0, tick(client))
        val receipt = store.journal().single { it.hash == hash(2) }
        fun observe() = runBlocking { runner.checkLibrary(store.rules().single(), receipt, 0) { true } }
        assertEquals(PlexLibraryScan.Page(false, 1), observe())
        plex.listedFile = "/data/tv/Show 2\\\\Other.mkv"
        assertNull(observe())
        plex.listedFile = "/data/tv/Show 2/" + "sub/".repeat(32) + "Episode.mkv"
        assertNull(observe())
        plex.listedFile = "/data/tv/Show 2/Episode.mkv"
        assertEquals(PlexLibraryScan.Page(true, null), observe())
        plex.extra = listOf("/data/tv/Show 2")
        assertEquals(PlexLibraryScan.Page(false, 1), observe())
        plex.extra = emptyList()
        assertEquals(receipt, store.journal().single { it.hash == hash(2) })
        assertEquals(1, plex.scans.size)
        // A lost reply is not confirmed and never resent.
        plex.loseReply = true
        client.put(4)
        assertEquals(1, tick(client))
        assertEquals(State.UNCERTAIN, store.journal().single { it.hash == hash(4) }.state)
        plex.loseReply = false
        now += 7 * 60 * 60_000
        assertEquals(0, tick(client))
        assertEquals(2, plex.scans.size)
        // A refused token sends no scan, records nothing for the item and pauses the rule until it is retried.
        plex.status = 401
        client.put(5)
        tick(client)
        assertEquals(2, plex.scans.size)
        assertTrue(store.journal().none { it.hash == hash(5) })
        assertEquals(PlexLibraryScan.TOKEN_REFUSED, store.rules().single().lastIssue)
        plex.status = 200
        now += 7 * 60 * 60_000
        assertEquals(1, tick(client))
        assertEquals("/data/tv/Show 5", plex.scans.last())
        // A library whose folders no longer contain the mapped folder refuses that item only; nothing is sent.
        plex.folders = listOf("/data/movies")
        client.put(6)
        tick(client)
        assertEquals(3, plex.scans.size)
        assertEquals(State.REFUSED, store.journal().single { it.hash == hash(6) }.state)
        assertNull(store.rules().single().lastIssue)
        // A single-file payload is scanned through the folder that holds it.
        plex.folders = listOf("/data/tv")
        client.put(7, dir = "/srv/dl/show")
        client.fileLists[hash(7)] = listOf(io.github.gamesbyian.chunks.rpc.ClientFile(0, "Show 7", 100, 100,
            io.github.gamesbyian.chunks.rpc.ClientFilePriority.NORMAL))
        assertEquals(1, tick(client))
        assertEquals("/data/tv/show", plex.scans.last())
        // A folder another library also holds is refused, not guessed.
        plex.folders = listOf("/data/tv")
        plex.extra = listOf("/data/tv/anime")
        client.put(8, dir = "/srv/dl/anime")
        tick(client)
        assertEquals(4, plex.scans.size)
        assertEquals(State.REFUSED, store.journal().single { it.hash == hash(8) }.state)
    }

    @Test fun thePlexLibraryIsFoundOnlyWhenExactlyOneContainsTheFolder() {
        val tv = PlexLibraryScan.Section(1, "TV", "show", listOf("/data/tv"))
        val anime = PlexLibraryScan.Section(2, "Anime", "show", listOf("/data/tv/anime"))
        assertEquals(tv, PlexLibraryScan.sectionFor(listOf(tv, anime), "/data/tv/new"))
        assertNull(PlexLibraryScan.sectionFor(listOf(tv, anime), "/data/tv/anime/new"))
        assertNull(PlexLibraryScan.sectionFor(listOf(tv), "/data/tvshows"))
        assertFalse(PlexLibraryScan.inside("/data/tv", "/data/tv"))
        assertTrue(PlexLibraryScan.inside("D:\\Media\\TV\\Show", "D:\\Media\\TV"))
    }

    @Test fun duplicatePlexLibraryKeysRefuseLookupAndScanBeforeDispatch() = runBlocking {
        val response = Plex().apply { extraKey = "1"; extra = listOf("/data/movies") }
        val scan = PlexLibraryScan(response)
        val address = "https://plex.example"
        val token = "plex-token-123"
        assertEquals(PlexLibraryScan.Sections.Refused(PlexLibraryScan.NOT_PLEX), scan.sections(address, token))
        assertEquals(PlexLibraryScan.Outcome.Refused(PlexLibraryScan.NOT_PLEX),
            scan.request(address, token, 1, "/data/tv/Show"))
        assertTrue(response.scans.isEmpty())
    }

    /** Live Plex Media Server at CHUNKS_INTEROP_PLEX_URL (loopback only) with a library at CHUNKS_INTEROP_PLEX_FOLDER. */
    @Test fun liveplexAcceptsOneScanOfTheExactFolder() = runBlocking {
        val base = System.getenv("CHUNKS_INTEROP_PLEX_URL").orEmpty().trimEnd('/')
        org.junit.Assume.assumeTrue(base.startsWith("http://127.0.0.1:"))
        val folder = System.getenv("CHUNKS_INTEROP_PLEX_FOLDER").orEmpty()
        // A loopback-only test transport: production refuses anything but public HTTPS.
        val loopback = object : ServiceHttp {
            fun exchange(uri: URI, headers: Map<String, String>): Pair<Int, ByteArray> {
                require(uri.host == "127.0.0.1")
                val c = uri.toURL().openConnection() as java.net.HttpURLConnection
                c.instanceFollowRedirects = false
                headers.forEach { (k, v) -> c.setRequestProperty(k, v) }
                return c.responseCode to (if (c.responseCode < 400) c.inputStream.readBytes() else ByteArray(0))
            }
            override fun get(uri: URI, headers: Map<String, String>) = exchange(uri, headers)
            override fun sendGet(uri: URI, headers: Map<String, String>, current: () -> Boolean) = exchange(uri, headers)
        }
        val scan = PlexLibraryScan(loopback)
        val sections = (scan.sections(base, "chunks-fixture-token") as PlexLibraryScan.Sections.Listed).sections
        val section = requireNotNull(PlexLibraryScan.sectionFor(sections, folder))
        println("Plex library ${section.key} ${section.type} ${section.folders}")
        assertEquals(PlexLibraryScan.Outcome.Accepted, scan.request(base, "chunks-fixture-token", section.key, folder))
        // Outside every folder of that library: refused before any scan request.
        assertEquals(PlexLibraryScan.Outcome.Refused(PlexLibraryScan.OUTSIDE, item = true),
            scan.request(base, "chunks-fixture-token", section.key, "/elsewhere/folder"))
        assertEquals(PlexLibraryScan.Outcome.Refused(PlexLibraryScan.SECTION_GONE),
            scan.request(base, "chunks-fixture-token", 999, folder))
    }

    @Test fun pathsMapOnlyInsideTheRootAndTheKeyIsNeverKeptUnsealed() {
        fun t(dir: String, name: String) = ClientTorrent(hash(1), name, ClientRunState.SEEDING, 1, 1, 0, 0, dir)
        assertEquals("/data/complete/a/Show", CompletionHandoff.mapPath(rule, t("/srv/dl/a", "Show")))
        // Never the mapped root itself or a folder holding other jobs.
        assertNull(CompletionHandoff.mapPath(rule, t("/srv", "dl")))
        assertNull(CompletionHandoff.mapPath(rule, t("/srv/dl", "a/b")))
        assertNull(CompletionHandoff.mapPath(rule, t("/srv/dlx", "Show")))
        assertNull(CompletionHandoff.mapPath(rule, t("/srv/dl/../x", "Show")))
        assertEquals("D:\\media\\a\\Show", CompletionHandoff.mapPath(rule.copy(managerRoot = "D:\\media"), t("/srv/dl/a", "Show")))
        assertEquals(apiKey, store.apiKey(rule.id))
        assertFalse(context.getSharedPreferences("chunks_completion_handoff_v1", 0).all.values.any { "$it".contains(apiKey) })
        val brokenStore = CompletionHandoff.Store(context, Keys(broken = true))
        assertFalse(brokenStore.add(rule.copy(id = "rule-2"), apiKey))
        assertEquals(1, store.rules().size)
        assertTrue(store.remove(rule.id))
        assertNull(store.apiKey(rule.id))
    }

    @Test fun anUnreadableStoreSendsNothingUntilReset() {
        val client = Client()
        tick(client)
        context.getSharedPreferences("chunks_completion_handoff_v1", 0).edit().putString("sent", "{\"x\":[\"bad\"]}").commit()
        client.put(8)
        assertEquals(0, tick(client))
        assertTrue(manager.scans.isEmpty())
        assertTrue(store.reset())
        // The rule starts again from the client as it is: job 8 is already complete, so it is not sent.
        assertEquals(0, tick(client))
        client.put(9)
        assertEquals(1, tick(client))
        assertEquals(listOf("/data/complete/Show 9"), manager.scans)
    }

    /** qBittorrent from CHUNKS_INTEROP_QBITTORRENT_URL/USER/PASS saving to CHUNKS_INTEROP_QBITTORRENT_SAVE. */
    @Test fun liveQBittorrentCompletionIsHandedOffOnce() = runBlocking {
        val url = System.getenv("CHUNKS_INTEROP_QBITTORRENT_URL").orEmpty()
        val save = System.getenv("CHUNKS_INTEROP_QBITTORRENT_SAVE").orEmpty()
        org.junit.Assume.assumeTrue(url.isNotEmpty() && save.startsWith("/"))
        val client = io.github.gamesbyian.chunks.rpc.QBittorrentClient(io.github.gamesbyian.chunks.rpc.RemoteCredentials(url,
            System.getenv("CHUNKS_INTEROP_QBITTORRENT_USER").orEmpty(), System.getenv("CHUNKS_INTEROP_QBITTORRENT_PASS").orEmpty()))
        val ops = io.github.gamesbyian.chunks.rpc.ClientOperations(client, 40, 500)
        val live = rule.copy(id = "live", clientRoot = save)
        assertTrue(store.add(live, apiKey))
        assertTrue(store.remove(rule.id))
        val handoff = CompletionHandoff.Runner(store, { kind ->
            MediaManagerImport(kind, manager, MediaManagerImport.Receipts(), pollDelayMs = 0, polls = 2)
        }, clock = { now })
        assertEquals(0, handoff.tick("client-1", "binding-1", { true }) { client })
        val name = "chunks-handoff-" + System.nanoTime().toString(36)
        val bytes = ByteArray(40_000).also(java.security.SecureRandom()::nextBytes)
        val dir = java.io.File(save, name).apply { mkdirs() }
        java.io.File(dir, "x.bin").writeBytes(bytes)
        val built = io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder.build(
            io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder.Request(name,
                listOf(io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder.Entry(listOf("x.bin"), bytes.size.toLong()) { bytes.inputStream() }),
                pieceLength = 16 * 1024))
        val added = ops.add(io.github.gamesbyian.chunks.rpc.ClientAddRequest(
            io.github.gamesbyian.chunks.rpc.ClientAddSource.TorrentFile(built.torrent), null, startNow = false))
        try {
            println("PROBE add ${added::class.simpleName}")
            // A stopped add does not check existing data; the client's own recheck verifies every piece.
            client.recheck(built.infoHashV1)
            var row: ClientTorrent? = null
            repeat(40) { if (row == null || !CompletionHandoff.complete(row!!, client.kind)) { kotlinx.coroutines.delay(250); row = client.torrent(built.infoHashV1) } }
            assertTrue("qBittorrent reports the existing data complete", CompletionHandoff.complete(requireNotNull(row), client.kind))
            assertEquals(1, handoff.tick("client-1", "binding-1", { true }) { client })
            assertEquals(listOf("/data/complete/$name"), manager.scans)
            assertEquals(State.COMPLETED, store.journal().single().state)
            assertEquals(0, handoff.tick("client-1", "binding-1", { true }) { client })
            assertEquals(1, manager.scans.size)
            println("PROBE handed off ${row!!.runState} ${manager.scans.single()}")
        } finally {
            println("PROBE remove ${ops.remove(built.infoHashV1, deleteData = true)::class.simpleName}")
            dir.deleteRecursively()
        }
    }
}
