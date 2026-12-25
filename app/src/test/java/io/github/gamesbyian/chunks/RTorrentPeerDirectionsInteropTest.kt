package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.engine.DesktopLibtorrent
import io.github.gamesbyian.chunks.engine.LocalAddResult
import io.github.gamesbyian.chunks.engine.LocalEngineConfig
import io.github.gamesbyian.chunks.engine.LocalRateLimits
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.model.RemotePeerDirections
import io.github.gamesbyian.chunks.model.remotePeerDirectionLines
import io.github.gamesbyian.chunks.rpc.ClientAddRequest
import io.github.gamesbyian.chunks.rpc.ClientAddSource
import io.github.gamesbyian.chunks.rpc.ClientCapability
import io.github.gamesbyian.chunks.rpc.ClientOperationOutcome
import io.github.gamesbyian.chunks.rpc.ClientOperations
import io.github.gamesbyian.chunks.rpc.ClientRunState
import io.github.gamesbyian.chunks.rpc.RTorrentClientAdapter
import io.github.gamesbyian.chunks.rpc.RTorrentRemote
import io.github.gamesbyian.chunks.rpc.RemoteCredentials
import java.io.File
import java.net.InetSocketAddress
import java.security.SecureRandom
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.libtorrent4j.TorrentBuilder

/**
 * F08.07 against REAL rTorrent (tools/interop/start_local_clients.sh): rTorrent seeds a unique fixture, and a
 * rate-limited Local libtorrent leecher dials rTorrent's fixed peer port. rTorrent's own `p.is_incoming` then
 * reports that leecher as ONE incoming peer from a private (host-local) address, never as reachability from the
 * internet; before the leecher it reports none. Skipped unless CHUNKS_INTEROP_RTORRENT_URL/_PASS, PAYLOAD_DIR and
 * PEER_PORT and CHUNKS_INTEROP_TRACKER are set. Prints no endpoint, credential, path or name; removes only its own job.
 */
class RTorrentPeerDirectionsInteropTest {
    @get:Rule val temp = TemporaryFolder()
    private val engines = ArrayList<LocalTorrentEngine>()

    @Before fun native() = DesktopLibtorrent.ensureLoaded()
    @After fun stop() { engines.forEach { it.close() } }

    private fun env(name: String) = System.getenv("CHUNKS_INTEROP_RTORRENT_$name").orEmpty()

    private suspend fun waitFor(what: String, last: () -> String, condition: suspend () -> Boolean) {
        val deadline = System.currentTimeMillis() + 120_000
        while (!runCatching { condition() }.getOrDefault(false)) {
            check(System.currentTimeMillis() < deadline) { "Timed out: $what (last: ${last()})" }
            delay(500)
        }
    }

