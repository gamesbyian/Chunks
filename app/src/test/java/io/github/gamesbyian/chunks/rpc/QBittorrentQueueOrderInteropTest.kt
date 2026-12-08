package io.github.gamesbyian.chunks.rpc

import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Only the test transport crosses into the disposable fixture's loopback namespace. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class QBittorrentQueueOrderInteropTest {
    @Test fun exactNativeMovesPreserveThreeStoppedDownloads() = runBlocking {
        val container = System.getenv("CHUNKS_QBIT_DISPOSABLE_CONTAINER").orEmpty()
        assumeTrue(container.isNotBlank())
        require(Regex("[a-f0-9]{64}").matches(container))
        val password = requireNotNull(System.getenv("CHUNKS_QBIT_DISPOSABLE_PASSWORD"))
        val wire = ContainerWire(container)
        val client = QBittorrentClient(RemoteCredentials("$ORIGIN/", "admin", password), wire)
        val settings = requireNotNull(client.nativeQueue())
        if (settings.queueing != true) client.setNativeQueue(settings, QueueField.QUEUEING, QueueTarget.Switch(true))
        assertEquals("The disposable queue must start empty", 0, client.queueRoster().size)

        val hashes = (1..3).map { index ->
            val name = "chunks-queue-$index.bin"
            val bytes = ByteArray(32768) { (it * index).toByte() }
            val torrent = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request(
                name = name,
                entries = listOf(TorrentMetainfoBuilder.Entry(listOf(name), bytes.size.toLong()) { bytes.inputStream() }),
                trackerTiers = emptyList(), private = true, pieceLength = 16384
            ))
            val source = ClientAddSource.TorrentFile(torrent.torrent)
            client.add(ClientAddRequest(source, directory = "/downloads", startNow = false))
            source.infoHash
        }

        var reviewed = client.queueRoster()
        // Newly added jobs can still be checking for existing files. This phase is read-only.
        repeat(20) {
            if (reviewed.size != hashes.size || !reviewed.allStopped) {
                delay(100)
                reviewed = client.queueRoster()
            }
        }
        assertTrue("Every registered transfer has settled to stopped", reviewed.allStopped)
        assertEquals(listOf(1, 2, 3), hashes.map(reviewed::position))
        val selected = hashes.last()
        var writes = 0
        val boundary = ClientOperationWriteBoundary { writes++ }
        val forward = withContext(boundary) { client.moveInStoppedQueue(selected, reviewed, QueueOrderEdge.FRONT) }
        assertTrue(
            "Front move reported ${forward.javaClass.simpleName}; observed ${wire.recentQueueReads.joinToString(" ; ")}",
            forward is ClientOperationOutcome.Verified
        )
        val front = client.queueRoster()
        assertEquals(listOf(2, 3, 1), hashes.map(front::position))
        assertTrue(front.allStopped)
        val backward = withContext(boundary) { client.moveInStoppedQueue(selected, front, QueueOrderEdge.BACK) }
        assertTrue("Back move reported ${backward.javaClass.simpleName}", backward is ClientOperationOutcome.Verified)
        assertEquals(reviewed, client.queueRoster())
        assertEquals(2, writes)
        println("CHUNKS_QBIT_QUEUE: two reviewed moves with matching full readback and stopped bystanders")
    }

    private class ContainerWire(private val container: String) : QBittorrentReadOnlyRpc.Wire {
        val recentQueueReads = ArrayDeque<String>()

        override suspend fun exchange(request: QBittorrentReadOnlyRpc.Request): QBittorrentReadOnlyRpc.Response =
            withContext(Dispatchers.IO) {
                require(request.origin == ORIGIN && request.url.host == "127.0.0.1" &&
                    request.url.port == 8080 && request.url.path.startsWith("/api/v2/"))
                val arguments = mutableListOf("docker", "exec", "-i", container, "curl",
                    "--silent", "--include", "--max-time", "4", "--request", request.method,
                    "--header", "Referer: $ORIGIN/")
                request.cookie?.let { arguments += listOf("--header", "Cookie: $it") }
                request.body?.let {
                    arguments += listOf("--header", "Content-Type: ${request.contentType}", "--data-binary", "@-")
                }
                val process = ProcessBuilder(arguments + request.url.toASCIIString())
                    .redirectError(File("/dev/null")).start()
                try {
                    process.outputStream.use { input -> request.body?.let { input.write(it) } }
                    val limit = (request.maxResponseBytes ?: QBittorrentReadOnlyRpc.MAX_BODY) + 8192
                    val reply = process.inputStream.use { input ->
                        val buffer = ByteArray(8192)
                        val output = ByteArrayOutputStream()
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            if (read > limit - output.size())
                                throw IOException("Disposable qBittorrent response exceeds the fixture bound")
                            output.write(buffer, 0, read)
                        }
                        output.toByteArray()
                    }
                    if (!process.waitFor(5, TimeUnit.SECONDS) || process.exitValue() != 0)
                        throw IOException("Disposable qBittorrent response unavailable")
                    val bytes = reply.toString(Charsets.ISO_8859_1)
                    val headerEnd = bytes.indexOf("\r\n\r\n").takeIf { it in 1..8192 }
                        ?: throw IOException("Invalid disposable qBittorrent HTTP response")
                    val lines = bytes.substring(0, headerEnd).split("\r\n")
                    val status = lines.first().split(' ').getOrNull(1)?.toIntOrNull()
                        ?: throw IOException("Missing disposable qBittorrent HTTP status")
                    val headers = lines.drop(1).groupBy({ it.substringBefore(':') }, { it.substringAfter(':').trim() })
                    val body = reply.copyOfRange(headerEnd + 4, reply.size)
                    if (request.maxResponseBytes?.let { body.size > it } == true)
                        throw IOException("Disposable qBittorrent response exceeds the requested bound")
                    val text = body.toString(Charsets.UTF_8)
                    if (status == 200 && request.url.path.endsWith("/torrents/info")) {
                        val rows = JSONArray(text)
                        val facts = List(rows.length()) { index ->
                            val row = rows.getJSONObject(index)
                            val hash = row.getString("hash").take(6)
                            val position = row.getInt("priority")
                            val state = row.getString("state")
                            val samePlace = row.getString("save_path").trimEnd('/') == "/downloads"
                            val nativeTime = row.getLong("added_on")
                            val completed = row.getLong("completed")
                            val staging = row.getString("download_path").isNotEmpty()
                            "$hash:$position:$state:$samePlace:$nativeTime:$completed:$staging"
                        }
                        recentQueueReads.addLast(facts.joinToString(","))
                        if (recentQueueReads.size > 8) recentQueueReads.removeFirst()
                    }
                    QBittorrentReadOnlyRpc.Response(status, text, headers, body)
                } finally {
                    process.destroyForcibly()
                }
            }
    }

    private companion object {
        const val ORIGIN = "http://127.0.0.1:8080"
    }
}
