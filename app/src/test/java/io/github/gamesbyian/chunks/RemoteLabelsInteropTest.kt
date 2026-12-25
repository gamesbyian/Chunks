package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import io.github.gamesbyian.chunks.model.RemoteBackendKind
import io.github.gamesbyian.chunks.rpc.ClientAddRequest
import io.github.gamesbyian.chunks.rpc.ClientAddSource
import io.github.gamesbyian.chunks.rpc.ClientLabelField
import io.github.gamesbyian.chunks.rpc.ClientOperationOutcome
import io.github.gamesbyian.chunks.rpc.ClientOperations
import io.github.gamesbyian.chunks.rpc.DelugeClient
import io.github.gamesbyian.chunks.rpc.DelugeReadOnlyRpc
import io.github.gamesbyian.chunks.rpc.QBittorrentClient
import io.github.gamesbyian.chunks.rpc.QBittorrentReadOnlyRpc
import io.github.gamesbyian.chunks.rpc.RTorrentClientAdapter
import io.github.gamesbyian.chunks.rpc.RTorrentRemote
import io.github.gamesbyian.chunks.rpc.RemoteCredentials
import io.github.gamesbyian.chunks.rpc.TorrentClient
import io.github.gamesbyian.chunks.rpc.TransmissionClient
import io.github.gamesbyian.chunks.rpc.TransmissionReadOnlyRpc
import io.github.gamesbyian.chunks.rpc.torrentIfSettled
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.SecureRandom
import java.util.zip.GZIPInputStream
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * O014 against REAL clients (tools/interop/start_local_clients.sh): one disposable stopped job gains and loses each kind of
 * label its client has. Skipped per backend without its CHUNKS_INTEROP_* settings. Removes only what it made.
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class RemoteLabelsInteropTest {
    @Test fun transmission(): Unit = journey(RemoteBackendKind.TRANSMISSION)
    @Test fun qbittorrent(): Unit = journey(RemoteBackendKind.QBITTORRENT)
    @Test fun deluge(): Unit = journey(RemoteBackendKind.DELUGE)
    @Test fun rtorrent(): Unit = journey(RemoteBackendKind.RTORRENT)

    private var cookie = ""
    private fun env(kind: RemoteBackendKind, name: String) = System.getenv("CHUNKS_INTEROP_${kind.name}_$name").orEmpty()

    private fun post(address: String, type: String, body: String): String =
        (URL(address).openConnection() as HttpURLConnection).run {
            requestMethod = "POST"; doOutput = true
            setRequestProperty("Content-Type", type); setRequestProperty("Referer", address)
            if (cookie.isNotEmpty()) setRequestProperty("Cookie", cookie)
            outputStream.use { it.write(body.toByteArray()) }
            getHeaderField("Set-Cookie")?.let { cookie = it.substringBefore(';') }
            (if (contentEncoding == "gzip") GZIPInputStream(inputStream) else inputStream).use { it.readBytes().toString(Charsets.UTF_8) }
        }

    private fun qb(path: String, vararg fields: Pair<String, String>) = RemoteBackendKind.QBITTORRENT.let { kind ->
        post("${env(kind, "URL").trimEnd('/')}/api/v2/$path", "application/x-www-form-urlencoded",
            fields.joinToString("&") { "${it.first}=${URLEncoder.encode(it.second, "UTF-8")}" })
    }

    private fun deluge(method: String, vararg params: Any): Any? = JSONObject(post(env(RemoteBackendKind.DELUGE, "URL"), "application/json",
        JSONObject().put("method", method).put("params", JSONArray(params.toList())).put("id", 1).toString())).let {
        check(it.isNull("error")) { "$method was refused" }
        it.opt("result")
    }

    private fun journey(kind: RemoteBackendKind): Unit = runBlocking {
        assumeTrue("Real ${kind.name} client not configured", env(kind, "URL").isNotBlank() && env(kind, "PAYLOAD_DIR").isNotBlank())
        val credentials = RemoteCredentials(env(kind, "URL"), env(kind, "USER"), env(kind, "PASS"))
        val daemon = if (kind == RemoteBackendKind.DELUGE) env(kind, "DAEMON_ID").ifBlank {
            DelugeReadOnlyRpc(credentials, "unselected").registeredDaemonIds().single() } else ""
        val client: TorrentClient = when (kind) {
            RemoteBackendKind.TRANSMISSION -> TransmissionClient(credentials)
            RemoteBackendKind.QBITTORRENT -> QBittorrentClient(credentials)
            RemoteBackendKind.DELUGE -> DelugeClient(credentials, daemon)
            else -> RTorrentClientAdapter(RTorrentRemote(credentials))
        }
        val ops = ClientOperations(client, 60, 500)
        val version = ops.session().version
        val unique = System.nanoTime().toString(36)
        val bytes = ByteArray(40_000).also(SecureRandom()::nextBytes)
        val torrent = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request("chunks-labels-$unique",
            listOf(TorrentMetainfoBuilder.Entry(listOf("chunks-labels-$unique"), bytes.size.toLong()) { bytes.inputStream() }),
            trackerTiers = listOf(listOf("http://127.0.0.1:1/announce")), pieceLength = 16 * 1024))
        val hash = torrent.infoHashV1
        val plain = "tv-$unique"
        val ruled = "ruled-$unique"
        var added = false
        var plugin = false
        try {
            val outcome = ops.add(ClientAddRequest(ClientAddSource.TorrentFile(torrent.torrent), env(kind, "PAYLOAD_DIR"), startNow = false))
            added = outcome !is ClientOperationOutcome.Refused
            assertTrue("$outcome", added)
            for (i in 0 until 40) { if (client.torrentIfSettled(hash) != null) break; delay(250) }
            when (kind) {
                RemoteBackendKind.QBITTORRENT -> {
                    qb("auth/login", "username" to env(kind, "USER"), "password" to env(kind, "PASS"))
                }
                RemoteBackendKind.DELUGE -> {
                    client.torrents()
                    check(deluge("auth.login", env(kind, "PASS")) == true)
                    assertNull("no labels without the plugin", client.labels(hash))
                    assertNull(DelugeReadOnlyRpc(credentials, daemon).inspect().torrents.single { it.hash == hash }.labels)
                    plugin = true
                    deluge("core.enable_plugin", "Label")
                    delay(1_000)
                    deluge("label.add", ruled)
                    deluge("label.set_options", ruled, JSONObject().put("apply_max", true).put("max_upload_speed", 5))
                }
                else -> Unit
            }
            suspend fun field(word: String): ClientLabelField = requireNotNull(client.labels(hash)).single { it.word == word }
            suspend fun change(word: String, label: String, on: Boolean) =
                RemoteLabels.change(client, null, hash, field(word), label, on)
            suspend fun listed(): List<String>? = when (kind) {
                RemoteBackendKind.TRANSMISSION -> TransmissionReadOnlyRpc(credentials).inspect().torrents.single { it.hash == hash }.labels
                RemoteBackendKind.QBITTORRENT -> QBittorrentReadOnlyRpc(credentials).inspect().torrents.single { it.hash == hash }.labels
                RemoteBackendKind.DELUGE -> DelugeReadOnlyRpc(credentials, daemon).inspect().torrents.single { it.hash == hash }.labels
                else -> RTorrentRemote(credentials).let { remote ->
                    val whole = remote.listTransfersWithMetadata("main").single { it.hash.equals(hash, true) }.label
                    assertEquals(whole, remote.listTransfersPaged("main", includeMetadata = true).single { it.hash.equals(hash, true) }.label)
                    whole?.let { listOf(it).filter(String::isNotEmpty) }
                }
            }
            val words = requireNotNull(client.labels(hash)).map { it.word }
            assertEquals(emptyList<String>(), listed())
            for (word in words) {
                val empty = field(word)
                assertEquals(emptyList<String>(), empty.values)
                val (first, second) = when {
                    kind == RemoteBackendKind.DELUGE -> plain to "$plain-new"
                    empty.createdFirst -> plain to "$plain/new"
                    else -> "tv é & 100% + $unique" to "second/$unique"
                }
                assertEquals(RemotePeerBans.Result.Verified, change(word, first, true))
                assertEquals(listOf(first), field(word).values)
                assertTrue("in the list to choose from", first in field(word).known)
                // Deluge's Web UI answers list reads from a short cache.
                for (i in 0 until 20) { if (listed() == listOf(first)) break; delay(250) }
                assertEquals("shown in the transfer list", listOf(first), listed())
                assertTrue("an old view", RemoteLabels.change(client, null, hash, empty, second, true) is RemotePeerBans.Result.Refused)
                assertEquals(RemotePeerBans.Result.Verified, change(word, second, true))
                assertEquals(if (empty.single) setOf(second) else setOf(first, second), field(word).values.toSet())
                if (empty.plainNames) assertTrue(change(word, "Not Plain", true) is RemotePeerBans.Result.Refused)
                if (empty.createdFirst) {
                    // The two above did not exist on this client before.
                    assertTrue(empty.creates(first) && empty.creates(second))
                    assertTrue(field(word).known.containsAll(listOf(first, second)))
                }
                if (!empty.single) assertTrue(change(word, "a,b", true) is RemotePeerBans.Result.Refused)
                assertEquals(RemotePeerBans.Result.Verified, change(word, second, false))
                assertEquals(if (empty.single) emptyList() else listOf(first), field(word).values)
                if (!empty.single) assertEquals(RemotePeerBans.Result.Verified, change(word, first, false))
            }
            // The same label, as the Add form sets it on a verified new job.
            assertEquals("Client shows the ${AddClientLabel.word(client)} “$plain”.",
                AddClientLabel.apply(client, null, hash, plain, "Client", { true }))
            val set = requireNotNull(client.labels(hash)).single { plain in it.values }
            assertEquals(RemotePeerBans.Result.Verified, RemoteLabels.change(client, null, hash, set, plain, false))
            if (kind == RemoteBackendKind.DELUGE) {
                assertTrue("a label with limits", change("label", ruled, true) is RemotePeerBans.Result.Refused)
                assertEquals(emptyList<String>(), field("label").values)
            }
            if (kind == RemoteBackendKind.QBITTORRENT) {
                qb("torrents/setAutoManagement", "hashes" to hash, "enable" to "true")
                for (i in 0 until 20) { if (field("category").locked != null) break; delay(250) }
                assertTrue("a category that could move files", change("category", plain, true) is RemotePeerBans.Result.Refused)
                assertEquals(emptyList<String>(), field("category").values)
            }
            println("CHUNKS_REMOTE_LABELS: ${kind.name} version=$version fields=${words.joinToString("+")}")
        } finally {
            if (added) runCatching { client.remove(hash, deleteData = false) }
            if (kind == RemoteBackendKind.QBITTORRENT) {
                runCatching { qb("torrents/removeCategories", "categories" to "$plain/new\n$plain") }
                runCatching { qb("torrents/deleteTags", "tags" to "tv é & 100% + $unique,second/$unique") }
            }
            if (plugin) {
                listOf(plain, "$plain-new", ruled).forEach { runCatching { deluge("label.remove", it) } }
                runCatching { deluge("core.disable_plugin", "Label") }
            }
        }
    }
}
