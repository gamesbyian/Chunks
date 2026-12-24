package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import io.github.gamesbyian.chunks.engine.DesktopLibtorrent
import io.github.gamesbyian.chunks.engine.LocalAddResult
import io.github.gamesbyian.chunks.engine.LocalCommandOutcome
import io.github.gamesbyian.chunks.engine.LocalEngineConfig
import io.github.gamesbyian.chunks.engine.LocalPeerDefinition
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.ResumeHostOsShadow
import io.github.gamesbyian.chunks.rpc.ClientRunState
import io.github.gamesbyian.chunks.model.ServerToLocalCopy
import io.github.gamesbyian.chunks.rpc.ClientPeerCopy
import io.github.gamesbyian.chunks.rpc.QBittorrentClient
import io.github.gamesbyian.chunks.rpc.RemoteCredentials
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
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
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** O181 for jobs listed by a shortened v2 hash, against a REAL qBittorrent (tools/interop/start_local_clients.sh). */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35], shadows = [ResumeHostOsShadow::class])
class LocalToClientFillFullIdentityInteropTest {
    @get:Rule val temp = TemporaryFolder()
    private fun env(name: String) = System.getenv("CHUNKS_INTEROP_QBITTORRENT_$name").orEmpty()

    /** A real qBittorrent v2-only and hybrid job, listed by a shortened v2 hash, completes from this device's pieces. */
    @Test fun qbittorrentFullIdentity(): Unit = runBlocking {
        val dir = env("PAYLOAD_DIR")
        assumeTrue("Real QBITTORRENT not configured", env("URL").isNotBlank() && dir.isNotBlank())
        DesktopLibtorrent.ensureLoaded()
        val url = env("URL")
        val client = QBittorrentClient(RemoteCredentials(url, env("USER"), env("PASS")))
        for (v2Only in listOf(true, false)) {
            val name = "fill-v2-" + java.lang.Long.toString(System.nanoTime() and Long.MAX_VALUE, 36)
            val donated = ByteArray(8 * 32768 + 77).also(SecureRandom()::nextBytes)
            val root = temp.newFolder()
            File(root, name).writeBytes(donated)
            val meta = TorrentMetainfoBuilder.buildForShare(TorrentMetainfoBuilder.Request(name,
                listOf(TorrentMetainfoBuilder.Entry(listOf(name), donated.size.toLong()) { donated.inputStream() }),
                pieceLength = 32768, hybrid = !v2Only), v2Only).torrent
            val identity = TorrentMetainfoReader.inspectV2(meta).identity
            val key = identity.legacyLocator()
            val locator = requireNotNull(identity.v2).take(40)
            val place = File(dir, name).apply { mkdirs() }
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
            val form = "application/x-www-form-urlencoded"
            fun fields(vararg values: Pair<String, String>) =
                values.joinToString("&") { "${it.first}=${java.net.URLEncoder.encode(it.second, "UTF-8")}" }.toByteArray()
            post("auth/login", form, fields("username" to env("USER"), "password" to env("PASS")))
            LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0", allowMultipleConnectionsPerIp = true,
                stateDirectory = temp.newFolder())).use { engine ->
                engine.start()
                try {
                    assertEquals("Ok.", post("torrents/add", "multipart/form-data; boundary=x7", (
                        "--x7\r\nContent-Disposition: form-data; name=\"savepath\"\r\n\r\n${place.canonicalPath}\r\n" +
                        "--x7\r\nContent-Disposition: form-data; name=\"torrents\"; filename=\"a.torrent\"\r\n" +
                        "Content-Type: application/x-bittorrent\r\n\r\n").toByteArray() + meta + "\r\n--x7--\r\n".toByteArray()))
                    var job = client.torrents().singleOrNull { it.reportedBep52?.identity == identity }
                    for (i in 0 until 80) {
                        if (job?.runState == ClientRunState.DOWNLOADING) break
                        delay(250); job = client.torrents().singleOrNull { it.reportedBep52?.identity == identity }
                    }
                    val registration = requireNotNull(requireNotNull(job).reportedBep52)
                    suspend fun plan() = LocalToClientFill.plan(engine, client, key, "qb", null,
                        { listOf(InetAddress.getByName(it)) }, identity, { client.reportedTransfer(registration) }) {
                        LocalToClientFill.reportedSource(client, registration, "qb", "127.0.0.1", engine)
                    }
                    val added = engine.addStoppedChecked(meta, root, identity)
                    val row = (added as? LocalAddResult.AddedStopped ?: error("v2Only=$v2Only $added ${(added as? LocalAddResult.Refused)?.reason}")).status
                    assertEquals(LocalCommandOutcome.VERIFIED, engine.recheckRegistration(row).outcome)
                    assertEquals(LocalCommandOutcome.VERIFIED, engine.resume(key).outcome)
                    var ready = plan()
                    for (i in 0 until 80) { if (ready is LocalToClientFill.Ready) break; delay(250); ready = plan() }
                    assertTrue("$ready", ready is LocalToClientFill.Ready)
                    val result = LocalToClientFill.send(engine, client, key, "qb", ready as LocalToClientFill.Ready,
                        waitMs = 500, transfer = { client.reportedTransfer(registration) })
                    assertTrue(result, result.startsWith("qb now has everything"))
                    var written = File(place, name)
                    for (i in 0 until 40) { if (written.isFile) break; delay(250); written = File(place, name) }
                    assertArrayEquals(donated, written.readBytes())
                    // And back: the finished job is copied to a second device over one reviewed peer.
                    suspend fun copy() = ClientPeerCopy.reportedPlan(client, registration, "qb", "127.0.0.1") {
                        listOf(InetAddress.getByName(it)) }
                    var back = copy()
                    for (i in 0 until 80) { if (back is ServerToLocalCopy.Ready) break; delay(250); back = copy() }
                    val offered = (back as? ServerToLocalCopy.Ready ?: error("$back"))
                    assertEquals(donated.size.toLong(), offered.bytes)
                    LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0", allowMultipleConnectionsPerIp = true,
                        stateDirectory = temp.newFolder())).use { second ->
                        second.start()
                        val here = temp.newFolder()
                        // The Local form's own path: review the definition from the named peer, then add it.
                        val request = requireNotNull(LocalPeerDefinition.forLocalDraft(offered.magnet))
                        assertEquals(1, request.namedPeers.size)
                        val bytes = requireNotNull(second.reviewPeerDefinition(request, temp.newFolder()) { true })
                        val draft = requireNotNull(request.prepareDraft(bytes))
                        val run = LocalAddExecution.torrent(second, draft.bytes, here, skipsRequested = false,
                            reviewedSkips = { null }, startNow = true, reviewedFileIdentity = draft.preview.identity,
                            onAdded = { connectNamedPeers(second, it, draft) })
                        assertEquals(LocalCommandOutcome.VERIFIED, run.start?.outcome)
                        for (i in 0 until 480) {
                            if (second.list().single().progressPpm == 1_000_000) break
                            delay(250)
                        }
                        second.flushCompletedForLibraryRead(second.list().single().infoHash)
                        assertArrayEquals(donated, File(here, name).readBytes())
                        assertEquals(identity, second.readVerifiedInfohashes(second.list().single().infoHash)?.identity)
                    }
                    println("CHUNKS_LOCAL_TO_CLIENT_FILL: copied_back=true identity=${if (v2Only) "v2" else "hybrid"}")
                    println("CHUNKS_LOCAL_TO_CLIENT_FILL: client=qbittorrent identity=${if (v2Only) "v2" else "hybrid"} " +
                        "bytes=${donated.size} completed=true")
                } finally {
                    runCatching { post("torrents/delete", form, fields("hashes" to locator, "deleteFiles" to "true")) }
                    place.deleteRecursively()
                }
            }
        }
    }
}
