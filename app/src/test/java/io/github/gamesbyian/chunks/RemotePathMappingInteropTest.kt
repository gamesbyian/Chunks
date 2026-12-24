package io.github.gamesbyian.chunks

import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import io.github.gamesbyian.chunks.rpc.ClientAddRequest
import io.github.gamesbyian.chunks.rpc.ClientAddSource
import io.github.gamesbyian.chunks.rpc.ClientOperationOutcome
import io.github.gamesbyian.chunks.rpc.ClientOperations
import io.github.gamesbyian.chunks.rpc.ClientRunState
import io.github.gamesbyian.chunks.rpc.QBittorrentClient
import io.github.gamesbyian.chunks.rpc.RemoteCredentials
import java.io.File
import java.nio.file.Files
import java.security.SecureRandom
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * F03.24 against REAL qBittorrent (tools/interop/start_local_clients.sh). qBittorrent
 * seeds a unique fixture in its own folder. This device reaches the same bytes under a
 * different path, as a container's "/downloads" is a host folder, and reads them through
 * the production Android folder adapter over a documents provider. The client's own
 * reported folder and exported torrent drive the test-read; a same-named decoy folder
 * is refused; the job and its files are unchanged. Prints no endpoint or credential.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RemotePathMappingInteropTest {
    @get:Rule val temp = TemporaryFolder()
    private val context get() = ApplicationProvider.getApplicationContext<Context>()

    @Test fun aRealClientsFolderIsFoundUnderAnotherNameByItsPieces() = runBlocking {
        val url = System.getenv("CHUNKS_INTEROP_QBITTORRENT_URL").orEmpty()
        val remoteDir = System.getenv("CHUNKS_INTEROP_QBITTORRENT_PAYLOAD_DIR").orEmpty()
        assumeTrue("Needs the local qBittorrent daemon", url.isNotBlank() && remoteDir.isNotBlank())
        val client = QBittorrentClient(RemoteCredentials(url,
            System.getenv("CHUNKS_INTEROP_QBITTORRENT_USER").orEmpty(), System.getenv("CHUNKS_INTEROP_QBITTORRENT_PASS").orEmpty()))
        journey("qbittorrent", client, File(remoteDir).absolutePath) { hash, _ -> client.metainfo(hash) }
    }

    /** Real qBittorrent lists these jobs by a shortened v2 hash; the check is bound to the full identity it reports. */
    @Test fun aRealClientsV2AndHybridFilesAreProvenAndReadBack() = runBlocking {
        val url = System.getenv("CHUNKS_INTEROP_QBITTORRENT_URL").orEmpty()
        val remoteDir = System.getenv("CHUNKS_INTEROP_QBITTORRENT_PAYLOAD_DIR").orEmpty()
        assumeTrue("Needs the local qBittorrent daemon", url.isNotBlank() && remoteDir.isNotBlank())
        val user = System.getenv("CHUNKS_INTEROP_QBITTORRENT_USER").orEmpty()
        val pass = System.getenv("CHUNKS_INTEROP_QBITTORRENT_PASS").orEmpty()
        val client = QBittorrentClient(RemoteCredentials(url, user, pass))
        for (v2Only in listOf(true, false)) {
            val name = "chunks-typed-" + java.lang.Long.toString(System.nanoTime() and Long.MAX_VALUE, 36)
            val files = linkedMapOf("disc 1/a.bin" to ByteArray(150_000).also(SecureRandom()::nextBytes),
                "b.bin" to ByteArray(70_003).also(SecureRandom()::nextBytes))
            val torrent = TorrentMetainfoBuilder.buildForShare(TorrentMetainfoBuilder.Request(name,
                files.map { (f, b) -> TorrentMetainfoBuilder.Entry(f.split('/'), b.size.toLong()) { b.inputStream() } },
                trackerTiers = listOf(listOf("http://127.0.0.1:9/$name/announce"), listOf("udp://127.0.0.1:9/announce")),
                pieceLength = 16 * 1024, hybrid = !v2Only), v2Only).torrent
            val identity = io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.inspectV2(torrent).identity
            val locator = requireNotNull(identity.v2).take(40)
            val jobDir = File(File(remoteDir).absolutePath, name)
            files.forEach { (f, b) -> File(jobDir, "$name/$f").apply { parentFile!!.mkdirs() }.writeBytes(b) }
            var cookie = ""
            fun post(path: String, type: String, body: ByteArray): String =
                (java.net.URL("${url.trimEnd('/')}/api/v2/$path").openConnection() as java.net.HttpURLConnection).run {
                    requestMethod = "POST"; doOutput = true
                    setRequestProperty("Content-Type", type); setRequestProperty("Referer", url)
                    if (cookie.isNotEmpty()) setRequestProperty("Cookie", cookie)
                    outputStream.use { it.write(body) }
                    getHeaderField("Set-Cookie")?.let { cookie = it.substringBefore(';') }
                    inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
                }
            fun form(vararg fields: Pair<String, String>) = fields.joinToString("&") { "${it.first}=${java.net.URLEncoder.encode(it.second, "UTF-8")}" }.toByteArray()
            val formType = "application/x-www-form-urlencoded"
            post("auth/login", formType, form("username" to user, "password" to pass))
            try {
                val added = post("torrents/add", "multipart/form-data; boundary=x7", (
                    "--x7\r\nContent-Disposition: form-data; name=\"savepath\"\r\n\r\n${jobDir.absolutePath}\r\n" +
                    "--x7\r\nContent-Disposition: form-data; name=\"torrents\"; filename=\"a.torrent\"\r\n" +
                    "Content-Type: application/x-bittorrent\r\n\r\n").toByteArray() + torrent + "\r\n--x7--\r\n".toByteArray())
                assertEquals("Ok.", added)
                val total = files.values.sumOf { it.size.toLong() }
                suspend fun row() = client.torrents().singleOrNull { it.reportedBep52?.identity == identity }
                var job = row()
                for (i in 0 until 120) {
                    if (job?.runState == ClientRunState.SEEDING && job.completedBytes == job.totalBytes) break
                    delay(500); job = row()
                }
                val registration = requireNotNull(requireNotNull(job).reportedBep52)
                val listed = requireNotNull(client.reportedTransfer(registration))
                // The job is seeding: sharing needs no stop.
                val version = client.session().version
                val copy = requireNotNull(client.addressedShareCopy(registration, version))
                val addressed = io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.shareAddresses(copy)
                // qBittorrent 5.1 exports the same trackers in its own order. The copy keeps that order and drops none.
                val exported = io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.declaredAddresses(requireNotNull(client.metainfo(locator)))
                assertEquals(setOf("http://127.0.0.1:9/$name/announce", "udp://127.0.0.1:9/announce"), addressed?.trackers?.toSet())
                assertEquals(exported?.distinct(), addressed?.trackers)
                assertEquals(identity, io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.inspectV2(copy).identity)
                assertTrue(client.trackerlessShareCopy(registration, version) != null)
                val share = File(temp.root, "typed-on-device-$v2Only")
                Files.createSymbolicLink(share.toPath(), File(remoteDir).toPath())
                val tree = FileMappedTree(share)
                val check = RemotePathMapper.check(File(remoteDir).absolutePath, tree, listed, client.metainfo(locator),
                    allPieces = true, registered = registration.identity)
                assertTrue("$check total=${listed.totalBytes} payload=$total", check is MappingCheck.Verified)
                for (file in (check as MappingCheck.Verified).files) {
                    val expected = files.getValue(file.path.removePrefix("$name/"))
                    val source = requireNotNull(file.checkedBytes)(tree) { true }
                    assertTrue(file.path, source.read(0, expected.size).contentEquals(expected))
                }
                println("CHUNKS_REMOTE_PATH_MAPPING: client=qbittorrent identity=${if (v2Only) "v2" else "hybrid"} " +
                    "pieces_matched=${check.pieces} files=${check.files.size} read_back=true")
            } finally {
                runCatching { post("torrents/delete", formType, form("hashes" to locator, "deleteFiles" to "false")) }
                jobDir.deleteRecursively()
            }
        }
    }

    /**
     * rTorrent reports a multi-file job's folder as <parent>/<name>; the production adapter turns that back into
     * the Add parent. The original torrent comes from ruTorrent's read-only source export in production; this rig
     * has no ruTorrent, so the exact added bytes stand in for it (their infohash is still checked against the job).
     */
    @Test fun aRealRTorrentFolderIsFoundUnderAnotherNameByItsPieces() = runBlocking {
        fun env(name: String) = System.getenv("CHUNKS_INTEROP_RTORRENT_$name").orEmpty()
        assumeTrue("Needs the local rTorrent daemon", env("URL").isNotBlank() && env("PAYLOAD_DIR").isNotBlank())
        val client = io.github.gamesbyian.chunks.rpc.RTorrentClientAdapter(
            io.github.gamesbyian.chunks.rpc.RTorrentRemote(RemoteCredentials(env("URL"), env("USER"), env("PASS"))))
        journey("rtorrent", client, File(env("PAYLOAD_DIR")).canonicalPath) { _, added -> added }
    }

    /** One finished episode of a pack whose other files were never downloaded, on each real client. */
    @Test fun oneFinishedFileOfAPackIsReadFromEachRealClient() = runBlocking {
        fun env(name: String) = System.getenv("CHUNKS_INTEROP_$name").orEmpty()
        val clients = listOf<Pair<String, (RemoteCredentials) -> io.github.gamesbyian.chunks.rpc.TorrentClient>>(
            "QBITTORRENT" to { QBittorrentClient(it) },
            "TRANSMISSION" to { io.github.gamesbyian.chunks.rpc.TransmissionClient(it) },
            "RTORRENT" to { io.github.gamesbyian.chunks.rpc.RTorrentClientAdapter(io.github.gamesbyian.chunks.rpc.RTorrentRemote(it)) }
        ).filter { env("${it.first}_URL").isNotBlank() && env("${it.first}_PAYLOAD_DIR").isNotBlank() }
        assumeTrue("Needs a local daemon", clients.isNotEmpty())
        for ((label, make) in clients) {
            val client = make(RemoteCredentials(env("${label}_URL"), env("${label}_USER"), env("${label}_PASS")))
            val ops = ClientOperations(client, 60, 500)
            val remoteDir = File(env("${label}_PAYLOAD_DIR")).canonicalPath
            val name = "chunks-pack-" + java.lang.Long.toString(System.nanoTime() and Long.MAX_VALUE, 36)
            val piece = 16 * 1024
            val files = linkedMapOf("e1.bin" to 50_000, "e2.bin" to 100_000, "e3.bin" to 50_000)
                .mapValues { ByteArray(it.value).also(SecureRandom()::nextBytes) }
            val fx = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request(name,
                files.map { (f, b) -> TorrentMetainfoBuilder.Entry(listOf(f), b.size.toLong()) { b.inputStream() } },
                trackerTiers = env("TRACKER").takeIf { it.isNotBlank() }?.let { listOf(listOf(it)) } ?: emptyList(), pieceLength = piece))
            val jobDir = File(remoteDir, "pack-" + fx.infoHashV1.take(8))
            // What a client has after it downloaded only e2: its pieces, and their share of the files beside it.
            val folder = File(jobDir, name).apply { mkdirs() }
            File(folder, "e1.bin").writeBytes(ByteArray(50_000).also { files.getValue("e1.bin").copyInto(it, 3 * piece, 3 * piece) })
            File(folder, "e2.bin").writeBytes(files.getValue("e2.bin"))
            File(folder, "e3.bin").writeBytes(ByteArray(50_000).also { files.getValue("e3.bin").copyInto(it, 0, 0, 10 * piece - 150_000) })
            try {
                val added = ops.add(ClientAddRequest(ClientAddSource.TorrentFile(fx.torrent), jobDir.absolutePath, startNow = true))
                assertTrue("$label add: $added", added is ClientOperationOutcome.Verified || added is ClientOperationOutcome.Pending)
                var list = client.finishedFiles(fx.infoHashV1)
                for (i in 0 until 60) {
                    if (list.map { it.completedBytes == it.sizeBytes } == listOf(false, true, false) &&
                        client.torrent(fx.infoHashV1)?.runState != ClientRunState.CHECKING) break
                    delay(500); list = client.finishedFiles(fx.infoHashV1)
                }
                val row = requireNotNull(client.torrent(fx.infoHashV1))
                val tree = FileMappedTree(File(remoteDir))
                val check = RemotePathMapper.check(remoteDir, tree, row, fx.torrent, files = list)
                assertTrue("$label $check $list $row", check is MappingCheck.Verified)
                val found = (check as MappingCheck.Verified).files.single()
                assertEquals("$name/e2.bin", found.path)
                assertEquals((4 * piece - 50_000L) + (150_000L - 9 * piece), found.unproven)
                assertTrue(requireNotNull(found.checkedBytes)(tree) { true }.read(0, 100_000).contentEquals(files.getValue("e2.bin")))
                println("CHUNKS_REMOTE_PACK_FILE: client=${label.lowercase()} files=1 others=${check.others} read_back=true")
            } finally {
                runCatching { ops.remove(fx.infoHashV1, deleteData = false) }
                jobDir.deleteRecursively()
            }
        }
    }

    private suspend fun journey(label: String, client: io.github.gamesbyian.chunks.rpc.TorrentClient, remoteDir: String,
                                exported: suspend (String, ByteArray) -> ByteArray?) {
        val ops = ClientOperations(client, 60, 500)
        val random = SecureRandom()
        val name = "chunks-paths-" + java.lang.Long.toString(System.nanoTime() and Long.MAX_VALUE, 36)
        val files = linkedMapOf("disc 1/a.bin" to ByteArray(150_000).also(random::nextBytes),
            "b.bin" to ByteArray(70_003).also(random::nextBytes))
        val fx = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request(name,
            files.map { (f, b) -> TorrentMetainfoBuilder.Entry(f.split('/'), b.size.toLong()) { b.inputStream() } },
            // rTorrent drops a loaded torrent with no tracker at all, so the fixture names the rig's loopback tracker.
            trackerTiers = System.getenv("CHUNKS_INTEROP_TRACKER")?.takeIf { it.isNotBlank() }?.let { listOf(listOf(it)) } ?: emptyList(),
            pieceLength = 16 * 1024))
        val jobDir = File(remoteDir, "paths-" + fx.infoHashV1.take(8))
        files.forEach { (f, b) -> File(jobDir, "$name/$f").apply { parentFile!!.mkdirs() }.writeBytes(b) }
        try {
            val added = ops.add(ClientAddRequest(ClientAddSource.TorrentFile(fx.torrent), jobDir.absolutePath, startNow = true))
            assertTrue("$label add: $added", added is ClientOperationOutcome.Verified || added is ClientOperationOutcome.Pending)
            var seeded = client.torrent(fx.infoHashV1)
            for (i in 0 until 120) {
                if (seeded?.completedBytes == fx.totalBytes && seeded.runState == ClientRunState.SEEDING) break
                delay(500); seeded = client.torrent(fx.infoHashV1)
            }
            val torrent = requireNotNull(seeded)
            assertEquals("$label verified its own copy", fx.totalBytes, torrent.completedBytes)
            assertEquals("$label's own name for the folder", jobDir.absolutePath, torrent.downloadDirectory?.trimEnd('/'))
            val metainfo = exported(fx.infoHashV1, fx.torrent)

            // This device's name for the same bytes is a different path.
            val share = File(temp.root, "share-on-device-$label").toPath()
            Files.createSymbolicLink(share, File(remoteDir).toPath())
            val tree = TestTreeProvider.install(share.toFile())
            context.contentResolver.takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            val check = RemotePathMapper.check(remoteDir, SafMappedTree(context, tree), torrent, metainfo)
            check as MappingCheck.Verified
            assertEquals(listOf("$name/disc 1/a.bin", "$name/b.bin"), check.files.map { it.path })

            val decoy = temp.newFolder("decoy-$label")
            files.forEach { (f, b) -> File(decoy, "paths-${fx.infoHashV1.take(8)}/$name/$f").apply { parentFile!!.mkdirs() }.writeBytes(ByteArray(b.size)) }
            val decoyCheck = RemotePathMapper.check(remoteDir, FileMappedTree(decoy), torrent, metainfo) as MappingCheck.Refused
            assertEquals(MappingCheck.Reason.HASH_DIFFERS, decoyCheck.reason)
            val outside = RemotePathMapper.check("$remoteDir-other", SafMappedTree(context, tree), torrent, metainfo) as MappingCheck.Refused
            assertEquals(MappingCheck.Reason.NOT_UNDER_ROOT, outside.reason)

            val after = requireNotNull(client.torrent(fx.infoHashV1))
            assertEquals(torrent.downloadDirectory, after.downloadDirectory)
            assertEquals(fx.totalBytes, after.completedBytes)
            files.forEach { (f, b) -> assertTrue(f, File(jobDir, "$name/$f").readBytes().contentEquals(b)) }
            println("CHUNKS_REMOTE_PATH_MAPPING: client=$label pieces_matched=${check.pieces} files=${check.files.size} " +
                "decoy=${decoyCheck.reason} outside_root=${outside.reason} client_unchanged=true")
        } finally {
            runCatching { ops.remove(fx.infoHashV1, deleteData = false) }
            jobDir.deleteRecursively()
        }
    }
}
