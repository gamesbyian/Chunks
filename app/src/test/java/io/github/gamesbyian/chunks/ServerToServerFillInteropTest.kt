package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.engine.DesktopLibtorrent
import io.github.gamesbyian.chunks.engine.ResumeHostOsShadow
import io.github.gamesbyian.chunks.model.TorrentIdentity
import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import io.github.gamesbyian.chunks.rpc.ClientAddRequest
import io.github.gamesbyian.chunks.rpc.ClientAddSource
import io.github.gamesbyian.chunks.rpc.ClientOperations
import io.github.gamesbyian.chunks.rpc.DelugeClient
import io.github.gamesbyian.chunks.rpc.DelugeReadOnlyRpc
import io.github.gamesbyian.chunks.rpc.QBittorrentClient
import io.github.gamesbyian.chunks.rpc.RTorrentClientAdapter
import io.github.gamesbyian.chunks.rpc.RTorrentRemote
import io.github.gamesbyian.chunks.rpc.RemoteCredentials
import io.github.gamesbyian.chunks.rpc.TorrentClient
import io.github.gamesbyian.chunks.rpc.TransmissionClient
import java.io.File
import java.net.InetAddress
import java.security.SecureRandom
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.libtorrent4j.TorrentBuilder
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** O181 against REAL daemons (tools/interop/start_local_clients.sh): one client's empty job completes from another's. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35], shadows = [ResumeHostOsShadow::class])
class ServerToServerFillInteropTest {
    @get:Rule val temp = TemporaryFolder()
    private fun env(kind: String, name: String) = System.getenv("CHUNKS_INTEROP_${kind}_$name").orEmpty()
    private val here: (String) -> List<InetAddress> = { listOf(InetAddress.getByName(it)) }

    private fun connect(kind: String): TorrentClient {
        assumeTrue("Real $kind not configured", env(kind, "URL").isNotBlank() && env(kind, "PAYLOAD_DIR").isNotBlank())
        val login = RemoteCredentials(env(kind, "URL"), env(kind, "USER"), env(kind, "PASS"))
        return when (kind) {
            "TRANSMISSION" -> TransmissionClient(login)
            "QBITTORRENT" -> QBittorrentClient(login)
            "DELUGE" -> DelugeClient(login, runBlocking { DelugeReadOnlyRpc(login, "unselected").registeredDaemonIds().single() })
            else -> RTorrentClientAdapter(RTorrentRemote(login))
        }
    }

    private val bytes = ByteArray(8 * 32768 + 77).also(SecureRandom()::nextBytes)
    private val name = "s2s-" + java.lang.Long.toString(System.nanoTime() and Long.MAX_VALUE, 36) + ".bin"

    private fun v1(private: Boolean = false): ByteArray {
        val file = File(temp.newFolder(), name).apply { writeBytes(bytes) }
        return TorrentBuilder().path(file).pieceSize(32768).flags(TorrentBuilder.V1_ONLY).setPrivate(private)
            .addTracker("http://127.0.0.1:9/announce").generate().entry().bencode()
    }

    @Test fun qbittorrentFromTransmission() = fills("QBITTORRENT", "TRANSMISSION", "QBITTORRENT")
    /** Transmission takes no peer address, so the one that holds the pieces is asked to connect to it. */
    @Test fun transmissionFromQbittorrent() = fills("TRANSMISSION", "QBITTORRENT", "QBITTORRENT")
    @Test fun delugeFromRtorrent() = fills("DELUGE", "RTORRENT", "DELUGE")
    @Test fun rtorrentFromDeluge() = fills("RTORRENT", "DELUGE", "RTORRENT")

    /** qBittorrent lists a hybrid by its shortened v2 hash and Transmission by its v1 hash: still one torrent. */
    @Test fun hybridAcrossDifferentNames() {
        val meta = TorrentMetainfoBuilder.buildForShare(TorrentMetainfoBuilder.Request(name,
            listOf(TorrentMetainfoBuilder.Entry(listOf(name), bytes.size.toLong()) { bytes.inputStream() }),
            pieceLength = 32768, hybrid = true), false).torrent
        val identity = TorrentMetainfoReader.inspectV2(meta).identity
        DesktopLibtorrent.ensureLoaded()
        fills("QBITTORRENT", "TRANSMISSION", "QBITTORRENT", meta, identity)
    }

    @Test fun aPrivateTorrentIsRefusedAndNothingArrives() = withJobs("QBITTORRENT", "TRANSMISSION", v1(private = true)) { to, from, _ ->
        val plan = ServerToServerFill.plan(to, from, null, here)
        assertTrue("$plan", plan is ServerToServerFill.Refused && "private" in plan.reason)
        delay(2_000)
        assertEquals(0L, to.transfer()!!.completedBytes)
    }

    private fun fills(receiver: String, donor: String, asked: String, meta: ByteArray = v1(), identity: TorrentIdentity? = null) =
        withJobs(receiver, donor, meta, identity) { to, from, written ->
            val nothing = ServerToServerFill.plan(from, to, null, here)
            assertTrue("a complete client needs nothing", nothing is ServerToServerFill.Refused)
            val plan = ServerToServerFill.plan(to, from, null, here)
            assertTrue((plan as? ServerToServerFill.Refused)?.reason, plan is ServerToServerFill.Ready)
            plan as ServerToServerFill.Ready
            assertEquals(asked, plan.dials.first().asked.label)
            assertEquals(env(plan.dials.first().other.label, "PEER_PORT").toInt(), plan.dials.first().port)
            assertEquals(0L, plan.receiverBytes)
            val changed = ServerToServerFill.send(plan, { false }, 100, 1)
            assertEquals("A client changed. Check again.", changed)
            assertEquals(0L, to.transfer()!!.completedBytes)
            val said = ServerToServerFill.send(plan, waitMs = 500, idleRounds = 120)
            assertTrue(said, said.startsWith("$receiver now has everything it asked for"))
            for (i in 0 until 40) { if (written.isFile && written.readBytes().contentEquals(bytes)) break; delay(500) }
            assertArrayEquals(bytes, written.readBytes())
            println("CHUNKS_SERVER_FILL: to=$receiver from=$donor asked=$asked bytes_identical=true")
        }

