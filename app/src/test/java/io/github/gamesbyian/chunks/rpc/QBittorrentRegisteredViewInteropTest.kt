package io.github.gamesbyian.chunks.rpc

import io.github.gamesbyian.chunks.RemotePeerBans
import io.github.gamesbyian.chunks.RemoteSources
import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.SecureRandom
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Trackers, web seeds, peers and names of real v2-only and hybrid qBittorrent jobs (tools/interop/start_local_clients.sh). */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class QBittorrentRegisteredViewInteropTest {
    private fun env(name: String) = System.getenv("CHUNKS_INTEROP_QBITTORRENT_$name").orEmpty()
    private var cookie = ""

    private fun post(path: String, type: String, body: ByteArray): String =
        (URL("${env("URL").trimEnd('/')}/api/v2/$path").openConnection() as HttpURLConnection).run {
            requestMethod = "POST"; doOutput = true
            setRequestProperty("Content-Type", type); setRequestProperty("Referer", env("URL"))
            if (cookie.isNotEmpty()) setRequestProperty("Cookie", cookie)
            outputStream.use { it.write(body) }
            getHeaderField("Set-Cookie")?.let { cookie = it.substringBefore(';') }
            inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
        }

    private fun fields(vararg values: Pair<String, String>) =
        values.joinToString("&") { "${it.first}=${URLEncoder.encode(it.second, "UTF-8")}" }.toByteArray()

    @Test fun v2AndHybridJobsOfferTheirTrackersWebSeedsPeersAndNames(): Unit = runBlocking {
        assumeTrue("Real QBITTORRENT not configured", env("URL").isNotBlank() && env("PAYLOAD_DIR").isNotBlank())
        val client = QBittorrentClient(RemoteCredentials(env("URL"), env("USER"), env("PASS")))
        val form = "application/x-www-form-urlencoded"
        post("auth/login", form, fields("username" to env("USER"), "password" to env("PASS")))
        for (v2Only in listOf(true, false)) {
            val name = "view-" + java.lang.Long.toString(System.nanoTime(), 36)
            val data = ByteArray(5 * 16384 + 9).also(SecureRandom()::nextBytes)
            val meta = TorrentMetainfoBuilder.buildForShare(TorrentMetainfoBuilder.Request(name,
                listOf(TorrentMetainfoBuilder.Entry(listOf(name), data.size.toLong()) { data.inputStream() }),
                pieceLength = 16384, hybrid = !v2Only), v2Only).torrent
            val identity = TorrentMetainfoReader.inspectV2(meta).identity
            val place = File(env("PAYLOAD_DIR"), name).apply { mkdirs() }
            File(place, name).writeBytes(data)
            val locator = requireNotNull(identity.v2).take(40)
            fun note(text: String) = println("CHUNKS_DIAGNOSTIC: registered_view v2_only=$v2Only $text")
            try {
                assertEquals("Ok.", post("torrents/add", "multipart/form-data; boundary=x7", (
                    "--x7\r\nContent-Disposition: form-data; name=\"savepath\"\r\n\r\n${place.canonicalPath}\r\n" +
                    "--x7\r\nContent-Disposition: form-data; name=\"torrents\"; filename=\"a.torrent\"\r\n" +
                    "Content-Type: application/x-bittorrent\r\n\r\n").toByteArray() + meta + "\r\n--x7--\r\n".toByteArray()))
                suspend fun job() = client.torrents().singleOrNull { it.reportedBep52?.identity == identity }
                for (i in 0 until 80) { if (job()?.let { it.completedBytes == data.size.toLong() } == true) break; delay(250) }
                val registration = requireNotNull(requireNotNull(job()).reportedBep52)
                val view = QBittorrentRegisteredView(client, registration)
                note("registered")
                assertEquals(false, view.privateTorrent(locator))
                assertNotNull(view.trackerStatus(locator))
                assertNotNull(view.peerDirections(locator))
                assertTrue(view.connectedPeers(locator).isEmpty())

                suspend fun edit(kind: ClientSourceKind, address: String) {
                    val before = requireNotNull(view.sources(locator, kind))
                    if (!before.adds) return
                    val added = RemoteSources.change(view, null, locator, kind, before, address, null)
                    note("$kind added=$added")
                    assertEquals(RemotePeerBans.Result.Verified, added)
                    val with = requireNotNull(view.sources(locator, kind))
                    val listed = with.entries.single { it.address == address }
                    val removed = RemoteSources.change(view, null, locator, kind, with, null, listed)
                    note("$kind removed=$removed")
                    assertEquals(RemotePeerBans.Result.Verified, removed)
                }
                edit(ClientSourceKind.TRACKER, "http://127.0.0.1:9/announce")
                edit(ClientSourceKind.WEB_SEED, "http://127.0.0.1:9/seed/")
                val unreachable = RemotePeerBans.add(view, locator, "127.0.0.1", 9, waitMs = 50)
                note("peer=$unreachable")
                assertTrue("$unreachable", unreachable is RemotePeerBans.Result.NotConfirmed || unreachable is RemotePeerBans.Result.Refused)

                val checked = view.checkFiles()
                note("check=$checked")
                assertTrue("$checked", checked is ClientOperationOutcome.Pending && checked.hash == registration.receiptHash)
                // The check starts after the reply, so only several complete reads in a row are its end.
                var complete = 0
                for (i in 0 until 80) {
                    delay(250)
                    complete = if (job()?.let { it.completedBytes == data.size.toLong() && it.runState != ClientRunState.CHECKING } == true &&
                        view.files(locator).all { it.completedBytes == it.sizeBytes }) complete + 1 else 0
                    if (complete == 6) break
                }
                assertEquals(data.size.toLong(), job()?.completedBytes)
                assertEquals(registration, job()?.reportedBep52)
                note("free_space=${view.freeSpaceFor(locator) != null}")

                val files = view.files(locator)
                val change = ClientRename(files.single().index, name, "$name.renamed")
                val renamed = view.renameFiles(files, listOf(change))
                assertEquals(registration.receiptHash, renamed.hash)
                val problem = view.renameProblem()
                note("rename=${renamed::class.simpleName} reason=${(renamed as? ClientOperationOutcome.Refused)?.reason ?: (renamed as? ClientOperationOutcome.Pending)?.reason} problem=$problem")
                if (problem != null) assertTrue("$renamed", renamed is ClientOperationOutcome.Refused)
                else {
                    assertTrue("$renamed", renamed is ClientOperationOutcome.Verified)
                    assertArrayEquals(data, File(place, "$name.renamed").readBytes())
                    assertFalse(File(place, name).exists())
                }
                // Another registration under the same short hash is never read or changed.
                val other = QBittorrentRegisteredView(client, registration.copy(addedSeconds = registration.addedSeconds + 1))
                assertNull(other.torrent(locator))
                assertNull(other.privateTorrent(locator))
                assertTrue(runCatching { other.files(locator) }.isFailure)
                assertTrue(other.checkFiles() is ClientOperationOutcome.Refused)
                assertTrue(runCatching { other.addPeer(locator, "127.0.0.1", 9) }.exceptionOrNull() is ClientRefusedException)
                assertTrue(runCatching { view.remove(locator, true) }.exceptionOrNull() is ClientRefusedException)
                val webSeeds = requireNotNull(view.sources(locator, ClientSourceKind.WEB_SEED)).adds
                // qBittorrent moves the files. The job keeps its identity and added time, so only the folder is new.
                val elsewhere = File(place, "moved").apply { mkdirs() }
                assertTrue(other.moveFiles(elsewhere.canonicalPath) is ClientOperationOutcome.Refused)
                val kept = place.listFiles().orEmpty().single { it.isFile }.name
                val moved = view.moveFiles(elsewhere.canonicalPath)
                note("moved=$moved")
                assertTrue("$moved", moved is ClientOperationOutcome.Pending && moved.hash == registration.receiptHash &&
                    moved.reason.startsWith("Client reports the new folder"))
                for (i in 0 until 40) { if (File(elsewhere, kept).length() == data.size.toLong()) break; delay(250) }
                assertArrayEquals(data, File(elsewhere, kept).readBytes())
                assertFalse(File(place, kept).exists())
                assertEquals(registration.copy(place = elsewhere.canonicalPath), job()?.reportedBep52)
                assertTrue("the old registration moves nothing again", view.moveFiles(place.canonicalPath) is ClientOperationOutcome.Refused)
                println("CHUNKS_REGISTERED_VIEW: identity=${if (v2Only) "v2" else "hybrid"} trackers=true " +
                    "web_seeds=$webSeeds renamed=${problem == null} moved=true")
            } finally {
                runCatching { post("torrents/delete", form, fields("hashes" to locator, "deleteFiles" to "true")) }
                place.deleteRecursively()
            }
        }
    }
}
