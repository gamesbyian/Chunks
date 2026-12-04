package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.engine.DesktopLibtorrent
import io.github.gamesbyian.chunks.engine.LocalAddResult
import io.github.gamesbyian.chunks.engine.LocalEngineConfig
import io.github.gamesbyian.chunks.engine.LocalRateLimits
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.rpc.ClientAddRequest
import io.github.gamesbyian.chunks.rpc.ClientAddSource
import io.github.gamesbyian.chunks.rpc.ClientCapability
import io.github.gamesbyian.chunks.rpc.ClientOperationOutcome
import io.github.gamesbyian.chunks.rpc.ClientOperations
import io.github.gamesbyian.chunks.rpc.ClientRunState
import io.github.gamesbyian.chunks.rpc.QBittorrentClient
import io.github.gamesbyian.chunks.rpc.RemoteCredentials
import java.io.File
import java.net.InetSocketAddress
import java.security.SecureRandom
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.libtorrent4j.TorrentBuilder

/**
 * F04.11 against REAL qBittorrent (tools/interop/start_local_clients.sh): qBittorrent seeds a unique fixture to two
 * rate-limited Local libtorrent leechers listening on 127.0.0.2 and 127.0.0.3, which qBittorrent dials. Chunks bans 127.0.0.2 through
 * [RemotePeerBans]; qBittorrent's own banned list shows it, its peer list drops that leecher and keeps the other,
 * and asked to dial the banned leecher again, qBittorrent keeps it out. Unbanning lifts only that address: a TEST-NET fixture
 * ban added first survives. The client's original banned list is restored exactly. Skipped unless
 * CHUNKS_INTEROP_QBITTORRENT_URL/_USER/_PASS and PAYLOAD_DIR are set. Prints no endpoint or credential.
 */
class QBittorrentPeerBanInteropTest {
    @get:Rule val temp = TemporaryFolder()
    private val engines = ArrayList<LocalTorrentEngine>()

    @Before fun native() = DesktopLibtorrent.ensureLoaded()
    @After fun stop() { engines.forEach { runCatching { it.close() } } }

    private fun env(name: String) = System.getenv("CHUNKS_INTEROP_QBITTORRENT_$name").orEmpty()