    private fun withJobs(receiver: String, donor: String, meta: ByteArray, named: TorrentIdentity? = null,
                         body: suspend (ServerToServerFill.Job, ServerToServerFill.Job, File) -> Unit): Unit = runBlocking {
        DesktopLibtorrent.ensureLoaded()
        val identity = named ?: TorrentIdentity(ClientAddSource.TorrentFile(meta).infoHash, null)
        val sides = listOf(receiver, donor).map { it to connect(it) }
        val places = sides.map { (kind, _) -> File(env(kind, "PAYLOAD_DIR"), "s2s-" + name.take(12)).apply { mkdirs() } }
        File(places[1], name).writeBytes(bytes)
        try {
            val jobs = sides.mapIndexed { i, (kind, client) ->
                add(kind, client, meta, places[i].canonicalPath, identity)
                var job: ServerToServerFill.Job? = null
                for (n in 0 until 40) { job = ServerToServerFill.find(client, kind, "127.0.0.1", identity); if (job != null) break; delay(250) }
                requireNotNull(job) { "$kind did not list the torrent" }
            }
            if (jobs[1].transfer()!!.let { it.completedBytes != it.totalBytes }) sides[1].second.recheck(jobs[1].hash)
            for (n in 0 until 120) {
                val a = jobs[0].transfer(); val b = jobs[1].transfer()
                if (a?.runState?.name == "DOWNLOADING" && b?.runState?.name == "SEEDING" && b.completedBytes == bytes.size.toLong()) break
                delay(250)
            }
            body(jobs[0], jobs[1], File(places[0], name))
        } finally {
            sides.forEach { (kind, client) -> runCatching {
                ServerToServerFill.find(client, kind, null, identity)?.let { drop(kind, client, it.hash) } } }
            places.forEach { it.deleteRecursively() }
        }
    }

    private suspend fun add(kind: String, client: TorrentClient, meta: ByteArray, place: String, identity: TorrentIdentity) {
        // Chunks adds a hybrid only to clients that name its full identity, so this one goes in the way its own web page would.
        if (kind == "TRANSMISSION" && identity.v2 != null) return transmissionAdd(meta, place)
        if (kind != "QBITTORRENT" || identity.v2 == null) {
            ClientOperations(client, 60, 500).add(ClientAddRequest(ClientAddSource.TorrentFile(meta), place, startNow = true))
            return
        }
        assertEquals("Ok.", post("torrents/add", "multipart/form-data; boundary=x7", ("--x7\r\nContent-Disposition: form-data; " +
            "name=\"savepath\"\r\n\r\n$place\r\n--x7\r\nContent-Disposition: form-data; name=\"torrents\"; filename=\"a.torrent\"\r\n" +
            "Content-Type: application/x-bittorrent\r\n\r\n").toByteArray() + meta + "\r\n--x7--\r\n".toByteArray()))
    }

    private suspend fun drop(kind: String, client: TorrentClient, hash: String) {
        if (kind == "QBITTORRENT") post("torrents/delete", FORM, "hashes=$hash&deleteFiles=false".toByteArray())
        else ClientOperations(client, 60, 500).remove(hash, deleteData = false)
    }

    private fun transmissionAdd(meta: ByteArray, place: String) {
        val body = org.json.JSONObject().put("method", "torrent-add").put("arguments", org.json.JSONObject().put("download-dir", place)
            .put("metainfo", java.util.Base64.getEncoder().encodeToString(meta))).toString().toByteArray()
        val login = java.util.Base64.getEncoder().encodeToString("${env("TRANSMISSION", "USER")}:${env("TRANSMISSION", "PASS")}".toByteArray())
        fun ask(session: String?) = (java.net.URL(env("TRANSMISSION", "URL")).openConnection() as java.net.HttpURLConnection).apply {
            requestMethod = "POST"; doOutput = true
            setRequestProperty("Authorization", "Basic $login")
            session?.let { setRequestProperty("X-Transmission-Session-Id", it) }
            outputStream.use { it.write(body) }
        }
        val session = ask(null).run { responseCode; getHeaderField("X-Transmission-Session-Id") }
        val reply = ask(session).inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
        assertTrue(reply, "torrent-added" in reply)
    }

    private var cookie = ""
    private fun post(path: String, type: String, body: ByteArray): String {
        if (cookie.isEmpty() && path != "auth/login") post("auth/login", FORM,
            "username=${env("QBITTORRENT", "USER")}&password=${env("QBITTORRENT", "PASS")}".toByteArray())
        val url = env("QBITTORRENT", "URL").trimEnd('/')
        return (java.net.URL("$url/api/v2/$path").openConnection() as java.net.HttpURLConnection).run {
            requestMethod = "POST"; doOutput = true
            setRequestProperty("Content-Type", type); setRequestProperty("Referer", url)
            if (cookie.isNotEmpty()) setRequestProperty("Cookie", cookie)
            outputStream.use { it.write(body) }
            getHeaderField("Set-Cookie")?.let { cookie = it.substringBefore(';') }
            inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
        }
    }
    private companion object { const val FORM = "application/x-www-form-urlencoded" }
}
