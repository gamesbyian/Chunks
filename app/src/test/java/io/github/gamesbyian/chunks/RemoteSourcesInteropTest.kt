package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import io.github.gamesbyian.chunks.model.RemoteBackendKind
import io.github.gamesbyian.chunks.rpc.ClientAddRequest
import io.github.gamesbyian.chunks.rpc.ClientAddSource
import io.github.gamesbyian.chunks.rpc.ClientOperationOutcome
import io.github.gamesbyian.chunks.rpc.ClientOperations
import io.github.gamesbyian.chunks.rpc.ClientSourceKind
import io.github.gamesbyian.chunks.rpc.DelugeClient
import io.github.gamesbyian.chunks.rpc.DelugeReadOnlyRpc
import io.github.gamesbyian.chunks.rpc.QBittorrentClient
import io.github.gamesbyian.chunks.rpc.RTorrentClientAdapter
import io.github.gamesbyian.chunks.rpc.RTorrentRemote
import io.github.gamesbyian.chunks.rpc.RemoteCredentials
import io.github.gamesbyian.chunks.rpc.TorrentClient
import io.github.gamesbyian.chunks.rpc.TransmissionClient
import java.security.SecureRandom
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * O219/O220 against REAL clients (tools/interop/start_local_clients.sh): one disposable stopped job gains and loses one
 * tracker and, where the client can, one web seed. Skipped per backend without its CHUNKS_INTEROP_* settings. The added
 * addresses end in .invalid, so nothing is contacted. Removes only its own job.
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class RemoteSourcesInteropTest {
    @Test fun transmission(): Unit = journey(RemoteBackendKind.TRANSMISSION)
    @Test fun qbittorrent(): Unit = journey(RemoteBackendKind.QBITTORRENT)
    @Test fun deluge(): Unit = journey(RemoteBackendKind.DELUGE)
    @Test fun rtorrent(): Unit = journey(RemoteBackendKind.RTORRENT)

    private fun journey(kind: RemoteBackendKind): Unit = runBlocking {
        fun env(name: String) = System.getenv("CHUNKS_INTEROP_${kind.name}_$name").orEmpty()
        val tracker = System.getenv("CHUNKS_INTEROP_TRACKER").orEmpty()
        val dir = env("PAYLOAD_DIR")
        assumeTrue("Real ${kind.name} client not configured", env("URL").isNotBlank() && tracker.isNotBlank() && dir.isNotBlank())
        val credentials = RemoteCredentials(env("URL"), env("USER"), env("PASS"))
        val client: TorrentClient = when (kind) {
            RemoteBackendKind.TRANSMISSION -> TransmissionClient(credentials)
            RemoteBackendKind.QBITTORRENT -> QBittorrentClient(credentials)
            RemoteBackendKind.DELUGE -> DelugeClient(credentials, env("DAEMON_ID").ifBlank {
                DelugeReadOnlyRpc(credentials, "unselected").registeredDaemonIds().single() })
            else -> RTorrentClientAdapter(RTorrentRemote(credentials))
        }
        val ops = ClientOperations(client, 60, 500)
        val version = ops.session().version
        val bytes = ByteArray(40_000).also(SecureRandom()::nextBytes)
        val name = "chunks-sources-" + System.nanoTime().toString(36) + ".bin"
        val second = "http://second.invalid/announce"
        val seed = "http://seed.invalid/files/a%20b.bin"
        val torrent = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request(name,
            listOf(TorrentMetainfoBuilder.Entry(listOf(name), bytes.size.toLong()) { bytes.inputStream() }),
            trackerTiers = listOf(listOf(tracker), listOf(second)), pieceLength = 16 * 1024))
        val hash = torrent.infoHashV1
        var added = false
        try {
            val outcome = ops.add(ClientAddRequest(ClientAddSource.TorrentFile(torrent.torrent), dir, startNow = false))
            added = outcome !is ClientOperationOutcome.Refused
            assertTrue("$outcome", added)
            suspend fun list(source: ClientSourceKind) = requireNotNull(client.sources(hash, source)) { "$kind $source" }
            suspend fun change(source: ClientSourceKind, add: String?, remove: String?) = list(source).let { shown ->
                RemoteSources.change(client, null, hash, source, shown, add, remove?.let { r -> shown.entries.single { it.address == r } })
            }
            suspend fun trackers() = list(ClientSourceKind.TRACKER).entries.map { it.address }.toSet()
            var before: Set<String> = emptySet()
            repeat(40) { if (before.isEmpty()) { before = trackers(); if (before.isEmpty()) kotlinx.coroutines.delay(250) } }
            assertEquals(setOf(tracker, second), before)
            val order = list(ClientSourceKind.TRACKER)
            assertEquals(kind == RemoteBackendKind.TRANSMISSION || kind == RemoteBackendKind.DELUGE, order.orders)
            suspend fun first() = list(ClientSourceKind.TRACKER).entries.minBy { requireNotNull(it.tier) }.address
            if (order.orders) {
                val last = order.entries.maxOf { requireNotNull(it.tier) }
                assertEquals(tracker, first())
                assertEquals(RemotePeerBans.Result.Verified, RemoteSources.promote(client, null, hash, order, last))
                assertEquals(second, first())
                assertTrue("an old list", RemoteSources.promote(client, null, hash, order, last) is RemotePeerBans.Result.Refused)
                val again = list(ClientSourceKind.TRACKER)
                assertEquals(before, again.entries.map { it.address }.toSet())
                assertEquals(RemotePeerBans.Result.Verified, RemoteSources.promote(client, null, hash, again, again.entries.maxOf { requireNotNull(it.tier) }))
                assertEquals(tracker, first())
            }
            val listed = list(ClientSourceKind.TRACKER)
            assertEquals(kind == RemoteBackendKind.RTORRENT, listed.switches)
            if (listed.switches) for (on in listOf(false, true)) {
                val shown = list(ClientSourceKind.TRACKER)
                val row = shown.entries.single { it.address == second }
                assertEquals(!on, row.enabled)
                assertEquals(RemotePeerBans.Result.Verified, RemoteSources.switch(client, null, hash, shown, row, on))
                val after = list(ClientSourceKind.TRACKER).entries
                assertEquals(mapOf(tracker to true, second to on), after.associate { it.address to it.enabled })
                assertTrue("an old list", RemoteSources.switch(client, null, hash, shown, row, on) is RemotePeerBans.Result.Refused)
            }
            val third = "https://third.invalid/a%2Fb/announce?passkey=x%26y"
            assertEquals(RemotePeerBans.Result.Verified, change(ClientSourceKind.TRACKER, third, null))
            assertEquals(before + third, trackers())
            assertTrue("a second copy", change(ClientSourceKind.TRACKER, third, null) is RemotePeerBans.Result.Refused)
            val removes = list(ClientSourceKind.TRACKER).removes
            assertEquals(kind != RemoteBackendKind.RTORRENT, removes)
            if (removes) {
                assertEquals(RemotePeerBans.Result.Verified, change(ClientSourceKind.TRACKER, null, second))
                assertEquals(setOf(tracker, third), trackers())
                assertEquals(RemotePeerBans.Result.Verified, change(ClientSourceKind.TRACKER, null, third))
                assertEquals(setOf(tracker), trackers())
            }
            var seeds = "none"
            if (ClientSourceKind.WEB_SEED in client.sourceKinds) {
                val shown = list(ClientSourceKind.WEB_SEED)
                assertEquals(0, shown.entries.size)
                seeds = if (shown.adds) "edited" else "read"
                val change = change(ClientSourceKind.WEB_SEED, seed, null)
                if (shown.adds) {
                    assertEquals(RemotePeerBans.Result.Verified, change)
                    val listed = list(ClientSourceKind.WEB_SEED).entries.single().address
                    assertEquals(RemotePeerBans.Result.Verified, change(ClientSourceKind.WEB_SEED, null, listed))
                    assertEquals(0, list(ClientSourceKind.WEB_SEED).entries.size)
                } else assertTrue(change is RemotePeerBans.Result.Refused)
            }
            println("CHUNKS_REMOTE_SOURCES: ${kind.name} version=$version removes=$removes web_seeds=$seeds tier_order=${order.orders}")
        } finally {
            if (added) runCatching { client.remove(hash, deleteData = false) }
        }
    }
}
