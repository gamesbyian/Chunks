package io.github.gamesbyian.chunks.rpc

import io.github.gamesbyian.chunks.model.RemoteBackendKind
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * A .torrent of several MiB with thousands of files, as large packs have, is added stopped to REAL loopback daemons and
 * read back complete. No payload exists and nothing starts. Skipped unless CHUNKS_INTEROP_<BACKEND>_URL/_PASS are set.
 *
 * The name keeps it ahead of DelugeRoutingInteropTest, which reconnects the second Deluge Web UI many times. Deluge's
 * Web UI keeps its old event handlers on every reconnect: after k of them one Add makes it ask the daemon k * k times for
 * the whole status, and with 200,000 pieces that holds the daemon longer than any client waits for a reply.
 */
class AddLargeDefinitionInteropTest {
    private fun env(kind: RemoteBackendKind, name: String) = System.getenv("CHUNKS_INTEROP_" + kind.name + "_" + name).orEmpty()

    @Test fun transmission() = journey(RemoteBackendKind.TRANSMISSION)
    @Test fun qbittorrent() = journey(RemoteBackendKind.QBITTORRENT)
    @Test fun deluge() = journey(RemoteBackendKind.DELUGE)

    private fun journey(kind: RemoteBackendKind) = runBlocking {
        assumeTrue("Only with an explicitly configured real client",
            env(kind, "URL").isNotBlank() && env(kind, "PASS").isNotBlank())
        val credentials = RemoteCredentials(env(kind, "URL"), env(kind, "USER"), env(kind, "PASS"))
        val client: TorrentClient = when (kind) {
            RemoteBackendKind.TRANSMISSION -> TransmissionClient(credentials)
            RemoteBackendKind.QBITTORRENT -> QBittorrentClient(credentials)
            else -> DelugeClient(credentials, env(kind, "DAEMON_ID").ifBlank {
                DelugeReadOnlyRpc(credentials, "unselected").registeredDaemonIds().single() })
        }
        val pieces = 200_000
        val name = "chunks-large-" + System.nanoTime().toString(36)
        val torrent = java.io.ByteArrayOutputStream().apply {
            fun text(value: String) = write(value.toByteArray())
            text("d4:infod5:filesl")
            repeat(FILES) { text("d6:lengthi${pieces / FILES * PIECE}e4:pathl2:d${it % 10}9:f%04d.binee".format(it)) }
            text("e4:name${name.length}:${name}12:piece lengthi${PIECE}e6:pieces${pieces * 20}:")
            write(ByteArray(pieces * 20).also(java.security.SecureRandom()::nextBytes))
            text("ee")
        }.toByteArray()
        assertTrue(torrent.size > 4_000_000)
        val hash = requireNotNull(TorrentMetainfoReader.preview(torrent).infoHashV1)
        val ops = ClientOperations(client, readbackAttempts = 40, readbackDelayMillis = 250)
        try {
            val started = System.nanoTime()
            val added = ops.add(ClientAddRequest(ClientAddSource.TorrentFile(torrent), null, startNow = false))
            println("CHUNKS_DIAGNOSTIC: large_definition ${kind.name} ${"$added".replace(hash, "job").replace(name, "name").take(300)} " +
                "ms=${(System.nanoTime() - started) / 1_000_000}")
            assertTrue("$added".replace(hash, "job"), added is ClientOperationOutcome.Verified)
            assertEquals(FILES, client.files(hash).size)
            println("CHUNKS_LARGE_DEFINITION: ${kind.name} bytes_over=4000000 files=$FILES verified")
        } finally {
            ops.remove(hash, deleteData = false)
        }
    }

    private companion object {
        const val PIECE = 16_384L
        const val FILES = 5_000
    }
}
