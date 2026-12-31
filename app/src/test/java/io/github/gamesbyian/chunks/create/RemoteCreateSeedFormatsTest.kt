package io.github.gamesbyian.chunks.create

import io.github.gamesbyian.chunks.rpc.ClientOperations
import io.github.gamesbyian.chunks.rpc.ClientRunState
import io.github.gamesbyian.chunks.rpc.QBittorrentClient
import io.github.gamesbyian.chunks.rpc.QBittorrentReadOnlyRpc
import io.github.gamesbyian.chunks.rpc.RTorrentClientAdapter
import io.github.gamesbyian.chunks.rpc.RTorrentRemote
import io.github.gamesbyian.chunks.rpc.RemoteCredentials
import io.github.gamesbyian.chunks.rpc.TorrentClient
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import io.github.gamesbyian.chunks.rpc.TransmissionClient
import io.github.gamesbyian.chunks.storage.SeedUpload
import io.github.gamesbyian.chunks.storage.WebDavDelivery
import io.github.gamesbyian.chunks.storage.WebDavLoopback
import io.github.gamesbyian.chunks.storage.WebDavPlace
import io.github.gamesbyian.chunks.storage.WebDavSeedUpload
import java.io.File
import java.net.InetAddress
import kotlin.random.Random
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** O160: a new torrent seeded from a client after a WebDAV upload, and v2 and hybrid torrents on qBittorrent. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RemoteCreateSeedFormatsTest {
    @get:Rule val temp = TemporaryFolder()
    private fun env(name: String) = System.getenv("CHUNKS_$name").orEmpty()
    private val main = Random(5).nextBytes(400_003)
    private val small = Random(6).nextBytes(20_001)

    @Test fun realClientsSeedAWebDavUpload() = runBlocking {
        val root = File(env("WEBDAV_LOCAL_ROOT"))
        assumeTrue("Only with the disposable WebDAV process", env("WEBDAV_KEY").isNotEmpty() && root.isDirectory)
        val server = WebDavDelivery({ listOf(InetAddress.getByAddress(byteArrayOf(93, 184.toByte(), 216.toByte(), 34))) }, WebDavLoopback())
        val place = requireNotNull(WebDavPlace.review("https://dav.interop.example/collection/", "fixture", env("WEBDAV_KEY")))
        fun credentials(kind: String) = RemoteCredentials(env("INTEROP_${kind}_URL"), env("INTEROP_${kind}_USER"), env("INTEROP_${kind}_PASS"))
        val clients = listOf<Pair<String, (RemoteCredentials) -> TorrentClient>>("QBITTORRENT" to { QBittorrentClient(it) },
            "TRANSMISSION" to { TransmissionClient(it) }, "RTORRENT" to { RTorrentClientAdapter(RTorrentRemote(it)) })
            .filter { env("INTEROP_${it.first}_URL").isNotEmpty() }
        assumeTrue("Only with the disposable clients", clients.isNotEmpty())
        for ((kind, connect) in clients) {
            val client = connect(credentials(kind))
            val operations = ClientOperations(client, 60, 500)
            val request = TorrentMetainfoBuilder.Request("Dav " + java.lang.Long.toString(System.nanoTime(), 36), listOf(
                TorrentMetainfoBuilder.Entry(listOf("a.mkv"), main.size.toLong()) { main.inputStream() },
                TorrentMetainfoBuilder.Entry(listOf("Subs", "b.srt"), small.size.toLong()) { small.inputStream() }),
                // rTorrent takes no trackerless torrent while its DHT is off.
                listOf(listOf("http://127.0.0.1:9/announce")), pieceLength = 32768)
            val made = TorrentMetainfoBuilder.build(request)
            val name = "dav-seed-" + made.infoHashV1.take(8)
            try {
                assertEquals("$kind", RemoteCreateSeed.Outcome.Started("${root.path}/$name", true),
                    RemoteCreateSeed.run(request, made, root.path, name, { WebDavSeedUpload(server, place, name, listOf(50L)) { true } },
                        operations, { true }, pollMillis = 300) { _, _ -> })
                assertArrayEquals(main, File(root, "$name/${request.name}/a.mkv").readBytes())
                assertEquals(ClientRunState.SEEDING, client.torrent(made.infoHashV1)?.runState)
                println("CHUNKS_CREATE_SEED: $kind webdav=true verified=true seeding=true")
            } finally {
                operations.remove(made.infoHashV1, deleteData = false)
                File(root, name).deleteRecursively()
            }
        }
    }

    /** Writes straight to the client's disk; the transports have their own tests. */
    private class DiskUpload(val folder: File, val damage: Boolean) : SeedUpload {
        override fun send(parts: List<SeedUpload.Part>, progress: (Long) -> Unit) = parts.forEach { part ->
            val bytes = requireNotNull(part.readExact { it.readBytes() })
            if (damage) bytes[7]++
            File(folder, part.path.joinToString("/")).apply { parentFile!!.mkdirs(); writeBytes(bytes) }
        }
        override fun discard() = folder.deleteRecursively()
        override fun close() = Unit
    }

    /** Against REAL qBittorrent 5 (tools/interop/start_full_identity_qbittorrent.sh): only whole v2 and hybrid uploads are started. */
    @Test fun aRealQbittorrentSeedsV2AndHybridUploads() = runBlocking {
        val root = File(env("INTEROP_QB5_PAYLOAD_DIR"))
        assumeTrue("Only with the disposable qBittorrent 5", env("INTEROP_QB5_URL").isNotEmpty() && root.isDirectory)
        val client = QBittorrentClient(RemoteCredentials(env("INTEROP_QB5_URL"), env("INTEROP_QB5_USER"), env("INTEROP_QB5_PASS")))
        for (v2Only in listOf(false, true)) for (damage in listOf(false, true)) {
            val request = TorrentMetainfoBuilder.Request("Full " + java.lang.Long.toString(System.nanoTime(), 36), listOf(
                TorrentMetainfoBuilder.Entry(listOf("a.mkv"), main.size.toLong()) { main.inputStream() },
                TorrentMetainfoBuilder.Entry(listOf("Subs", "b.srt"), small.size.toLong()) { small.inputStream() }),
                listOf(listOf("http://127.0.0.1:9/announce")), pieceLength = 32768, hybrid = !v2Only)
            val made = TorrentMetainfoBuilder.buildForShare(request, v2Only = v2Only)
            val identity = TorrentMetainfoReader.inspectV2(made.torrent).identity
            val name = "full-seed-" + java.lang.Long.toString(System.nanoTime(), 36)
            val folder = File(root, name)
            try {
                val outcome = RemoteCreateSeed.run(request, made, root.path, name, { DiskUpload(folder.apply { mkdir() }, damage) },
                    ClientOperations(client, 60, 500), { true }, pollMillis = 300) { _, _ -> }
                val job = requireNotNull(client.fullJob(identity))
                if (damage) {
                    assertTrue("$outcome", outcome is RemoteCreateSeed.Outcome.Review)
                    assertEquals("damaged bytes stay stopped", ClientRunState.STOPPED, job.runState)
                } else {
                    assertEquals(RemoteCreateSeed.Outcome.Started("${root.path}/$name", true), outcome)
                    assertEquals(ClientRunState.SEEDING, job.runState)
                    assertArrayEquals(main, File(folder, "${request.name}/a.mkv").readBytes())
                }
                println("CHUNKS_CREATE_SEED_FULL: v2_only=$v2Only damaged=$damage seeding=${!damage}")
            } finally {
                kotlinx.coroutines.withContext(io.github.gamesbyian.chunks.rpc.RemoteWriteOwnerFence { true }) {
                    client.fullJob(identity)?.let { client.removeFullJob(it) {} }
                }
                folder.deleteRecursively()
            }
        }
    }

    /** qBittorrent 5.1.0's WebUI for one single-file job. Its check reads the disk. */
    private inner class WebUi(val film: ByteArray, val version: String = "v5.1.0", val queueing: Boolean = false, val checksOnAdd: Boolean = false,
                              var checkingReads: Int = 0) {
        val writes = mutableListOf<String>()
        var rosterReadsAfterStart = 0
            private set
        private var definition: ByteArray? = null
        private var folder = ""
        private var state = "stoppedDL"
        private var whole = false
        private fun check() {
            whole = File(folder, "Film.mkv").let { it.isFile && it.readBytes().contentEquals(film) }
            state = if (whole) "stoppedUP" else "stoppedDL"
        }
        val client = QBittorrentClient(RemoteCredentials("https://example.invalid/", "alice", "test"), QBittorrentReadOnlyRpc.Wire { call ->
            fun ok(body: String) = QBittorrentReadOnlyRpc.Response(200, body)
            val path = call.url.path.substringAfter("/api/v2/")
            val id = definition?.let { TorrentMetainfoReader.inspectV2(it).identity }
            val claims = "\"infohash_v1\":\"${id?.v1.orEmpty()}\",\"infohash_v2\":\"${id?.v2}\""
            val pieces = (film.size + 32767) / 32768
            if (path == "torrents/info" && state == "checkingUP" && --checkingReads <= 0) check()
            if (path == "torrents/info" && writes.lastOrNull() == "torrents/start") rosterReadsAfterStart++
            when (path) {
                "auth/login" -> QBittorrentReadOnlyRpc.Response(200, "Ok.", mapOf("Set-Cookie" to listOf("SID=fixture-session-123456789")))
                "app/version" -> ok(version)
                "app/webapiVersion" -> ok("2.11.4")
                "app/preferences" -> ok("""{"queueing_enabled":$queueing,"temp_path_enabled":false,"incomplete_files_ext":false,
                    "preallocate_all":false,"autorun_enabled":false,"mail_notification_enabled":false,"export_dir_fin":"",
                    "use_category_paths_in_manual_mode":false,"max_ratio_enabled":false,"max_seeding_time_enabled":false,
                    "max_inactive_seeding_time_enabled":false,"max_active_downloads":1,"max_active_uploads":1,"max_active_torrents":1,
                    "dont_count_slow_torrents":false}""")
                "torrents/info" -> ok(if (id == null) "[]" else """[{"hash":"${id.v2!!.take(40)}",$claims,"name":"Film.mkv","added_on":42,
                    "state":"$state","total_size":${film.size},"size":${film.size},"completed":${if (whole) film.size else 0},
                    "amount_left":${if (whole) 0 else film.size},"save_path":"$folder","content_path":"$folder/Film.mkv","download_path":"",
                    "downloaded":0,"uploaded":0,"dlspeed":0,"upspeed":0,"progress":${if (whole) 1 else 0},"has_metadata":true,
                    "auto_tmm":false,"force_start":false,"max_ratio":-1,"max_seeding_time":-1,"max_inactive_seeding_time":-1,
                    "ratio_limit":-2,"seeding_time_limit":-2,"inactive_seeding_time_limit":-2}]""")
                "torrents/properties" -> ok("""{$claims,"pieces_num":$pieces,"piece_size":32768,"addition_date":42,"save_path":"$folder","download_path":"",
                    "total_size":${film.size}}""")
                "torrents/export" -> ok("").copy(raw = definition)
                "torrents/files" -> ok("""[{"index":0,"name":"Film.mkv","size":${film.size},"piece_range":[0,${pieces - 1}],
                    "priority":1,"progress":${if (whole) 1 else 0}}]""")
                "torrents/pieceStates" -> ok(List(pieces) { if (whole) 2 else 0 }.toString())
                "torrents/add" -> {
                    writes += path
                    val body = requireNotNull(call.body)
                    val text = body.toString(Charsets.ISO_8859_1)
                    val start = text.indexOf("x-bittorrent\r\n\r\n") + "x-bittorrent\r\n\r\n".length
                    definition = body.copyOfRange(start, text.indexOf("\r\n--chunks-", start))
                    folder = text.substringAfter("name=\"savepath\"\r\n\r\n").substringBefore("\r\n")
                    assertTrue("added stopped", text.contains("name=\"stopped\"\r\n\r\ntrue"))
                    if (checkingReads > 0) state = "checkingUP" else if (checksOnAdd) check()
                    ok("Ok.")
                }
                "torrents/recheck" -> { writes += path; check(); ok("") }
                "torrents/start" -> { writes += path; state = if (whole) "stalledUP" else "downloading"; ok("") }
                else -> error("Unexpected request $path")
            }
        })
    }

    @Test fun qbittorrentSeedsV2AndHybridUploadsOnlyWhenComplete() = runBlocking {
        val disk = temp.newFolder("disk")
        fun request(hybrid: Boolean, film: ByteArray = main, mirror: List<String> = emptyList()) = TorrentMetainfoBuilder.Request("Film.mkv",
            listOf(TorrentMetainfoBuilder.Entry(listOf("Film.mkv"), film.size.toLong()) { film.inputStream() }), pieceLength = 32768,
            hybrid = hybrid, webSeeds = mirror)
        var run = 0
        suspend fun seed(web: WebUi, made: TorrentMetainfoBuilder.Created, damage: Boolean = false): Pair<RemoteCreateSeed.Outcome, File> {
            val name = "seed-${run++}"
            return RemoteCreateSeed.run(request(false, web.film), made, disk.path, name, { DiskUpload(File(disk, name).apply { mkdir() }, damage) },
                ClientOperations(web.client, 5, 5), { true }, pollMillis = 5) { _, _ -> } to File(disk, name)
        }
        // What this client path can never take is refused before anything is uploaded.
        for ((made, said) in listOf(
            TorrentMetainfoBuilder.build(request(true, mirror = listOf("https://example.com/Film.mkv"))) to "web mirrors",
            TorrentMetainfoBuilder.buildForShare(request(false), v2Only = true) to "hybrid torrent instead")) {
            val web = WebUi(main)
            val (outcome, unused) = seed(web, made)
            assertTrue("$outcome", outcome is RemoteCreateSeed.Outcome.Refused && said in outcome.reason && outcome.leftover == null)
            assertFalse(unused.exists())
            assertTrue(web.writes.isEmpty())
        }
        for (v2Only in listOf(false, true)) {
            // A v2-only torrent of one file needs whole pieces here.
            val film = if (v2Only) main.copyOf(12 * 32768) else main
            val made = TorrentMetainfoBuilder.buildForShare(request(hybrid = !v2Only, film), v2Only = v2Only)
            assertEquals(v2Only, made is TorrentMetainfoBuilder.V2Only)
            val web = WebUi(film)
            val (started, folder) = seed(web, made)
            assertEquals(RemoteCreateSeed.Outcome.Started(folder.path, true), started)
            assertEquals(listOf("torrents/add", "torrents/recheck", "torrents/start"), web.writes)
            assertEquals("one observation confirms Start and supplies the completed row", 1, web.rosterReadsAfterStart)
            assertEquals("a registered torrent is not added again", RemoteCreateSeed.Outcome.Refused("This torrent is already in that client."),
                seed(web, made).first)
            assertEquals(3, web.writes.size)

            // A client that checks on its own when it registers the files is not asked twice.
            val eager = WebUi(film, checksOnAdd = true)
            assertTrue(seed(eager, made).first is RemoteCreateSeed.Outcome.Started)
            assertEquals(listOf("torrents/add", "torrents/start"), eager.writes)

            // Its own check can outlast the Add; it is waited for, not repeated.
            val slow = WebUi(film, checkingReads = 40)
            assertTrue(seed(slow, made).first is RemoteCreateSeed.Outcome.Started)
            assertEquals(listOf("torrents/add", "torrents/start"), slow.writes)

            // Wrong bytes stay stopped, so nothing is downloaded over them.
            val damaged = WebUi(film)
            assertTrue(seed(damaged, made, damage = true).first is RemoteCreateSeed.Outcome.Review)
            assertEquals(listOf("torrents/add", "torrents/recheck"), damaged.writes)

            // What the client cannot do safely is refused before anything is uploaded.
            for (web2 in listOf(WebUi(film, version = "v4.6.3"), WebUi(film, queueing = true))) {
                val (refused, unused) = seed(web2, made)
                assertTrue("$refused", refused is RemoteCreateSeed.Outcome.Refused && refused.leftover == null)
                assertFalse(unused.exists())
                assertTrue(web2.writes.isEmpty())
            }
        }
        val v1 = TorrentMetainfoBuilder.build(request(false))
        assertTrue(RemoteCreateSeed.accepts(v1) { error("not needed") })
        assertNull(RemoteCreateSeed.unsupported(request(true)))
    }
}