    @Test fun rtorrentReportsTheLocalLeecherAsOneIncomingPrivatePeer(): Unit = runBlocking {
        val tracker = System.getenv("CHUNKS_INTEROP_TRACKER").orEmpty()
        val payloadDir = env("PAYLOAD_DIR")
        val port = env("PEER_PORT").toIntOrNull()
        assumeTrue("Real rTorrent not configured", env("URL").isNotBlank() && env("PASS").isNotBlank() &&
            tracker.isNotBlank() && payloadDir.isNotBlank() && File(payloadDir).isDirectory && port != null)
        val remote = RTorrentRemote(RemoteCredentials(env("URL"), env("USER"), env("PASS")))
        val client = RTorrentClientAdapter(remote)
        val ops = ClientOperations(client, 60, 500)
        val caps = ops.session().capabilities
        val random = SecureRandom()
        val root = File(payloadDir, "chunks-peers-" + System.currentTimeMillis().toString(36) + "-" +
            Integer.toHexString(random.nextInt()))
        File(root, "a.bin").apply { parentFile?.mkdirs(); writeBytes(ByteArray(2 * 1024 * 1024).also(random::nextBytes)) }
        val torrent = TorrentBuilder().path(root).pieceSize(16 * 1024).flags(TorrentBuilder.V1_ONLY)
            .addTracker(tracker).generate().entry().bencode()
        val hash = ClientAddSource.TorrentFile(torrent).infoHash
        var added = false
        try {
            val seeded = ops.add(ClientAddRequest(ClientAddSource.TorrentFile(torrent), File(payloadDir).canonicalPath, startNow = true))
            added = seeded !is ClientOperationOutcome.Refused
            assertTrue("$seeded", seeded is ClientOperationOutcome.Verified || seeded is ClientOperationOutcome.Pending)
            waitFor("rTorrent seeds its verified payload", { "seeding not reported" }) {
                client.torrent(hash)?.let { it.runState == ClientRunState.SEEDING && it.completedBytes == it.totalBytes } == true
            }
            // F08.12: rTorrent's own announce to the loopback tracker, read back as counts (t.url never read).
            assertTrue(client.reportsTrackerStatus)
            var trackers: io.github.gamesbyian.chunks.model.TrackerFacts? = null
            waitFor("rTorrent reports its tracker announce as answered", { "trackers=$trackers" }) {
                trackers = client.trackerStatus(hash)
                (trackers?.working ?: 0) >= 1
            }
            assertEquals("the one loopback tracker answered", io.github.gamesbyian.chunks.model.TrackerFacts(1, 1, 0, 0),
                requireNotNull(trackers))
            assertTrue(client.reportsPeerDirections)
            val alone = requireNotNull(client.peerDirections(hash)) { "rTorrent provides p.is_incoming" }
            assertEquals("no incoming peer before the leecher", 0, alone.incomingNow)
            // F08.11: rTorrent's own swarm counts on request; before the leecher nobody is connected.
            assertTrue(client.reportsSwarmHealth)
            val before = requireNotNull(client.swarmHealth(hash)) { "rTorrent provides peer counts" }
            assertEquals(0, before.connectedPeers)

            val leecher = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0",
                allowMultipleConnectionsPerIp = true, rateLimitLocalPeers = true)).also { it.start(); engines += it }
            leecher.setRateLimits(LocalRateLimits(downloadBytesPerSecond = 32 * 1024))
            val local = (leecher.addStopped(torrent, temp.newFolder("leech"),
                listOf(InetSocketAddress("127.0.0.1", port!!))) as LocalAddResult.AddedStopped).status.infoHash
            leecher.resume(local)
            var seen: RemotePeerDirections? = null
            waitFor("rTorrent reports the Local leecher as incoming", { "directions=$seen localPeers=${leecher.status(local)?.peers}" }) {
                seen = client.peerDirections(hash)
                (seen?.incomingNow ?: 0) >= 1
            }
            val read = requireNotNull(seen)
            assertEquals("one connected peer: the Local leecher", 1, read.connectedPeers)
            assertEquals(1, read.incomingNow)
            assertEquals("a host-local peer is private, never public", 1, read.incomingFromPrivate)
            assertEquals(0, read.incomingFromPublic)
            assertEquals(0, read.directionUnreported)
            assertTrue(remotePeerDirectionLines(read, "rTorrent").none { it.contains("from the internet for this transfer") })
            var swarm: io.github.gamesbyian.chunks.model.SwarmHealthFacts? = null
            waitFor("rTorrent counts the Local leecher in its swarm", { "swarm=$swarm" }) {
                swarm = client.swarmHealth(hash)
                (swarm?.connectedPeers ?: 0) >= 1
            }
            val counted = requireNotNull(swarm)
            assertEquals("one connected peer: the Local leecher", 1, counted.connectedPeers)
            assertEquals("the leecher is not a seed", 0, counted.connectedSeeds)
            assertTrue("a connected peer is a known address", (counted.knownPeerAddresses ?: 0) >= 1)
            assertEquals("rTorrent does not report availability", null, counted.availabilityThousandths)
            // A scrape, when rTorrent has made one, counts rTorrent itself as the one seed.
            counted.trackerReportedSeeds?.let { assertTrue("scrape seeds=$it", it >= 1) }
            val origins = client.peerOrigins(hash)
            assertEquals("every piece of the seed is checked", 2L * 1024 * 1024, origins.verifiedBytes)
            assertEquals("DHT is off on this rTorrent", 0L, origins.dhtNodes)
            println("CHUNKS_RTORRENT_PEERS: connected=${read.connectedPeers} incoming=${read.incomingNow} " +
                "incoming_private=${read.incomingFromPrivate} incoming_public=${read.incomingFromPublic} before=${alone.incomingNow} " +
                "trackers=${trackers?.total} trackers_working=${trackers?.working} " +
                "swarm_connected=${swarm?.connectedPeers} swarm_seeds=${swarm?.connectedSeeds} " +
                "swarm_known=${swarm?.knownPeerAddresses} scrape_seeds=${swarm?.trackerReportedSeeds} " +
                "scrape_leechers=${swarm?.trackerReportedLeechers}")
        } finally {
            if (added) runCatching { ops.remove(hash, deleteData = ClientCapability.REMOVE_WITH_DATA in caps) }
            runCatching { root.deleteRecursively() }
        }
    }
}
