package io.github.gamesbyian.chunks.storage

import io.github.gamesbyian.chunks.MappingCheck
import io.github.gamesbyian.chunks.RemotePathMapper
import io.github.gamesbyian.chunks.WebDavReadTree
import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import io.github.gamesbyian.chunks.rpc.ClientRunState
import io.github.gamesbyian.chunks.rpc.ClientTorrent
import java.io.File
import java.io.IOException
import java.net.InetAddress
import kotlin.random.Random
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** O059/O156: a client's files found, checked and sought on a REAL WebDAV server
 * (tools/interop/start_webdav_fixture.py). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class WebDavReadTreeTest {
    private val root = System.getenv("CHUNKS_WEBDAV_LOCAL_ROOT").orEmpty()
    private val password = System.getenv("CHUNKS_WEBDAV_KEY").orEmpty()

    @Test fun realServerFilesAreFoundReadAndSoughtWithEveryPieceChecked() = runBlocking {
        assumeTrue("Only with the disposable WebDAV process", root.isNotEmpty() && password.isNotEmpty())
        val name = "read " + java.lang.Long.toString(System.nanoTime() and Long.MAX_VALUE, 36)
        val data = File(root, "$name/Am\u00e9lie & (show)")
        val payload = Random(7).nextBytes(3_000_017)
        val video = "b #1 100% \u00e9.mkv"
        assertTrue(File(data, "sub titles").mkdirs())
        File(data, video).writeBytes(payload)
        File(data, "sub titles/a.srt").writeText("first")
        try {
            val fx = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request("Am\u00e9lie & (show)", listOf(
                TorrentMetainfoBuilder.Entry(listOf(video), payload.size.toLong()) { payload.inputStream() },
                TorrentMetainfoBuilder.Entry(listOf("sub titles", "a.srt"), 5) { "first".byteInputStream() }),
                pieceLength = 16384))
            val row = ClientTorrent(fx.infoHashV1, "Show", ClientRunState.SEEDING, fx.totalBytes, fx.totalBytes, 0, 0,
                "/downloads")
            val pin = InetAddress.getByAddress(byteArrayOf(93, 184.toByte(), 216.toByte(), 34))
            val transport = WebDavLoopback()
            val server = WebDavDelivery({ listOf(pin) }, transport)
            var live = true
            fun tree(secret: String) = WebDavReadTree(requireNotNull(WebDavPlace.review(
                "https://dav.interop.example/collection/" + name.replace(" ", "%20") + "/", "fixture", secret)), server) { live }
            val tree = tree(password)
            val check = RemotePathMapper.check("/downloads", tree, row, fx.torrent)
            assertTrue("$check", check is MappingCheck.Verified)
            val file = (check as MappingCheck.Verified).files.single { it.path.endsWith(".mkv") }
            val reader = requireNotNull(file.checkedBytes)(tree) { live }
            assertArrayEquals(payload.copyOfRange(payload.size - 9, payload.size), reader.read(payload.size - 9L, 4096))
            assertArrayEquals(payload.copyOfRange(1_500_000, 1_600_000), reader.read(1_500_000, 100_000))
            assertTrue("reads only", transport.verbs.all { it == "PROPFIND" || it == "GET" })

            // A changed file is refused, a wrong password proves nothing, and signing out ends reading.
            File(data, video).writeBytes(payload.clone().also { it[2_100_000]++ })
            val again = requireNotNull(file.checkedBytes)(tree) { live }
            assertThrows(IOException::class.java) { again.read(2_100_000, 10) }
            val refused = RemotePathMapper.check("/downloads", tree("not the password"), row, fx.torrent)
            assertTrue("$refused", refused is MappingCheck.Refused)
            // A server that starts refusing is an unreadable folder, never another kind of failure.
            val forbidden = WebDavReadTree(requireNotNull(WebDavPlace.review("https://dav.interop.example/collection/", "fixture",
                password)), WebDavDelivery({ listOf(pin) }, object : io.github.gamesbyian.chunks.TorrentLinkTransport by transport {
                override fun davCommand(uri: java.net.URI, addresses: List<InetAddress>, timeoutMs: Int, authorization: String,
                    method: String, headers: Map<String, String>, current: () -> Boolean) =
                    object : io.github.gamesbyian.chunks.TorrentLinkHop {
                        override val status = 403
                        override val contentLength = 0L
                        override fun header(name: String): String? = null
                        override fun body() = java.io.ByteArrayInputStream(ByteArray(0))
                        override fun close() = Unit
                    }
            })) { true }
            assertThrows(IOException::class.java) { forbidden.root() }

            live = false
            assertThrows(IOException::class.java) { tree.root() }
            println("CHUNKS_WEBDAV_READ: verified=true sought=true changed_refused=true")
        } finally { File(root, name).deleteRecursively() }
    }
}
