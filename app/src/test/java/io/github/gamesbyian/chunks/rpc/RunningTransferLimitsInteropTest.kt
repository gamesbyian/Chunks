package io.github.gamesbyian.chunks.rpc

import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import io.github.gamesbyian.chunks.model.RemoteBackendKind
import java.security.SecureRandom
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/** O043 on real clients (tools/interop/start_local_clients.sh): a running transfer's own limits change without stopping it. */
class RunningTransferLimitsInteropTest {
    private fun env(kind: RemoteBackendKind, name: String) = System.getenv("CHUNKS_INTEROP_${kind.name}_$name").orEmpty()

    @Test fun transmission() = journey(RemoteBackendKind.TRANSMISSION)
    @Test fun deluge() = journey(RemoteBackendKind.DELUGE)
    @Test fun qbittorrent() = journey(RemoteBackendKind.QBITTORRENT)

    private fun journey(kind: RemoteBackendKind): Unit = runBlocking {
        assumeTrue("Real $kind not configured", env(kind, "URL").isNotBlank())
        val credentials = RemoteCredentials(env(kind, "URL"), env(kind, "USER"), env(kind, "PASS"))
        val daemon = if (kind == RemoteBackendKind.DELUGE) env(kind, "DAEMON_ID").ifBlank {
            DelugeReadOnlyRpc(credentials, "unselected").registeredDaemonIds().single() } else null
        val client = RemoteTorrentClients.create(kind, credentials, daemon)
        suspend fun read(hash: String) = when (client) {
            is TransmissionClient -> client.transferLimits(hash)
            is DelugeClient -> client.transferLimits(hash)
            else -> error("Unexpected client")
        }
        suspend fun change(review: ClientTransferLimits, field: String, value: Long) = when (client) {
            is TransmissionClient -> client.changeTransferLimit(review, field, value)
            is DelugeClient -> client.changeTransferLimit(review, field, value)
            else -> error("Unexpected client")
        }
        if (kind == RemoteBackendKind.QBITTORRENT) client.session().version.let { version ->
            assumeTrue("qBittorrent $version takes them only while a transfer is stopped", version in QBittorrentClient.fullIdentityVersions) }
        val name = "chunks-limits-" + System.nanoTime().toString(36)
        val bytes = ByteArray(100_000).also(SecureRandom()::nextBytes)
        val made = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request(name,
            listOf(TorrentMetainfoBuilder.Entry(listOf(name), bytes.size.toLong()) { bytes.inputStream() }),
            trackerTiers = listOf(listOf("http://127.0.0.1:1/announce")), pieceLength = 16 * 1024))
        val hash = made.infoHashV1
        suspend fun state() = client.torrentIfSettled(hash)?.runState
        try {
            client.add(ClientAddRequest(ClientAddSource.TorrentFile(made.torrent), null, startNow = true))
            for (i in 0 until 60) { if (state() == ClientRunState.DOWNLOADING) break; delay(250) }
            assertEquals(ClientRunState.DOWNLOADING, state())
            withContext(RemoteWriteOwnerFence { true } + ClientOperationWriteBoundary {}) {
                // What a batch sets on every client: 100 KiB/s in its own unit, then no limit again.
                for (direction in QBittorrentClient.CapDirection.entries) for (wanted in listOf(100 * 1024L, 0L)) {
                    val own = requireNotNull(client.ownSpeedLimit(hash, null, direction))
                    val target = own.storable(wanted)
                    assertTrue("$kind stores $target", target in wanted - 1000..wanted)
                    val outcome = own.apply(target)
                    assertTrue("$kind $direction $outcome", outcome is ClientOperationOutcome.Verified)
                    assertEquals(target, client.ownSpeedLimit(hash, null, direction)?.current)
                }
                if (kind == RemoteBackendKind.QBITTORRENT) {
                    assertEquals("$kind it keeps running", ClientRunState.DOWNLOADING, state())
                    println("CHUNKS_RUNNING_LIMITS: $kind limits=verified run_state=unchanged")
                    return@withContext
                }
                val first = read(hash)
                assertTrue(first.running)
                assertNull(first.sequential)
                assertNull(first.firstLast)
                val step = first.step
                val changes = listOf("download" to 64 * step, "upload" to 32 * step, "peers" to 17L, "download" to 0L, "upload" to 0L) +
                    if (kind == RemoteBackendKind.TRANSMISSION) listOf("session-limits" to 0L, "bandwidth-priority" to 1L)
                    else listOf("upload-slots" to 3L)
                for ((field, value) in changes) {
                    val outcome = change(read(hash), field, value)
                    assertTrue("$kind $field $outcome", outcome is ClientOperationOutcome.Verified)
                }
                assertTrue("an old review sends nothing", change(first, "download", 64 * step) is ClientOperationOutcome.Refused)
                assertEquals(0L, read(hash).values["download"])
                assertEquals("$kind it keeps running", ClientRunState.DOWNLOADING, state())
            }
            if (kind != RemoteBackendKind.QBITTORRENT)
                println("CHUNKS_RUNNING_LIMITS: $kind limits=verified run_state=unchanged old_review=refused")
        } finally {
            runCatching { client.remove(hash, deleteData = true) }
        }
    }
}
