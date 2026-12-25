package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.engine.DesktopLibtorrent
import io.github.gamesbyian.chunks.engine.LocalAddResult
import io.github.gamesbyian.chunks.engine.LocalEngineConfig
import io.github.gamesbyian.chunks.engine.LocalRateLimits
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.model.RemoteBackendKind
import io.github.gamesbyian.chunks.model.SwarmHealthFacts
import io.github.gamesbyian.chunks.rpc.ClientAddRequest
import io.github.gamesbyian.chunks.rpc.ClientAddSource
import io.github.gamesbyian.chunks.rpc.ClientCapability
import io.github.gamesbyian.chunks.rpc.ClientOperationOutcome
import io.github.gamesbyian.chunks.rpc.ClientOperations
import io.github.gamesbyian.chunks.rpc.ClientRunState
import io.github.gamesbyian.chunks.rpc.DelugeClient
import io.github.gamesbyian.chunks.rpc.DelugeReadOnlyRpc
import io.github.gamesbyian.chunks.rpc.QBittorrentClient
import io.github.gamesbyian.chunks.rpc.QBittorrentReadOnlyRpc
import io.github.gamesbyian.chunks.rpc.RemoteCredentials
import io.github.gamesbyian.chunks.rpc.TorrentClient
import io.github.gamesbyian.chunks.rpc.TransmissionClient
import io.github.gamesbyian.chunks.rpc.TransmissionReadOnlyRpc
import java.io.File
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
 * F08.11 against REAL clients (tools/interop/start_local_clients.sh): the remote seeds a unique fixture, a
 * rate-limited Local libtorrent leecher is given the client's fixed interop peer address, and the client's ordinary
 * read-only inventory then reports that leecher as a CONNECTED peer that is not a seed. Skipped per backend
 * unless its CHUNKS_INTEROP_<BACKEND>_URL/_PASS, PAYLOAD_DIR, PEER_PORT and CHUNKS_INTEROP_TRACKER are set. Prints no
 * endpoint, credential, path or name. Removes only its own job and fixture folder.
 */
class RemoteSwarmHealthInteropTest {
    @get:Rule val temp = TemporaryFolder()
    private val engines = ArrayList<LocalTorrentEngine>()

    @Before fun native() = DesktopLibtorrent.ensureLoaded()
    @After fun stop() { engines.forEach { it.close() } }

    @Test fun transmission(): Unit = journey(RemoteBackendKind.TRANSMISSION)
    @Test fun qbittorrent(): Unit = journey(RemoteBackendKind.QBITTORRENT)
    @Test fun deluge(): Unit = journey(RemoteBackendKind.DELUGE)

    private fun env(kind: RemoteBackendKind, name: String) =
        System.getenv("CHUNKS_INTEROP_" + kind.name + "_" + name).orEmpty()

    @Volatile private var lastSeen: String = "none"

