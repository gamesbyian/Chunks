package io.github.gamesbyian.chunks.rpc

import io.github.gamesbyian.chunks.LiveSeedingDryRunSource
import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import io.github.gamesbyian.chunks.model.RemoteBackendKind
import io.github.gamesbyian.chunks.seeding.ProtocolSeedingPort
import io.github.gamesbyian.chunks.seeding.RTorrentSeedingPort
import io.github.gamesbyian.chunks.seeding.SeedingController
import io.github.gamesbyian.chunks.seeding.SeedingPolicy
import io.github.gamesbyian.chunks.seeding.SeedingRule
import io.github.gamesbyian.chunks.seeding.SeedingRuleDryRun
import java.math.BigDecimal
import java.security.SecureRandom
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * MF31 "Check current transfers" against REAL clients (tools/interop/start_local_clients.sh): the
 * dry run's exact read path ([LiveSeedingDryRunSource.collect] over the Smart Seeding ports) sees the
 * same tracker facts enforcement would, matches a stopped public fixture by its tracker domain, never
 * exposes a private fixture's trackers, and changes nothing. Each backend is skipped unless its
 * CHUNKS_INTEROP_<BACKEND>_URL and _PASS are set. Never prints endpoints, credentials or names.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SeedingDryRunRealClientTest {
    private val domain = "dryrun.chunks-interop.invalid"

    private fun env(kind: RemoteBackendKind, name: String) =
        System.getenv("CHUNKS_INTEROP_" + kind.name + "_" + name).orEmpty()

    private fun fixture(private: Boolean): TorrentMetainfoBuilder.Result {
        val random = SecureRandom()
        val bytes = ByteArray(48 * 1024).also(random::nextBytes)
        return TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request(
            name = "chunks-dryrun-" + System.nanoTime().toString(36) + "-" + Integer.toHexString(random.nextInt()),
            entries = listOf(TorrentMetainfoBuilder.Entry(listOf("a.bin"), bytes.size.toLong()) { bytes.inputStream() }),
            trackerTiers = listOf(listOf("http://$domain:1/announce")),
            private = private, pieceLength = 16 * 1024))
    }

    @Test fun transmission() = journey(RemoteBackendKind.TRANSMISSION)
    @Test fun qbittorrent() = journey(RemoteBackendKind.QBITTORRENT)
    @Test fun deluge() = journey(RemoteBackendKind.DELUGE)
    @Test fun rtorrent() = journey(RemoteBackendKind.RTORRENT)

    private fun journey(kind: RemoteBackendKind) = runBlocking {
        assumeTrue("Only with an explicitly configured real client",
            env(kind, "URL").isNotBlank() && env(kind, "PASS").isNotBlank())
        val credentials = RemoteCredentials(env(kind, "URL"), env(kind, "USER"), env(kind, "PASS"))
        val client: TorrentClient = when (kind) {
            RemoteBackendKind.TRANSMISSION -> TransmissionClient(credentials)
            RemoteBackendKind.QBITTORRENT -> QBittorrentClient(credentials)
            RemoteBackendKind.DELUGE -> DelugeClient(credentials, env(kind, "DAEMON_ID").ifBlank {
                DelugeReadOnlyRpc(credentials, "unselected").registeredDaemonIds().single() })
            RemoteBackendKind.RTORRENT -> RTorrentClientAdapter(RTorrentRemote(credentials))
        }
        val ops = ClientOperations(client, readbackAttempts = 40, readbackDelayMillis = 500)
        val directory = env(kind, "PAYLOAD_DIR").ifBlank {
            requireNotNull(ops.session().defaultDownloadDirectory) }.trimEnd('/') + "/chunks-dryrun"
        val public = fixture(private = false)
        val private = fixture(private = true)
        for (fx in listOf(public, private)) {
            val added = ops.add(ClientAddRequest(ClientAddSource.TorrentFile(fx.torrent), directory, startNow = false))
            assertTrue("add_stopped: $added", added is ClientOperationOutcome.Verified)
        }
        try {
            val before = client.torrents().associate { it.hash.lowercase() to it.runState }
            val port: SeedingController.EnginePort = if (kind == RemoteBackendKind.RTORRENT)
                RTorrentSeedingPort(RTorrentRemote(credentials), activationBaseline = false, ownerCurrent = { false })
            else ProtocolSeedingPort(ops, activationBaseline = false, inventory = client.torrents())
            val snapshot = requireNotNull(LiveSeedingDryRunSource.collect(port, { true }) { null })
            val seenPublic = snapshot.transfers.single { it.infoHash == public.infoHashV1 }
            assertEquals(false, seenPublic.isPrivate)
            assertTrue("public tracker facts are read", seenPublic.trackerUrls.orEmpty().any { domain in it })
            val seenPrivate = snapshot.transfers.single { it.infoHash == private.infoHashV1 }
            assertEquals(true, seenPrivate.isPrivate)
            assertTrue("a private torrent's trackers are never read", seenPrivate.trackerUrls.orEmpty().isEmpty())
            val environment = "remote:dryrun"
            val draft = SeedingRule("dry", "Dry run", true, setOf(domain), policy = SeedingPolicy(ratioGoal = BigDecimal("1")),
                environments = setOf(environment), knownEnvironments = setOf(environment))
            val result = SeedingRuleDryRun.evaluate(draft, emptyList(), environment, SeedingPolicy(),
                snapshot.transfers.filter { it.infoHash == public.infoHashV1 || it.infoHash == private.infoHashV1 }) { null }
            assertEquals("only the public fixture matches", 1, result.matching)
            assertEquals(1, result.wouldApply)
            // Read-only: the same transfers in the same run states afterwards.
            assertEquals(before, client.torrents().associate { it.hash.lowercase() to it.runState })
            assertFalse(before.getValue(public.infoHashV1).started == true)
            println("CHUNKS_INTEROP: ${kind.name} seeding_dry_run listed=${snapshot.listed} " +
                "unreadable=${snapshot.unreadable} public_matched=true private_trackers_hidden=true unchanged=true")
        } finally {
            for (fx in listOf(public, private)) {
                val removed = ops.remove(fx.infoHashV1, deleteData = false)
                assertTrue("remove_session_only: $removed", removed is ClientOperationOutcome.Verified)
            }
        }
    }
}
