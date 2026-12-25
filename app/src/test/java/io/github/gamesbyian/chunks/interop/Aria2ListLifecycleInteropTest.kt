package io.github.gamesbyian.chunks.interop

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.AriaBatchQueue
import io.github.gamesbyian.chunks.BatchQueueEdge
import io.github.gamesbyian.chunks.ProtocolOperationReceipts
import io.github.gamesbyian.chunks.model.LifecycleReply
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import io.github.gamesbyian.chunks.rpc.Aria2Rpc
import io.github.gamesbyian.chunks.rpc.ClientAddRequest
import io.github.gamesbyian.chunks.rpc.ClientAddSource
import io.github.gamesbyian.chunks.rpc.ClientFilePriority
import io.github.gamesbyian.chunks.rpc.ClientOperationOutcome
import io.github.gamesbyian.chunks.rpc.ClientOperations
import io.github.gamesbyian.chunks.rpc.ClientSourceKind
import io.github.gamesbyian.chunks.planBatchQueue
import io.github.gamesbyian.chunks.runBatchQueues
import io.github.gamesbyian.chunks.typedLifecycleAdapter
import java.net.URL
import java.util.Base64
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class Aria2ListLifecycleInteropTest {
    private fun env(name: String) = System.getenv("CHUNKS_INTEROP_$name").orEmpty()

    @Test fun theListStartsAndStopsOneRealAria2JobThroughTheSharedReceipts() = runBlocking {
        val url = env("ARIA2_URL")
        val secret = env("ARIA2_SECRET")
        assumeTrue("A real aria2 is not configured", url.isNotEmpty())
        fun call(method: String, vararg params: Any): Any {
            val body = JSONObject().put("jsonrpc", "2.0").put("id", 1).put("method", method)
                .put("params", JSONArray().put("token:$secret").also { list -> params.forEach(list::put) })
            val connection = URL(url).openConnection() as java.net.HttpURLConnection
            connection.doOutput = true
            connection.outputStream.use { it.write(body.toString().encodeToByteArray()) }
            return JSONObject(connection.inputStream.readBytes().decodeToString()).get("result")
        }
        val name = "chunks-aria-" + System.nanoTime()
        val torrent = ("d8:announce20:http://127.0.0.1:1/a4:infod6:lengthi1048576e4:name" + name.length + ":" + name +
            "12:piece lengthi1048576e6:pieces20:" + "a".repeat(20) + "ee").encodeToByteArray()
        call("aria2.addTorrent", Base64.getEncoder().encodeToString(torrent), JSONArray(),
            JSONObject().put("pause", "true").put("bt-remove-unselected-file", "false"))
        ProtocolOperationReceipts.install(ApplicationProvider.getApplicationContext<Context>())
        val rpc = Aria2Rpc(url, secret)
        suspend fun step(start: Boolean): LifecycleReply {
            val read = rpc.inspectForLifecycle()
            val job = read.snapshot.torrents.single { it.name == name }
            val row = UnifiedTransferObservation(
                io.github.gamesbyian.chunks.model.UnifiedTransferKey.of(
                    io.github.gamesbyian.chunks.model.EnvironmentId("a".repeat(64)), job.infoHash),
                name, name, null, null, !start, null, null, null)
            return typedLifecycleAdapter("a".repeat(64), listOf(row), ProtocolOperationReceipts.owner,
                { read.operations(it) }) { true }.setStarted(job.infoHash, start)
        }
        assertEquals(LifecycleReply.VERIFIED, step(true))
        assertEquals(LifecycleReply.VERIFIED, step(false))
        val read = rpc.inspectForLifecycle()
        val job = read.snapshot.torrents.single { it.name == name }
        val environment = io.github.gamesbyian.chunks.model.EnvironmentId("a".repeat(64))
        val listed = UnifiedTransferObservation(
            io.github.gamesbyian.chunks.model.UnifiedTransferKey.of(environment, job.infoHash),
            name, name, null, null, false, null, null, null)
        val lines = io.github.gamesbyian.chunks.removeSelectedJobs(ApplicationProvider.getApplicationContext<Context>(),
            listOf(listed), mapOf(environment to io.github.gamesbyian.chunks.TypedRemoveTarget("aria2",
                { read.operations(it) }) { true })) { true }
        assertEquals("$lines", listOf("$name: Removed from aria2; files kept."), lines)
        assertEquals(emptyList<String>(), rpc.inspectForLifecycle().snapshot.torrents.map { it.name }.filter { it == name })
        Unit
    }

    @Test fun aTorrentWithManyFilesIsAddedPausedWithItsReviewedChoices() = runBlocking {
        val url = env("ARIA2_URL")
        assumeTrue("A real aria2 is not configured", url.isNotEmpty())
        val album = "chunks-aria-many-" + System.nanoTime()
        val files = (1..1500).joinToString("") { i ->
            val name = "Track %04d ".format(i) + "long name ".repeat(12) + ".flac"
            "d6:lengthi10e4:pathl8:Folder 1${name.length}:${name}ee"
        }
        val source = ClientAddSource.TorrentFile(("d4:infod5:filesl${files}e4:name${album.length}:$album" +
            "12:piece lengthi16384e6:pieces20:12345678901234567890ee").encodeToByteArray())
        val rpc = Aria2Rpc(url, env("ARIA2_SECRET"))
        val client = rpc.AddClient("aria") { true }
        val skips = source.preview.files.indices.filter { it % 2 == 1 }.associateWith { source.preview.files[it].path }
        val outcome = ClientOperations(client).add(ClientAddRequest(source, null, false, skips), requireNotNull(client.session().defaultDownloadDirectory))
        assertEquals("$outcome", ClientOperationOutcome.Verified::class, outcome::class)
        val listed = client.files(source.infoHash)
        assertEquals(1500, listed.size)
        assertEquals((0 until 1500 step 2).toList(), listed.filter { it.priority == ClientFilePriority.NORMAL }.map { it.index })
        val job = rpc.inspect().torrents.single { it.infoHash == source.infoHash }
        assertEquals(1500, rpc.inspectFiles(job).size)
        val body = JSONObject().put("jsonrpc", "2.0").put("id", 1).put("method", "aria2.remove")
            .put("params", JSONArray().put("token:" + env("ARIA2_SECRET")).put(job.gid))
        val connection = URL(url).openConnection() as java.net.HttpURLConnection
        connection.doOutput = true
        connection.outputStream.use { it.write(body.toString().encodeToByteArray()) }
        assertEquals(200, connection.responseCode)
    }

    @Test fun theRealAria2ReportsTrackersAndWebSeedsAndTakesNoChange() = runBlocking {
        val url = env("ARIA2_URL")
        val secret = env("ARIA2_SECRET")
        assumeTrue("A real aria2 is not configured", url.isNotEmpty())
        fun call(method: String, vararg params: Any): Any {
            val body = JSONObject().put("jsonrpc", "2.0").put("id", 1).put("method", method)
                .put("params", JSONArray().put("token:$secret").also { list -> params.forEach(list::put) })
            val connection = URL(url).openConnection() as java.net.HttpURLConnection
            connection.doOutput = true
            connection.outputStream.use { it.write(body.toString().encodeToByteArray()) }
            return JSONObject(connection.inputStream.readBytes().decodeToString()).get("result")
        }
        val name = "chunks-aria-" + System.nanoTime()
        val torrent = ("d8:announce20:http://127.0.0.1:1/a4:infod6:lengthi1048576e4:name" + name.length + ":" + name +
            "12:piece lengthi1048576e6:pieces20:" + "a".repeat(20) + "e8:url-list22:http://127.0.0.1:2/f.xe").encodeToByteArray()
        val gid = call("aria2.addTorrent", Base64.getEncoder().encodeToString(torrent), JSONArray(),
            JSONObject().put("pause", "true")) as String
        try {
            ProtocolOperationReceipts.install(ApplicationProvider.getApplicationContext<Context>())
            val read = Aria2Rpc(url, secret).inspectForLifecycle()
            val job = read.snapshot.torrents.single { it.name == name }
            val client = read.operations(job.infoHash).client
            assertEquals(setOf(ClientSourceKind.TRACKER, ClientSourceKind.WEB_SEED), client.sourceKinds)
            val trackers = requireNotNull(client.sources(job.infoHash, ClientSourceKind.TRACKER))
            assertEquals(listOf("http://127.0.0.1:1/a" to 0), trackers.entries.map { it.address to it.tier })
            val seeds = requireNotNull(client.sources(job.infoHash, ClientSourceKind.WEB_SEED))
            assertEquals(listOf("http://127.0.0.1:2/f.x"), seeds.entries.map { it.address })
            assertEquals(listOf(false, false, false, false), listOf(trackers.adds, trackers.removes, seeds.adds, seeds.removes))
            val adding = Aria2Rpc(url, secret).AddClient("p") { true }.also { it.session() }
            assertEquals("a paused job has no connections to report", null, adding.connectedPeerCount(job.infoHash))
            call("aria2.unpause", gid)
            val count = adding.connectedPeerCount(job.infoHash)
            assertTrue("aria2 answered $count", count != null && count >= 0)
        } finally { call("aria2.remove", gid) }
        Unit
    }

    @Test fun aSelectionMovesThroughTheRealPausedQueueInItsOwnOrder() = runBlocking {
        val url = env("ARIA2_URL")
        val secret = env("ARIA2_SECRET")
        assumeTrue("A real aria2 is not configured", url.isNotEmpty())
        fun call(method: String, vararg params: Any): Any {
            val body = JSONObject().put("jsonrpc", "2.0").put("id", 1).put("method", method)
                .put("params", JSONArray().put("token:$secret").also { list -> params.forEach(list::put) })
            val connection = URL(url).openConnection() as java.net.HttpURLConnection
            connection.doOutput = true
            connection.outputStream.use { it.write(body.toString().encodeToByteArray()) }
            return JSONObject(connection.inputStream.readBytes().decodeToString()).get("result")
        }
        val stem = "chunks-order-" + System.nanoTime()
        val names = (1..4).map { "$stem-$it" }
        val gids = names.map { name ->
            val torrent = ("d8:announce20:http://127.0.0.1:1/a4:infod6:lengthi1048576e4:name" + name.length + ":" + name +
                "12:piece lengthi1048576e6:pieces20:" + "a".repeat(20) + "ee").encodeToByteArray()
            call("aria2.addTorrent", Base64.getEncoder().encodeToString(torrent), JSONArray(),
                JSONObject().put("pause", "true").put("bt-remove-unselected-file", "false")) as String
        }
        ProtocolOperationReceipts.install(ApplicationProvider.getApplicationContext<Context>())
        val environment = io.github.gamesbyian.chunks.model.EnvironmentId("b".repeat(64))
        val read = Aria2Rpc(url, secret).inspectForLifecycle()
        val rows = names.map { name ->
            val job = read.snapshot.torrents.single { it.name == name }
            UnifiedTransferObservation(io.github.gamesbyian.chunks.model.UnifiedTransferKey.of(environment, job.infoHash),
                name, name, null, null, false, null, null, null)
        }
        suspend fun order() = read.reviewQueue().roster.rows.mapNotNull { it.torrent?.name }.filter { it in names }
        assertEquals(names, order())
        suspend fun move(edge: BatchQueueEdge, vararg picked: Int): List<String> {
            val plan = planBatchQueue(environment, "aria2", AriaBatchQueue(read, read.reviewQueue()),
                picked.map(rows::get), edge) { true }
            return runBatchQueues(listOf(plan), ProtocolOperationReceipts.owner) { true }
        }
        assertEquals(listOf("aria2: moved to the front, confirmed."), move(BatchQueueEdge.FRONT, 3, 1))
        assertEquals(listOf(1, 3, 0, 2).map(names::get), order())
        assertEquals(listOf("aria2: moved to the back, confirmed."), move(BatchQueueEdge.BACK, 1, 0))
        assertEquals(listOf(3, 2, 1, 0).map(names::get), order())
        // A queue that changed after its review is refused, and nothing is moved.
        val old = planBatchQueue(environment, "aria2", AriaBatchQueue(read, read.reviewQueue()), listOf(rows[0]), BatchQueueEdge.FRONT) { true }
        call("aria2.changePosition", gids[1], 0, "POS_SET")
        val changed = order()
        val refused = runBatchQueues(listOf(old), ProtocolOperationReceipts.owner) { true }
        assertEquals("$refused", changed, order())
        gids.forEach { call("aria2.remove", it) }
    }

    /** O029/O137: the order of a running queue decides which job aria2 starts next. */
    @Test fun aRunningRealAria2StartsTheJobMovedToTheFront() = runBlocking {
        val url = env("ARIA2_URL")
        val secret = env("ARIA2_SECRET")
        assumeTrue("A real aria2 is not configured", url.isNotEmpty())
        fun call(method: String, vararg params: Any): Any {
            val body = JSONObject().put("jsonrpc", "2.0").put("id", 1).put("method", method)
                .put("params", JSONArray().put("token:$secret").also { list -> params.forEach(list::put) })
            val connection = URL(url).openConnection() as java.net.HttpURLConnection
            connection.doOutput = true
            connection.outputStream.use { it.write(body.toString().encodeToByteArray()) }
            return JSONObject(connection.inputStream.readBytes().decodeToString()).get("result")
        }
        val limit = (call("aria2.getGlobalOption") as JSONObject).getString("max-concurrent-downloads")
        call("aria2.changeGlobalOption", JSONObject().put("max-concurrent-downloads", "1"))
        val gids = (1..4).map { index ->
            val name = "chunks-running-$index-" + System.nanoTime()
            val torrent = ("d8:announce20:http://127.0.0.1:1/a4:infod6:lengthi1048576e4:name" + name.length + ":" + name +
                "12:piece lengthi1048576e6:pieces20:" + "a".repeat(20) + "ee").encodeToByteArray()
            call("aria2.addTorrent", Base64.getEncoder().encodeToString(torrent)) as String
        }
        fun state(gid: String) = (call("aria2.tellStatus", gid) as JSONObject).getString("status")
        try {
            assertEquals(listOf("active", "waiting", "waiting", "waiting"), gids.map(::state))
            val rpc = Aria2Rpc(url, secret)
            val review = rpc.reviewQueue()
            assertEquals(gids.drop(1), review.roster.rows.map { it.gid })
            val outcome = kotlinx.coroutines.withContext(io.github.gamesbyian.chunks.rpc.ClientOperationWriteBoundary {}) {
                rpc.moveInWaitingQueue(review, review.roster.rows.last(), io.github.gamesbyian.chunks.rpc.Aria2QueueMove.FRONT)
            }
            assertEquals("$outcome", true, outcome is io.github.gamesbyian.chunks.rpc.ClientOperationOutcome.Verified)
            assertEquals(listOf(3, 1, 2).map(gids::get), rpc.reviewQueue().roster.rows.map { it.gid })
            assertEquals("the active job was not touched", "active", state(gids[0]))
            call("aria2.forceRemove", gids[0])
            for (i in 0 until 40) if (state(gids[3]) != "active") kotlinx.coroutines.delay(250) else break
            assertEquals(listOf("waiting", "waiting", "active"), gids.drop(1).map(::state))
            // The review from before the change no longer describes this queue.
            val stale = kotlinx.coroutines.withContext(io.github.gamesbyian.chunks.rpc.ClientOperationWriteBoundary { error("sent") }) {
                rpc.moveInWaitingQueue(review, review.roster.rows.first(), io.github.gamesbyian.chunks.rpc.Aria2QueueMove.BACK)
            }
            assertEquals(true, stale is io.github.gamesbyian.chunks.rpc.ClientOperationOutcome.Refused)
            println("CHUNKS_QUEUE: ARIA2 running_move=verified started_next=moved_job")
        } finally {
            gids.forEach { runCatching { call("aria2.forceRemove", it) } }
            call("aria2.changeGlobalOption", JSONObject().put("max-concurrent-downloads", limit))
        }
    }

    /** O044: with one slot, stopping the stalled job must hand its place to the waiting one. */
    @Test fun aConsentedStallStopFreesTheOnlySlotOfARealAria2() = runBlocking {
        val url = env("ARIA2_URL")
        val secret = env("ARIA2_SECRET")
        assumeTrue("A real aria2 is not configured", url.isNotEmpty())
        fun call(method: String, vararg params: Any): Any {
            val body = JSONObject().put("jsonrpc", "2.0").put("id", 1).put("method", method)
                .put("params", JSONArray().put("token:$secret").also { list -> params.forEach(list::put) })
            val connection = URL(url).openConnection() as java.net.HttpURLConnection
            connection.doOutput = true
            connection.outputStream.use { it.write(body.toString().encodeToByteArray()) }
            return JSONObject(connection.inputStream.readBytes().decodeToString()).get("result")
        }
        val limit = (call("aria2.getGlobalOption") as JSONObject).getString("max-concurrent-downloads")
        call("aria2.changeGlobalOption", JSONObject().put("max-concurrent-downloads", "1"))
        val gids = (1..2).map { index ->
            val name = "chunks-stall-$index-" + System.nanoTime()
            val torrent = ("d8:announce20:http://127.0.0.1:1/a4:infod6:lengthi1048576e4:name" + name.length + ":" + name +
                "12:piece lengthi1048576e6:pieces20:" + "a".repeat(20) + "ee").encodeToByteArray()
            call("aria2.addTorrent", Base64.getEncoder().encodeToString(torrent)) as String
        }
        fun state(gid: String) = (call("aria2.tellStatus", gid) as JSONObject).getString("status")
        try {
            assertEquals(listOf("active", "waiting"), gids.map(::state))
            val context = ApplicationProvider.getApplicationContext<Context>()
            val rpc = Aria2Rpc(url, secret)
            val hash = (call("aria2.tellStatus", gids[0]) as JSONObject).getString("infoHash")
            val store = io.github.gamesbyian.chunks.RemoteStallStore(context)
            var now = 1_000_000L
            assertEquals(true, store.arm(io.github.gamesbyian.chunks.RemoteStallWatch("aria", "account", hash,
                io.github.gamesbyian.chunks.RemoteStallAction.STOP), now))
            suspend fun tick(): Boolean {
                now += 60_000
                return io.github.gamesbyian.chunks.RemoteStallRecovery.tick(context, "aria", "account", { true },
                    elapsed = { now }, clock = { now }) {
                    io.github.gamesbyian.chunks.rpc.ClientOperations(
                        io.github.gamesbyian.chunks.AriaStallClient { rpc.inspectForLifecycle() })
                }
            }
            repeat(10) { assertEquals("too early", false, tick()) }
            assertEquals(true, tick())
            assertEquals(io.github.gamesbyian.chunks.RemoteStallWatch.State.DONE, store.find("aria", hash)?.state)
            assertEquals(listOf("paused", "active"), gids.map(::state))
            assertEquals("used once", false, tick())
            println("CHUNKS_STALL: ARIA2 stopped=once waiting=started")
        } finally {
            gids.forEach { call("aria2.forceRemove", it) }
            call("aria2.changeGlobalOption", JSONObject().put("max-concurrent-downloads", limit))
        }
    }
}
