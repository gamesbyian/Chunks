package io.github.gamesbyian.chunks.rpc

import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.SecureRandom
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Starting a download on a real qBittorrent whose queue is full (tools/interop/start_local_clients.sh). */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class QBittorrentFullQueueInteropTest {
    private fun env(name: String) = System.getenv("CHUNKS_INTEROP_QBITTORRENT_$name").orEmpty()
    private var cookie = ""

    private fun call(path: String, vararg fields: Pair<String, String>): String =
        (URL("${env("URL").trimEnd('/')}/api/v2/$path").openConnection() as HttpURLConnection).run {
            setRequestProperty("Referer", env("URL"))
            if (cookie.isNotEmpty()) setRequestProperty("Cookie", cookie)
            if (fields.isNotEmpty()) {
                requestMethod = "POST"; doOutput = true
                setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
                outputStream.use { out -> out.write(fields.joinToString("&") {
                    "${it.first}=${URLEncoder.encode(it.second, "UTF-8")}" }.toByteArray()) }
            }
            getHeaderField("Set-Cookie")?.let { cookie = it.substringBefore(';') }
            inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
        }

    @Test fun aDownloadWaitsIsForcedOrTakesAPlaceInAFullQueue(): Unit = runBlocking {
        assumeTrue("Real QBITTORRENT not configured", env("URL").isNotBlank())
        val client = QBittorrentClient(RemoteCredentials(env("URL"), env("USER"), env("PASS")))
        call("auth/login", "username" to env("USER"), "password" to env("PASS"))
        val version = call("app/version")
        val keys = listOf("queueing_enabled", "max_active_downloads", "max_active_uploads", "max_active_torrents", "dont_count_slow_torrents")
        val prior = JSONObject(call("app/preferences")).let { all -> JSONObject().apply { keys.forEach { put(it, all.get(it)) } } }
        val hashes = ArrayList<String>()
        // Other interop classes share this disposable client. A job one of them left running waits in this small
        // queue, and a review rightly refuses a queue that is already waiting. Those jobs rest until this is done.
        val legacy = version.startsWith("v4")
        val resting = org.json.JSONArray(call("torrents/info")).let { rows -> (0 until rows.length()).map(rows::getJSONObject) }
            .filterNot { row -> row.getString("state").let { it.startsWith("paused") || it.startsWith("stopped") } }
            .joinToString("|") { it.getString("hash") }
        try {
            if (resting.isNotEmpty()) call(if (legacy) "torrents/pause" else "torrents/stop", "hashes" to resting)
            call("app/setPreferences", "json" to JSONObject().put("queueing_enabled", true).put("max_active_downloads", 2)
                .put("max_active_uploads", 2).put("max_active_torrents", 2).put("dont_count_slow_torrents", false).toString())
            repeat(3) { index ->
                val name = "queue-$index-" + java.lang.Long.toString(System.nanoTime(), 36)
                val data = ByteArray(40_000).also(SecureRandom()::nextBytes)
                val made = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request(name,
                    listOf(TorrentMetainfoBuilder.Entry(listOf(name), data.size.toLong()) { data.inputStream() }), pieceLength = 16384))
                client.add(ClientAddRequest(ClientAddSource.TorrentFile(made.torrent), directory = null, startNow = false))
                hashes += made.infoHashV1
            }
            suspend fun observe(hash: String, state: ClientRunState) {
                for (i in 0 until 80) { if (client.torrentIfSettled(hash)?.runState == state) return; delay(250) }
                assertEquals(state, client.torrent(hash)?.runState)
            }
            hashes.forEach { observe(it, ClientRunState.STOPPED) }
            val target = hashes.last()
            assertNull("a free place needs no review", client.reviewAdmission(target))
            hashes.take(2).forEach { client.setStarted(it, true); observe(it, ClientRunState.DOWNLOADING) }

            suspend fun step(review: RemoteAdmission, mode: RemoteAdmission.Mode, held: Set<String> = emptySet(),
                done: Set<String> = emptySet(), remove: Set<String> = emptySet()) =
                withContext(RemoteWriteOwnerFence { true } + ClientOperationWriteBoundary { }) {
                    client.applyAdmissionStep(review, mode, held, done, remove)
                }
            for (mode in listOf(RemoteAdmission.Mode.WAIT, RemoteAdmission.Mode.FORCE)) {
                val plan = requireNotNull(client.reviewAdmission(target))
                assertTrue(plan.canWait && plan.canForce)
                val done = step(plan, mode)
                assertTrue("$mode $done", done is ClientOperationOutcome.Verified)
                if (mode == RemoteAdmission.Mode.WAIT) observe(target, ClientRunState.QUEUED)
                client.setStarted(target, false)
                observe(target, ClientRunState.STOPPED)
                call("torrents/setForceStart", "hashes" to target, "value" to "false")
                client.setStarted(target, false)
                observe(target, ClientRunState.STOPPED)
            }
            val plan = requireNotNull(client.reviewAdmission(target))
            val held = setOf(hashes[1])
            if (plan.stopOnly) assertTrue(step(plan, RemoteAdmission.Mode.MAKE_ROOM, held, remove = held) is ClientOperationOutcome.Refused)
            val stopped = step(plan, RemoteAdmission.Mode.MAKE_ROOM, held)
            assertTrue("$stopped", stopped is ClientOperationOutcome.Verified)
            val started = step(plan, RemoteAdmission.Mode.MAKE_ROOM, held, held)
            assertTrue("$started", started is ClientOperationOutcome.Verified)
            observe(hashes[0], ClientRunState.DOWNLOADING)
            observe(hashes[1], ClientRunState.STOPPED)
            observe(target, ClientRunState.DOWNLOADING)
            val again = step(plan, RemoteAdmission.Mode.WAIT)
            assertTrue("an old review sends nothing: $again", again is ClientOperationOutcome.Refused)
            hashes.forEach { assertNotNull(client.torrent(it)) }
            println("CHUNKS_QBITTORRENT_FULL_QUEUE: version=$version waited=true forced=true made_room=true stop_only=${plan.stopOnly}")
        } finally {
            hashes.forEach { runCatching { call("torrents/delete", "hashes" to it, "deleteFiles" to "true") } }
            call("app/setPreferences", "json" to prior.toString())
            if (resting.isNotEmpty()) call(if (legacy) "torrents/resume" else "torrents/start", "hashes" to resting)
        }
    }
}
