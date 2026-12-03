package io.github.gamesbyian.chunks.rpc

import io.github.gamesbyian.chunks.model.RemoteBackendKind
import io.github.gamesbyian.chunks.seeding.ProtocolSeedingPort
import io.github.gamesbyian.chunks.seeding.RTorrentSeedingPort
import io.github.gamesbyian.chunks.seeding.SeedingController
import java.security.SecureRandom
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * MF31 acceptance 4 on REAL daemons: a magnet without metadata yet is not judged. Before metadata,
 * Transmission, qBittorrent 4.x, Deluge and rTorrent all report such a job as public with only the
 * magnet's hint tracker, so a rule (or the default) would otherwise be frozen for it before its own
 * private flag and trackers are known. The seeding ports must leave its facts unknown. Env-gated like
 * RealClientInteropTest; the job is added stopped with a dead tracker and removed session-only.
 */
class PendingMagnetSeedingInteropTest {
    @Test fun transmission() = journey(RemoteBackendKind.TRANSMISSION)
    @Test fun qbittorrent() = journey(RemoteBackendKind.QBITTORRENT)
    @Test fun deluge() = journey(RemoteBackendKind.DELUGE)
    @Test fun rtorrent() = journey(RemoteBackendKind.RTORRENT)

    private fun env(kind: RemoteBackendKind, name: String) =
        System.getenv("CHUNKS_INTEROP_" + kind.name + "_" + name).orEmpty()

    private fun journey(kind: RemoteBackendKind): Unit = runBlocking {
        assumeTrue(env(kind, "URL").isNotBlank() && env(kind, "PASS").isNotBlank())
        val credentials = RemoteCredentials(env(kind, "URL"), env(kind, "USER"), env(kind, "PASS"))
        val daemon = if (kind == RemoteBackendKind.DELUGE) env(kind, "DAEMON_ID").ifBlank {
            DelugeReadOnlyRpc(credentials, "unselected").registeredDaemonIds().single()
        } else null
        val client = if (kind == RemoteBackendKind.RTORRENT) RTorrentClientAdapter(RTorrentRemote(credentials))
            else RemoteTorrentClients.create(kind, credentials, daemon)
        val ops = ClientOperations(client, 20, 500)
        val hash = ByteArray(20).also(SecureRandom()::nextBytes).joinToString("") { "%02x".format(it) }
        val magnet = ClientAddSource.Magnet("magnet:?xt=urn:btih:$hash&dn=chunks-pending&tr=http%3A%2F%2F127.0.0.1%3A1%2Fannounce")
        val added = ops.add(ClientAddRequest(magnet, null, startNow = false))
        try {
            assertTrue("$added", added !is ClientOperationOutcome.Refused)
            val unknown = SeedingController.Facts(hash, 0, null, null)
            val described = if (kind == RemoteBackendKind.RTORRENT) {
                RTorrentSeedingPort(RTorrentRemote(credentials), activationBaseline = false, ownerCurrent = { false })
                    .details(unknown)
            } else {
                val seen = client.seedingFacts(hash)
                println("CHUNKS_PENDING_SEEDING: ${kind.name} metadataPending=${seen?.metadataPending}")
                assertTrue("${kind.name}: the client signals missing metadata", seen?.metadataPending == true)
                assertNull("${kind.name}: no private flag is claimed before metadata", seen?.isPrivate)
                assertNull("${kind.name}: hint trackers are not the torrent's own", seen?.publicTrackerUrls)
                ProtocolSeedingPort(ops, activationBaseline = false, ownerCurrent = { false }).details(unknown)
            }
            println("CHUNKS_PENDING_SEEDING: ${kind.name} trackersKnown=${described.trackerUrls != null} " +
                "privateKnown=${described.isPrivate != null}")
            assertNull("${kind.name}: trackers stay unknown, so nothing is frozen", described.trackerUrls)
            assertNull("${kind.name}: the private flag stays unknown", described.isPrivate)
        } finally {
            runCatching { ops.remove(hash, deleteData = false) }
        }
    }
}
