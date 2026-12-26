package io.github.gamesbyian.chunks.interop

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.RemoteTrafficHistory
import io.github.gamesbyian.chunks.rpc.Aria2Rpc
import java.io.File
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.URL
import java.security.MessageDigest
import java.util.Base64
import java.util.Random
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * O080 against real aria2 daemons that this test starts, restarts and stops itself. Needs CHUNKS_INTEROP_ARIA2C (the
 * program) and CHUNKS_INTEROP_TRACKER (tools/interop/loopback_tracker.py). Only the subject's own counters are read.
 */
@RunWith(RobolectricTestRunner::class)
class Aria2TrafficInteropTest {
    @get:Rule val temp = TemporaryFolder()
    private val program = System.getenv("CHUNKS_INTEROP_ARIA2C").orEmpty()
    private val tracker = System.getenv("CHUNKS_INTEROP_TRACKER").orEmpty()
    private val daemons = ArrayList<Daemon>()

    private inner class Daemon(name: String) {
        val home: File = temp.newFolder(name)
        private val port = ServerSocket(0).use { it.localPort }
        private val peerPort = ServerSocket(0).use { it.localPort }
        val url = "http://127.0.0.1:$port/jsonrpc"
        private var process: Process? = null

        fun start(vararg more: String) {
            val session = File(home, "session").apply { createNewFile() }
            process = ProcessBuilder(program, "--no-conf", "--enable-rpc", "--rpc-listen-port=$port", "--rpc-secret=$SECRET",
                "--dir=$home", "--listen-port=$peerPort", "--enable-dht=false", "--enable-dht6=false", "--bt-enable-lpd=false",
                "--enable-peer-exchange=false", "--seed-ratio=0", "--file-allocation=none", "--check-integrity=true",
                "--input-file=$session", "--save-session=$session", "--force-save=true", *more)
                .redirectErrorStream(true).redirectOutput(File(home, "log")).start()
            waitFor("aria2 answers") { call("aria2.getVersion"); true }
        }

        fun stop() {
            val running = process ?: return
            process = null
            runCatching { call("aria2.shutdown") }
            if (!running.waitFor(20, TimeUnit.SECONDS)) running.destroyForcibly().waitFor()
        }

        fun call(method: String, vararg params: Any): Any {
            val body = JSONObject().put("jsonrpc", "2.0").put("id", 1).put("method", method)
                .put("params", JSONArray().put("token:$SECRET").also { list -> params.forEach(list::put) })
            val connection = URL(url).openConnection() as HttpURLConnection
            connection.doOutput = true
            connection.outputStream.use { it.write(body.toString().encodeToByteArray()) }
            return JSONObject(connection.inputStream.readBytes().decodeToString()).get("result")
        }

        fun add(torrent: ByteArray) = call("aria2.addTorrent", Base64.getEncoder().encodeToString(torrent)) as String
        fun status(gid: String) = call("aria2.tellStatus", gid) as JSONObject
        fun completed(gid: String) = status(gid).getString("completedLength").toLong()
        fun sent(gid: String) = status(gid).getString("uploadLength").toLong()
    }

    @After fun stop() = daemons.forEach { it.stop() }

    private fun daemon(name: String) = Daemon(name).also { daemons += it; it.start() }

    private fun waitFor(what: String, condition: () -> Boolean) {
        val end = System.currentTimeMillis() + 60_000
        while (!runCatching(condition).getOrDefault(false)) {
            check(System.currentTimeMillis() < end) { "Timed out: $what" }
            Thread.sleep(200)
        }
    }

    private fun payload(seed: Long) = ByteArray(PIECES * PIECE).also { Random(seed).nextBytes(it) }

    private fun torrent(name: String, payload: ByteArray): ByteArray {
        val pieces = (0 until PIECES).map { MessageDigest.getInstance("SHA-1").digest(payload.copyOfRange(it * PIECE, (it + 1) * PIECE)) }
        return "d8:announce${tracker.length}:${tracker}4:infod6:lengthi${payload.size}e4:name${name.length}:${name}12:piece lengthi${PIECE}e6:pieces${PIECES * 20}:"
            .encodeToByteArray() + pieces.reduce(ByteArray::plus) + "ee".encodeToByteArray()
    }

