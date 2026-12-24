package io.github.gamesbyian.chunks.rpc

import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import java.security.SecureRandom
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Reorders running downloads on REAL daemons (tools/interop/start_local_clients.sh). Skipped when not configured. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RunningQueueInteropTest {
    private fun env(kind: String, name: String) = System.getenv("CHUNKS_INTEROP_${kind}_$name").orEmpty()

    @Test fun transmission() = journey("TRANSMISSION") { TransmissionClient(it) }
    @Test fun qbittorrent() = journey("QBITTORRENT") { QBittorrentClient(it) }
    @Test fun deluge() = journey("DELUGE") {
        DelugeClient(it, DelugeReadOnlyRpc(it, "unselected").registeredDaemonIds().single())
    }

    private fun journey(kind: String, connect: suspend (RemoteCredentials) -> TorrentClient): Unit = runBlocking {
        assumeTrue("Real $kind not configured", env(kind, "URL").isNotBlank())
        val client = connect(RemoteCredentials(env(kind, "URL"), env(kind, "USER"), env(kind, "PASS")))
        val queue = client as ReviewedQueueClient
        val hashes = ArrayList<String>()
        try {
            repeat(3) { index ->
                val name = "chunks-running-" + java.lang.Long.toString(System.nanoTime(), 36)
                val bytes = ByteArray(64 * 1024).also(SecureRandom()::nextBytes)
                val source = ClientAddSource.TorrentFile(TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request(name,
                    listOf(TorrentMetainfoBuilder.Entry(listOf(name), bytes.size.toLong()) { bytes.inputStream() }),
                    trackerTiers = emptyList(), pieceLength = 16 * 1024, private = true)).torrent)
                // The second job stays stopped between two running ones.
                client.add(ClientAddRequest(source, null, startNow = index != 1))
                hashes += source.infoHash
            }
            suspend fun settled(): ReviewedQueueRoster {
                repeat(40) {
                    val seen = client.torrents().filter { it.hash in hashes }.associate { it.hash to it.runState }
                    val roster = runCatching { queue.queueRoster() }.getOrNull()
                    if (roster != null && seen[hashes[1]] == ClientRunState.STOPPED && roster.notStopped >= 2 &&
                        hashes.all { roster.position(it) != null }) return roster
                    delay(250)
                }
                return queue.queueRoster()
            }
            var written = 0
            suspend fun move(from: ReviewedQueueRoster, to: QueueOrderMove) =
                withContext(ClientOperationWriteBoundary { written++ }) { queue.moveInStoppedQueue(hashes[2], from, to) }
            val before = settled()
            assertFalse(before.allStopped)
            val front = move(before, QueueOrderMove.FRONT)
            assertTrue("$kind front: $front", front is ClientOperationOutcome.Verified)
            val moved = queue.queueRoster()
            assertEquals(1, moved.position(hashes[2]))
            assertTrue(move(before, QueueOrderMove.BACK) is ClientOperationOutcome.Refused)
            val back = move(moved, QueueOrderMove.BACK)
            assertTrue("$kind back: $back", back is ClientOperationOutcome.Verified)
            assertEquals(2, written)
            assertEquals(before, queue.queueRoster())
            assertEquals(ClientRunState.STOPPED, client.torrents().single { it.hash == hashes[1] }.runState)
            println("CHUNKS_RUNNING_QUEUE: $kind moved a running download to the front and back; the stopped job stayed stopped")
        } finally {
            hashes.forEach { runCatching { client.remove(it, deleteData = true) } }
        }
    }

    /** O029/O137: a v2 and a hybrid job share the queue, and each can move under its whole identity. */
    @Test fun qbittorrentMovesV2AndHybridJobs(): Unit = runBlocking {
        assumeTrue("Real qBittorrent not configured", env("QBITTORRENT", "URL").isNotBlank())
        val url = env("QBITTORRENT", "URL").trimEnd('/')
        val client = QBittorrentClient(RemoteCredentials(env("QBITTORRENT", "URL"), env("QBITTORRENT", "USER"), env("QBITTORRENT", "PASS")))
        var cookie = ""
        fun post(path: String, type: String, body: ByteArray): String =
            (java.net.URL("$url/api/v2/$path").openConnection() as java.net.HttpURLConnection).run {
                requestMethod = "POST"; doOutput = true
                setRequestProperty("Content-Type", type); setRequestProperty("Referer", url)
                if (cookie.isNotEmpty()) setRequestProperty("Cookie", cookie)
                outputStream.use { it.write(body) }
                getHeaderField("Set-Cookie")?.let { cookie = it.substringBefore(';') }
                inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
            }
        fun form(vararg fields: Pair<String, String>) = fields.joinToString("&") {
            "${it.first}=${java.net.URLEncoder.encode(it.second, "UTF-8")}" }.toByteArray()
        val formType = "application/x-www-form-urlencoded"
        post("auth/login", formType, form("username" to env("QBITTORRENT", "USER"), "password" to env("QBITTORRENT", "PASS")))
        val locators = ArrayList<String>()
        try {
            // Three stopped, empty jobs: v1, v2 and hybrid.
            for (kind in 0..2) {
                val name = "chunks-typed-queue-" + java.lang.Long.toString(System.nanoTime(), 36)
                val bytes = ByteArray(64 * 1024).also(SecureRandom()::nextBytes)
                val request = TorrentMetainfoBuilder.Request(name,
                    listOf(TorrentMetainfoBuilder.Entry(listOf(name), bytes.size.toLong()) { bytes.inputStream() }),
                    trackerTiers = emptyList(), pieceLength = 16 * 1024, hybrid = kind == 2)
                val torrent = if (kind == 0) TorrentMetainfoBuilder.build(request).torrent
                    else TorrentMetainfoBuilder.buildForShare(request, v2Only = kind == 1).torrent
                locators += if (kind == 0) ClientAddSource.TorrentFile(torrent).infoHash
                    else requireNotNull(TorrentMetainfoReader.inspectV2(torrent).identity.v2).take(40)
                val part = { field: String -> "--x7\r\nContent-Disposition: form-data; name=\"$field\"\r\n\r\ntrue\r\n" }
                assertEquals("Ok.", post("torrents/add", "multipart/form-data; boundary=x7", (part("paused") + part("stopped") +
                    "--x7\r\nContent-Disposition: form-data; name=\"torrents\"; filename=\"a.torrent\"\r\n" +
                    "Content-Type: application/x-bittorrent\r\n\r\n").toByteArray() + torrent + "\r\n--x7--\r\n".toByteArray()))
            }
            suspend fun registered(at: Int) = client.torrents().singleOrNull { it.hash == locators[at] }?.reportedBep52
            suspend fun roster(): ReviewedQueueRoster {
                repeat(40) {
                    val seen = runCatching { client.queueRoster() }.getOrNull()
                    val settled = client.torrents().filter { it.hash in locators }.all { it.runState == ClientRunState.STOPPED }
                    if (settled && seen != null && locators.all { seen.position(it) != null }) return seen
                    delay(250)
                }
                return client.queueRoster()
            }
            roster()
            var written = 0
            withContext(ClientOperationWriteBoundary { written++ }) {
                val past = client.moveInStoppedQueue(locators[0], roster(), QueueOrderMove.BACK)
                assertTrue("v1 past typed jobs: $past", past is ClientOperationOutcome.Verified)
                for (at in 1..2) {
                    val registration = requireNotNull(registered(at))
                    val review = roster()
                    val target = if (review.position(locators[at]) == 1) QueueOrderMove.BACK else QueueOrderMove.FRONT
                    val moved = client.moveReportedInQueue(registration, review, target)
                    assertTrue("typed job $at: $moved", moved is ClientOperationOutcome.Verified)
                    assertEquals(if (target == QueueOrderMove.FRONT) 1 else review.size, client.queueRoster().position(locators[at]))
                }
            }
            assertEquals(3, written)
            println("CHUNKS_RUNNING_QUEUE: qBittorrent moved a v2 and a hybrid job, and a v1 job past both")
        } finally {
            runCatching { post("torrents/delete", formType, form("hashes" to locators.joinToString("|"), "deleteFiles" to "true")) }
        }
    }
}