    private suspend fun waitFor(what: String, timeoutMs: Long = 120_000, condition: suspend () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!runCatching { condition() }.getOrDefault(false)) {
            check(System.currentTimeMillis() < deadline) { "Timed out: $what (last: ${lastSeen})" }
            delay(500)
        }
    }

    private fun journey(kind: RemoteBackendKind): Unit = runBlocking {
        val tracker = System.getenv("CHUNKS_INTEROP_TRACKER").orEmpty()
        val payloadDir = env(kind, "PAYLOAD_DIR")
        assumeTrue("Real ${kind.name} client not configured", env(kind, "URL").isNotBlank() &&
            env(kind, "PASS").isNotBlank() && tracker.isNotBlank() && payloadDir.isNotBlank() && File(payloadDir).isDirectory)
        val credentials = RemoteCredentials(env(kind, "URL"), env(kind, "USER"), env(kind, "PASS"))
        val daemon = if (kind == RemoteBackendKind.DELUGE) env(kind, "DAEMON_ID").ifBlank {
            DelugeReadOnlyRpc(credentials, "unselected").registeredDaemonIds().single() } else ""
        val remote: TorrentClient = when (kind) {
            RemoteBackendKind.TRANSMISSION -> TransmissionClient(credentials)
            RemoteBackendKind.QBITTORRENT -> QBittorrentClient(credentials)
            else -> DelugeClient(credentials, daemon)
        }
        suspend fun swarm(hash: String): SwarmHealthFacts? = when (kind) {
            RemoteBackendKind.TRANSMISSION -> TransmissionReadOnlyRpc(credentials).inspect().torrents.single { it.hash == hash }.swarm
            RemoteBackendKind.QBITTORRENT -> QBittorrentReadOnlyRpc(credentials).inspect().torrents.single { it.hash == hash }.swarm
            else -> DelugeReadOnlyRpc(credentials, daemon).inspect().torrents.single { it.hash == hash }.swarm
        }
        val ops = ClientOperations(remote, 60, 500)
        val caps = ops.session().capabilities
        if (remote is QBittorrentClient) {
            val state = requireNotNull(remote.peerConnectionStatus()) { "qBittorrent did not report its peer connection status" }
            println("CHUNKS_QBITTORRENT_NATIVE_CONNECTIVITY state=${state.name}")
        }
        val random = SecureRandom()
        val name = "chunks-swarm-" + System.currentTimeMillis().toString(36) + "-" + Integer.toHexString(random.nextInt())
        val root = File(payloadDir, name)
        File(root, "a.bin").apply { parentFile.mkdirs(); writeBytes(ByteArray(2 * 1024 * 1024).also(random::nextBytes)) }
        val torrent = TorrentBuilder().path(root).pieceSize(16 * 1024).flags(TorrentBuilder.V1_ONLY)
            .addTracker(tracker).generate().entry().bencode()
        val hash = ClientAddSource.TorrentFile(torrent).infoHash
        var added = false
        try {
            val seeded = ops.add(ClientAddRequest(ClientAddSource.TorrentFile(torrent), File(payloadDir).canonicalPath,
                startNow = true))
            added = seeded !is ClientOperationOutcome.Refused
            assertTrue("$seeded", seeded is ClientOperationOutcome.Verified || seeded is ClientOperationOutcome.Pending)
            waitFor("remote seeds its verified payload") {
                remote.torrent(hash)?.let { it.runState == ClientRunState.SEEDING && it.completedBytes == it.totalBytes } == true
            }
            // F08.12: the client's own announce to the loopback tracker, read back as counts only (no announce sent).
            var trackers: io.github.gamesbyian.chunks.model.TrackerFacts? = null
            if (kind == RemoteBackendKind.DELUGE) {
                assertTrue(remote.reportsTrackerStatus)
                assertEquals("Deluge reports one outcome, without per-tracker counts", null, remote.trackerStatus(hash))
                waitFor("Deluge reports its native Announce OK status") {
                    val latest = remote.latestTrackerAnnounce(hash)
                    lastSeen = "latest-tracker-announce=$latest"
                    latest == io.github.gamesbyian.chunks.model.LatestTrackerAnnounce.ANNOUNCE_OK
                }
                assertEquals(null, remote.latestTrackerAnnounce("f".repeat(40)))
            } else {
                assertTrue(remote.reportsTrackerStatus)
                waitFor("the client reports its tracker announce as answered") {
                    trackers = remote.trackerStatus(hash)
                    lastSeen = "trackers=$trackers"
                    (trackers?.working ?: 0) >= 1
                }
                assertEquals("the one loopback tracker answered", io.github.gamesbyian.chunks.model.TrackerFacts(1, 1, 0, 0),
                    requireNotNull(trackers))
            }
            // F08.13: qBittorrent exports its own definition of this exact job; reviewed as host names, copied
            // without trackers, the same info hash either way. The other clients export none.
            if (kind == RemoteBackendKind.QBITTORRENT) {
                assertTrue(remote.reportsMetainfo)
                val exported = requireNotNull(remote.metainfo(hash)) { "qBittorrent exports the seeding job's definition" }
                val review = io.github.gamesbyian.chunks.model.MetainfoReview.of(exported, hash)
                assertTrue("$review", review is io.github.gamesbyian.chunks.model.MetainfoReview.Reviewed)
                assertEquals(listOf(java.net.URI(tracker).host),
                    (review as io.github.gamesbyian.chunks.model.MetainfoReview.Reviewed).preview.trackerHosts)
                val copy = io.github.gamesbyian.chunks.model.MetainfoShareCopy.of(exported, hash)
                assertTrue("$copy", copy is io.github.gamesbyian.chunks.model.MetainfoShareCopy.Ready)
                val bytes = (copy as io.github.gamesbyian.chunks.model.MetainfoShareCopy.Ready).bytes
                assertTrue("no tracker address in the copy", !String(bytes, Charsets.ISO_8859_1).contains(tracker))
                assertEquals(hash, org.libtorrent4j.TorrentInfo(bytes).infoHash().toHex())
                assertEquals("an unknown transfer exports none", null, remote.metainfo("0f".repeat(20)))
                println("CHUNKS_REMOTE_METAINFO: QBITTORRENT reviewed=true same_hash=true tracker_in_copy=false")
            } else assertEquals(false, remote.reportsMetainfo)
            val alone = swarm(hash)
            // A seeding job with no one else in the swarm: whatever is reported is a real zero, never invented.
            assertTrue("no connected peer before the leecher: $alone", alone == null || (alone.connectedPeers ?: 0) == 0)

            val leecher = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0",
                allowMultipleConnectionsPerIp = true, rateLimitLocalPeers = true)).also { it.start(); engines += it }
            leecher.setRateLimits(LocalRateLimits(downloadBytesPerSecond = 32 * 1024))
            // The client's fixed interop peer port is handed over directly, so the result does not depend on
            // announce timing at the loopback tracker (Transmission rate-limits manual re-announces).
            val port = env(kind, "PEER_PORT").toIntOrNull()
            assumeTrue("${kind.name} interop peer port not configured", port != null)
            val local = (leecher.addStopped(torrent, temp.newFolder("leech"),
                listOf(java.net.InetSocketAddress("127.0.0.1", port!!))) as LocalAddResult.AddedStopped).status.infoHash
            leecher.resume(local)
            var seen: SwarmHealthFacts? = null
            waitFor("the client reports the Local leecher as connected") {
                seen = swarm(hash)
                lastSeen = "swarm=$seen localDone=${leecher.status(local)?.doneBytes} localPeers=${leecher.status(local)?.peers} localTrackers=${leecher.status(local)?.trackers}"
                (seen?.connectedPeers ?: 0) >= 1 && (leecher.status(local)?.doneBytes ?: 0) > 0
            }
            val facts = requireNotNull(seen)
            assertEquals(kind.label(), facts.source)
            assertEquals("one connected peer: the Local leecher", 1, facts.connectedPeers)
            if (kind != RemoteBackendKind.TRANSMISSION)
                assertEquals("the connected leecher is not a seed", 0, facts.connectedSeeds)
            else assertEquals("Transmission reports no seed count here", null, facts.connectedSeeds)
            if (kind == RemoteBackendKind.DELUGE) assertEquals("Deluge's seeding availability is ambiguous and not read",
                null, facts.availabilityThousandths)
            assertTrue("the leecher is still incomplete", (leecher.status(local)?.doneBytes ?: 0) < 2 * 1024 * 1024)
            // F08.07: the Local leecher dialled the client's peer port, so the client reports it as INCOMING, from a
            // private (loopback or container-network) address: reachable from this host only, never "the internet".
            var directions: io.github.gamesbyian.chunks.model.RemotePeerDirections? = null
            if (kind == RemoteBackendKind.DELUGE) {
                assertEquals("Deluge reports no peer direction", false, remote.reportsPeerDirections)
                assertEquals(null, remote.peerDirections(hash))
            } else {
                assertTrue(remote.reportsPeerDirections)
                waitFor("the client reports the Local leecher as an incoming peer") {
                    directions = remote.peerDirections(hash)
                    lastSeen = "directions=$directions"
                    (directions?.incomingNow ?: 0) >= 1
                }
                val read = requireNotNull(directions)
                assertEquals("one incoming peer: the Local leecher", 1, read.incomingNow)
                assertEquals("a host-local peer is private, never public", 1, read.incomingFromPrivate)
                assertEquals(0, read.incomingFromPublic)
                assertEquals(0, read.directionUnreported)
                assertTrue(io.github.gamesbyian.chunks.model.remotePeerDirectionLines(read, "the client")
                    .none { it.contains("from the internet for this transfer") })
            }
            // F08.11: hash-checked bytes, the client's own DHT count and, where it says so, how it found this peer.
            assertTrue(remote.reportsPeerOrigins)
            val origins = requireNotNull(remote.peerOrigins(hash))
            assertEquals("every piece of the seed is checked", 2L * 1024 * 1024, origins.verifiedBytes)
            when (kind) {
                RemoteBackendKind.TRANSMISSION -> {
                    assertEquals(1, origins.found?.get(io.github.gamesbyian.chunks.model.PeerOrigins.Origin.INCOMING))
                    assertEquals(1, origins.found?.values?.sum())
                    assertEquals("Transmission has no DHT count", null, origins.dhtNodes)
                }
                RemoteBackendKind.QBITTORRENT -> {
                    assertEquals("not found through DHT", 0, origins.found?.get(io.github.gamesbyian.chunks.model.PeerOrigins.Origin.DHT))
                    assertTrue(origins.dhtNodes != null)
                }
                else -> {
                    assertEquals("Deluge does not say how it found a peer", null, origins.found)
                    assertTrue(origins.dhtNodes != null)
                }
            }
            println("CHUNKS_PEER_ORIGINS: ${kind.name} verified=true dht=${origins.dhtNodes} sources=${origins.found?.size}")
            println("CHUNKS_REMOTE_SWARM: ${kind.name} connected=${facts.connectedPeers} seeds=${facts.connectedSeeds} " +
                "tracker_seeds=${facts.trackerReportedSeeds} tracker_leechers=${facts.trackerReportedLeechers} " +
                "availability=${facts.availabilityThousandths} incoming=${directions?.incomingNow} " +
                "incoming_private=${directions?.incomingFromPrivate} incoming_public=${directions?.incomingFromPublic} " +
                "trackers=${trackers?.total} trackers_working=${trackers?.working}")
        } finally {
            if (added) runCatching { ops.remove(hash, deleteData = ClientCapability.REMOVE_WITH_DATA in caps) }
            // The client may still be deleting this disposable payload itself; a concurrent walk must not fail the test.
            runCatching { root.deleteRecursively() }
        }
    }

    private fun RemoteBackendKind.label() = when (this) {
        RemoteBackendKind.TRANSMISSION -> "Transmission"
        RemoteBackendKind.QBITTORRENT -> "qBittorrent"
        else -> "Deluge"
    }
}