    private suspend fun waitFor(what: String, timeoutMs: Long = 60_000, last: () -> String, condition: suspend () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!runCatching { condition() }.getOrDefault(false)) {
            check(System.currentTimeMillis() < deadline) { "Timed out: $what (last: ${last()})" }
            delay(250)
        }
    }

    /** A leecher that only listens: libtorrent dials out from 127.0.0.1, so qBittorrent dials each one itself. */
    private fun leecher(address: String, torrent: ByteArray): Int {
        val engine = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "$address:0",
            allowMultipleConnectionsPerIp = true, rateLimitLocalPeers = true, minReconnectSeconds = 1))
            .also { it.start(); engines += it }
        engine.setRateLimits(LocalRateLimits(downloadBytesPerSecond = 16 * 1024))
        val hash = (engine.addStopped(torrent, temp.newFolder("leech-$address")) as LocalAddResult.AddedStopped).status.infoHash
        engine.resume(hash)
        return engine.listenPort()
    }

    /** Test-only `torrents/addPeers` on the fixture job, so qBittorrent connects out to each exact leecher. */
    private fun qbAddPeers(hash: String, peers: List<String>) {
        val root = env("URL").removeSuffix("/")
        val login = java.net.URI("$root/api/v2/auth/login").toURL().openConnection() as java.net.HttpURLConnection
        login.requestMethod = "POST"; login.doOutput = true; login.setRequestProperty("Referer", root)
        login.outputStream.use { it.write(("username=" + java.net.URLEncoder.encode(env("USER"), "UTF-8") +
            "&password=" + java.net.URLEncoder.encode(env("PASS"), "UTF-8")).toByteArray()) }
        check(login.responseCode == 200)
        val sid = login.headerFields.filterKeys { it != null && it.equals("Set-Cookie", ignoreCase = true) }.values.flatten().first { it.startsWith("SID=") }.substringBefore(';')
        val add = java.net.URI("$root/api/v2/torrents/addPeers").toURL().openConnection() as java.net.HttpURLConnection
        add.requestMethod = "POST"; add.doOutput = true
        add.setRequestProperty("Referer", root); add.setRequestProperty("Cookie", sid)
        add.outputStream.use { it.write(("hashes=$hash&peers=" + java.net.URLEncoder.encode(peers.joinToString("|"), "UTF-8")).toByteArray()) }
        check(add.responseCode == 200) { "addPeers HTTP ${add.responseCode}" }
    }

    @Test fun banningOneExactAddressDropsOnlyThatPeerAndUnbanningKeepsOtherBans(): Unit = runBlocking {
        val payloadDir = env("PAYLOAD_DIR")
        assumeTrue("Real qBittorrent not configured", env("URL").isNotBlank() && env("PASS").isNotBlank() &&
            payloadDir.isNotBlank() && File(payloadDir).isDirectory)
        val client = QBittorrentClient(RemoteCredentials(env("URL"), env("USER"), env("PASS")))
        val ops = ClientOperations(client, 60, 500)
        val caps = ops.session().capabilities
        assertTrue(client.supportsPeerBans)
        val original = client.bannedPeerAddresses()
        val random = SecureRandom()
        val root = File(payloadDir, "chunks-bans-" + System.currentTimeMillis().toString(36) + "-" +
            Integer.toHexString(random.nextInt()))
        File(root, "a.bin").apply { parentFile?.mkdirs(); writeBytes(ByteArray(4 * 1024 * 1024).also(random::nextBytes)) }
        val torrent = TorrentBuilder().path(root).pieceSize(16 * 1024).flags(TorrentBuilder.V1_ONLY)
            .generate().entry().bencode()
        val hash = ClientAddSource.TorrentFile(torrent).infoHash
        val fixtureBan = "192.0.2.77"
        val banned = "127.0.0.2"
        var added = false
        try {
            assertTrue("fixture addresses are not already banned: $original",
                fixtureBan !in original && banned !in original && "127.0.0.3" !in original)
            val seeded = ops.add(ClientAddRequest(ClientAddSource.TorrentFile(torrent), File(payloadDir).canonicalPath, startNow = true))
            added = seeded !is ClientOperationOutcome.Refused
            assertTrue("$seeded", seeded is ClientOperationOutcome.Verified || seeded is ClientOperationOutcome.Pending)
            waitFor("qBittorrent seeds its verified payload", last = { "seeding not reported" }) {
                client.torrent(hash)?.let { it.runState == ClientRunState.SEEDING && it.completedBytes == it.totalBytes } == true
            }
            assertEquals(RemotePeerBans.Result.Verified, RemotePeerBans.ban(client, fixtureBan))
            val bannedPort = leecher(banned, torrent)
            val keptPort = leecher("127.0.0.3", torrent)
            qbAddPeers(hash, listOf("$banned:$bannedPort", "127.0.0.3:$keptPort"))
            var peers: List<io.github.gamesbyian.chunks.model.RemoteConnectedPeer>? = null
            waitFor("qBittorrent lists both leechers", last = { "peers=$peers" }) {
                peers = client.connectedPeers(hash)
                peers?.mapNotNull { it.address }?.toSet()?.containsAll(setOf(banned, "127.0.0.3")) == true
            }
            assertTrue("qBittorrent dialled the leechers: $peers", peers!!.filter { it.address == banned }.all { it.incoming == false })

            assertEquals(RemotePeerBans.Result.Verified, RemotePeerBans.ban(client, banned))
            assertEquals(original + setOf(fixtureBan, banned), client.bannedPeerAddresses())
            waitFor("qBittorrent drops the banned leecher", last = { "peers=$peers" }) {
                peers = client.connectedPeers(hash)
                peers?.none { it.address == banned } == true
            }
            // Asked to dial the banned leecher again, qBittorrent must keep it out while the other stays in.
            qbAddPeers(hash, listOf("$banned:$bannedPort"))
            delay(8_000)
            val later = requireNotNull(client.connectedPeers(hash))
            assertFalse("the banned address stays out: $later", later.any { it.address == banned })
            assertTrue("the other leecher is unaffected: $later", later.any { it.address == "127.0.0.3" })

            assertEquals(RemotePeerBans.Result.Verified, RemotePeerBans.unban(client, banned))
            assertEquals("only the exact address was lifted", original + fixtureBan, client.bannedPeerAddresses())
            waitFor("the unbanned leecher is admitted again", last = { "peers=$peers" }) {
                qbAddPeers(hash, listOf("$banned:$bannedPort"))
                peers = client.connectedPeers(hash)
                peers?.any { it.address == banned } == true
            }
            assertTrue("a range is never banned", RemotePeerBans.ban(client, "127.0.0.0/8") is RemotePeerBans.Result.Refused)
            println("CHUNKS_QBITTORRENT_PEER_BAN: banned=$banned kept=127.0.0.3 fixture_kept=$fixtureBan " +
                "readmitted=true original_bans=${original.size}")
        } finally {
            runCatching { RemotePeerBans.unban(client, banned) }
            runCatching { RemotePeerBans.unban(client, fixtureBan) }
            if (added) runCatching { ops.remove(hash, deleteData = ClientCapability.REMOVE_WITH_DATA in caps) }
            runCatching { root.deleteRecursively() }
        }
        assertEquals("the original banned list is restored", original, client.bannedPeerAddresses())
    }
}