    @Test fun onlyWhatARealAria2SentSinceTheLastCheckCounts() = runBlocking {
        assumeTrue("A real aria2 is not configured", program.isNotEmpty() && tracker.isNotEmpty())
        val history = RemoteTrafficHistory.Store(ApplicationProvider.getApplicationContext<Context>())
        var clock = 1_000_000_000L
        val subject = daemon("subject")
        fun check() = runBlocking {
            clock += HOUR
            assertTrue(history.addJobs("p", "b", clock, Aria2Rpc(subject.url, SECRET).jobTraffic()))
            RemoteTrafficHistory.report(history.samples("p", "b"), clock, 24 * HOUR)
                .also { assertNull("aria2 reports no received bytes", it.downloaded) }
        }
        val stamp = System.nanoTime()
        check()

        // Half of the payload is already there. aria2 checks it and calls it completed; no peer exists yet.
        val old = payload(stamp)
        val oldTorrent = torrent("old-$stamp", old)
        val half = old.size / 2
        File(subject.home, "old-$stamp").writeBytes(old.copyOf().also { it.fill(0, half) })
        val oldGid = subject.add(oldTorrent)
        waitFor("the existing half was checked") { subject.completed(oldGid) == half.toLong() }
        check().let { assertEquals(0L to 0, it.uploaded to it.resets) }
        println("CHUNKS_ARIA2_TRAFFIC: existing completed=$half counted_uploaded=0 downloaded=not_reported")

        // An ordinary download from a real seed is not a reported amount either.
        val fresh = payload(stamp + 1)
        val freshTorrent = torrent("new-$stamp", fresh)
        val peer = daemon("peer")
        File(peer.home, "new-$stamp").writeBytes(fresh)
        val seedGid = peer.add(freshTorrent)
        waitFor("the peer seeds") { peer.completed(seedGid) == fresh.size.toLong() }
        val freshGid = subject.add(freshTorrent)
        waitFor("downloaded") { subject.completed(freshGid) == fresh.size.toLong() }
        assertEquals(fresh.size.toLong(), peer.sent(seedGid))
        check().let { assertEquals(0L to 0, it.uploaded to it.resets) }
        println("CHUNKS_ARIA2_TRAFFIC: downloaded_from_peer=${fresh.size} counted_uploaded=0 downloaded=not_reported")

        // What the subject sends to a real peer is counted.
        val peerGid = peer.add(oldTorrent)
        waitFor("the peer got the half") { peer.completed(peerGid) == half.toLong() }
        val sent = subject.sent(oldGid)
        assertTrue("sent $sent", sent >= half)
        assertEquals(sent, check().uploaded)
        println("CHUNKS_ARIA2_TRAFFIC: sent=$sent counted_uploaded=$sent")

        // A pause hides the count and a resume brings it back. Neither is traffic.
        peer.stop()
        subject.call("aria2.forcePause", oldGid)
        waitFor("paused") { subject.status(oldGid).getString("status") == "paused" }
        val paused = subject.sent(oldGid)
        assertEquals(sent, check().uploaded)
        subject.call("aria2.unpause", oldGid)
        waitFor("resumed with its count") { subject.sent(oldGid) == sent }
        assertEquals(sent, check().uploaded)
        println("CHUNKS_ARIA2_TRAFFIC: paused_count=$paused resumed_count=$sent counted_uploaded=$sent")

        // A removed job leaves the total alone. Added again, it continues its old count from its control file.
        subject.call("aria2.forceRemove", oldGid)
        waitFor("removed") { subject.status(oldGid).getString("status") == "removed" }
        subject.call("aria2.removeDownloadResult", oldGid)
        assertEquals(sent, check().uploaded)
        val again = subject.add(oldTorrent)
        waitFor("the old count is back under a new number") { subject.sent(again) == sent }
        assertTrue(again != oldGid)
        assertEquals(sent, check().uploaded)
        println("CHUNKS_ARIA2_TRAFFIC: removed_and_added_count=$sent counted_uploaded=$sent")

        // A restarted daemon first lists the job paused with 0, then resumes its earlier count.
        subject.stop()
        subject.start("--pause=true")
        val restarted = check()
        assertEquals(sent to 1, restarted.uploaded to restarted.resets)
        val back = (subject.call("aria2.tellWaiting", 0, 10) as JSONArray).let { rows ->
            (0 until rows.length()).map(rows::getJSONObject).single { it.getJSONObject("bittorrent").getJSONObject("info").getString("name") == "old-$stamp" }
        }
        assertEquals("0", back.getString("uploadLength"))
        subject.call("aria2.unpause", back.getString("gid"))
        waitFor("the earlier run's count is back") { subject.sent(back.getString("gid")) == sent }
        val after = check()
        assertEquals(sent to 1, after.uploaded to after.resets)
        println("CHUNKS_ARIA2_TRAFFIC: restart_paused_count=0 resumed_count=$sent counted_uploaded=$sent gaps=1")
    }

    private companion object {
        const val SECRET = "chunks-traffic-fixture"
        const val PIECE = 65_536
        const val PIECES = 16
        const val HOUR = 3_600_000L
    }
}
