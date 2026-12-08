package io.github.gamesbyian.chunks

import android.content.Intent
import android.os.Build
import android.os.SystemClock
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import io.github.gamesbyian.chunks.engine.InstalledSocks5Relay
import io.github.gamesbyian.chunks.engine.LocalAddResult
import io.github.gamesbyian.chunks.engine.LocalCommandOutcome
import io.github.gamesbyian.chunks.engine.LocalEngineConfig
import io.github.gamesbyian.chunks.engine.LocalPeerProxy
import io.github.gamesbyian.chunks.engine.LocalRateLimits
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalTransferState
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class InstalledLocalSocks5RouteTest {
    @get:Rule val rule = createEmptyComposeRule()

    @Test fun reviewedProxyCarriesVerifiedPeersAndAStoppedRelayNeverFallsBackDirect() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue(InstrumentationRegistry.getArguments().getString("chunksInstalledProxyRoute") == "authorized" &&
            Build.HARDWARE in setOf("ranchu", "goldfish"))
        val context = instrumentation.targetContext
        val store = LocalPeerProxyStore(context)
        assertNull(store.read())
        assertNull(LocalEngineHolder.current())
        val root = Files.createTempDirectory(context.cacheDir.toPath(), "installed-proxy-route").toFile()
        val seedRoot = File(root, "seed").apply { check(mkdir()) }
        val proxyTarget = File(root, "through-relay").apply { check(mkdir()) }
        val directTarget = File(root, "direct-control").apply { check(mkdir()) }
        val seeder = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.2:0",
            allowMultipleConnectionsPerIp = true, rateLimitLocalPeers = true))
        val direct = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.3:0"))
        var live: LocalTorrentEngine? = null
        var relay: InstalledSocks5Relay? = null
        val hashes = mutableListOf<String>()

        fun seed(name: String, offset: Int): Pair<ByteArray, TorrentMetainfoBuilder.Result> {
            val payload = ByteArray(256 * 1024) { ((it + offset) % 233).toByte() }
            File(seedRoot, name).writeBytes(payload)
            val torrent = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request(name,
                listOf(TorrentMetainfoBuilder.Entry(listOf(name),
                    payload.size.toLong()) { payload.inputStream() }), emptyList(), private = true, pieceLength = 16_384))
            assertTrue(seeder.addStopped(torrent.torrent, seedRoot) is LocalAddResult.AddedStopped)
            assertEquals(LocalCommandOutcome.VERIFIED, seeder.resume(torrent.infoHashV1).outcome)
            rule.waitUntil(30_000) { seeder.status(torrent.infoHashV1)?.state == LocalTransferState.SEEDING }
            return payload to torrent
        }

        try {
            seeder.start()
            val seedLimits = LocalRateLimits(uploadBytesPerSecond = 48 * 1024)
            assertEquals(seedLimits, seeder.setRateLimits(seedLimits))
            val firstName = "proxied-bytes.bin"
            val (payload, torrent) = seed(firstName, 1)
            val peer = InetSocketAddress("127.0.0.2", seeder.listenPort())
            assertTrue(peer.port > 0)
            val witness = InstalledSocks5Relay("127.0.0.5", "127.0.0.6", peer.port, "fixture", "disposable-secret")
            relay = witness
            val proxy = LocalPeerProxy("127.0.0.5", witness.port, "fixture", "disposable-secret")
            val launch = Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            ActivityScenario.launch<MainActivity>(launch).use {
                LazyComposeActions.activateOnce(rule, hasTestTag(ChunksSemantics.FOOTER_OPTIONS))
                LazyComposeActions.replaceText(rule, hasSetTextAction() and hasText("Search options"), "peer proxy")
                LazyComposeActions.activateOnce(rule, hasClickAction() and
                    hasText("SOCKS5 proxy for peers and trackers on this device · in Privacy & network"))
                LazyComposeActions.replaceText(rule, hasTestTag("$PEER_PROXY_TAG.host"), proxy.host)
                LazyComposeActions.replaceText(rule, hasTestTag("$PEER_PROXY_TAG.port"), proxy.port.toString())
                LazyComposeActions.replaceText(rule, hasTestTag("$PEER_PROXY_TAG.user"), requireNotNull(proxy.username))
                LazyComposeActions.replaceText(rule, hasTestTag("$PEER_PROXY_TAG.password"), "disposable-secret")
                LazyComposeActions.activateOnce(rule, hasTestTag("$PEER_PROXY_TAG.use"))
                rule.waitUntil(15_000) { store.read() == SavedPeerProxy.Usable(proxy) }
            }
            assertNull(LocalEngineHolder.current())
            val downloader = LocalEngineHolder.get(context)
            live = downloader
            assertEquals(proxy, downloader.peerProxy())
            assertEquals(0, downloader.listenPort())
            assertTrue(!downloader.isDhtEnabled())

            val firstHash = torrent.infoHashV1
            assertTrue(downloader.addStopped(torrent.torrent, proxyTarget, listOf(peer)) is LocalAddResult.AddedStopped)
            hashes += firstHash
            assertEquals(LocalCommandOutcome.VERIFIED, downloader.resume(firstHash).outcome)
            val observedPeers = mutableSetOf<String>()
            rule.waitUntil(40_000) {
                downloader.connectPeer(firstHash, peer)
                observedPeers += seeder.connectedPeers(firstHash).orEmpty().map { it.address }
                downloader.status(firstHash)?.state == LocalTransferState.SEEDING
            }
            assertTrue(witness.connects.contains("127.0.0.2:${peer.port}"))
            assertEquals(setOf("127.0.0.6"), observedPeers)
            assertArrayEquals(payload, File(proxyTarget, firstName).readBytes())
            assertArrayEquals(payload, File(seedRoot, firstName).readBytes())
            assertEquals(LocalCommandOutcome.VERIFIED, downloader.pause(firstHash).outcome)

            witness.close()
            val secondName = "no-fallback-bytes.bin"
            val (controlBytes, control) = seed(secondName, 2)
            val secondHash = control.infoHashV1
            assertTrue(downloader.addStopped(control.torrent, proxyTarget, listOf(peer)) is LocalAddResult.AddedStopped)
            hashes += secondHash
            assertEquals(LocalCommandOutcome.VERIFIED, downloader.resume(secondHash).outcome)
            repeat(45) {
                downloader.connectPeer(secondHash, peer)
                assertTrue(seeder.connectedPeers(secondHash).orEmpty().isEmpty())
                SystemClock.sleep(125)
            }
            assertEquals(0L, downloader.status(secondHash)?.payloadDownloadedBytes)
            assertEquals(0L, downloader.status(secondHash)?.doneBytes)
            assertEquals(LocalCommandOutcome.VERIFIED, downloader.pause(secondHash).outcome)
            assertEquals(SavedPeerProxy.Usable(proxy), store.read())

            direct.start()
            assertTrue(direct.addStopped(control.torrent, directTarget, listOf(peer)) is LocalAddResult.AddedStopped)
            assertEquals(LocalCommandOutcome.VERIFIED, direct.resume(secondHash).outcome)
            rule.waitUntil(30_000) {
                direct.connectPeer(secondHash, peer)
                direct.status(secondHash)?.state == LocalTransferState.SEEDING
            }
            assertArrayEquals(controlBytes, File(directTarget, secondName).readBytes())
            assertArrayEquals(controlBytes, File(seedRoot, secondName).readBytes())
        } finally {
            live?.let { downloader -> hashes.forEach { downloader.removeKeepingData(it) } }
            LocalEngineHolder.stopPeerProxy(context)
            relay?.close()
            direct.close()
            seeder.close()
            root.deleteRecursively()
        }
    }
    @Test fun httpTrackerAnnouncesUseTheSameRelayAndRefuseDirectFallback() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue(InstrumentationRegistry.getArguments().getString("chunksInstalledProxyRoute") == "authorized" &&
            Build.HARDWARE in setOf("ranchu", "goldfish"))
        val context = instrumentation.targetContext
        val root = Files.createTempDirectory(context.cacheDir.toPath(), "installed-proxy-tracker").toFile()
        val name = "synthetic-tracker-routing.bin"
        val bytes = ByteArray(32_768) { (it % 223).toByte() }
        val source = File(root, name).apply { writeBytes(bytes) }
        val tracker = InstalledHttpTracker()
        val relay = InstalledSocks5Relay("127.0.0.5", "127.0.0.6", tracker.port, "fixture", "disposable-secret")
        val proxy = LocalPeerProxy("127.0.0.5", relay.port, "fixture", "disposable-secret")
        val torrent = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request(name,
            listOf(TorrentMetainfoBuilder.Entry(listOf(name), bytes.size.toLong()) { bytes.inputStream() }),
            trackerTiers = listOf(listOf("http://127.0.0.2:${tracker.port}/announce")), private = true,
            pieceLength = 16_384))
        fun announceFrom(address: String, selected: LocalPeerProxy? = null, verify: (LocalTorrentEngine) -> Unit) {
            LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "$address:0",
                minReconnectSeconds = 1, peerProxy = selected)).use { engine ->
                engine.start()
                assertTrue(engine.addStopped(torrent.torrent, root) is LocalAddResult.AddedStopped)
                assertEquals(LocalCommandOutcome.VERIFIED, engine.resume(torrent.infoHashV1).outcome)
                verify(engine)
            }
        }
        try {
            announceFrom("127.0.0.1", proxy) {
                rule.waitUntil(30_000) { tracker.senders.isNotEmpty() }
                assertEquals(setOf("127.0.0.6"), tracker.senders.toSet())
                assertTrue(relay.connects.contains("127.0.0.2:${tracker.port}"))
            }
            relay.close()
            val previous = tracker.senders.size
            announceFrom("127.0.0.4", proxy) { engine ->
                rule.waitUntil(30_000) {
                    (engine.status(torrent.infoHashV1)?.trackers?.failing ?: 0) > 0
                }
                assertEquals(previous, tracker.senders.size)
            }
            announceFrom("127.0.0.3") {
                rule.waitUntil(30_000) { tracker.senders.size > previous }
                assertTrue(tracker.senders.drop(previous).all { it != "127.0.0.6" })
            }
            assertArrayEquals(bytes, source.readBytes())
        } finally {
            relay.close()
            tracker.close()
            root.deleteRecursively()
        }
    }

}

/** Replies to the disposable announce route only, and retains only the sender's loopback address. */
private class InstalledHttpTracker : AutoCloseable {
    private val listener = ServerSocket().apply { bind(InetSocketAddress("127.0.0.2", 0)) }
    val port get() = listener.localPort
    val senders = CopyOnWriteArrayList<String>()

    init {
        thread(isDaemon = true) {
            while (!listener.isClosed) {
                val connection = try { listener.accept() } catch (_: java.io.IOException) { break }
                connection.use { peer ->
                    runCatching {
                        peer.soTimeout = 3000
                        val input = peer.getInputStream()
                        val first = ByteArrayOutputStream()
                        while (first.size() < 4096) {
                            val byte = input.read()
                            if (byte < 0 || byte == 10) break
                            first.write(byte)
                        }
                        if (first.toString(Charsets.US_ASCII.name()).startsWith("GET /announce?")) {
                            senders += peer.inetAddress.hostAddress.orEmpty()
                            val body = "d8:intervali120e5:peers0:e"
                            val response = "HTTP/1.0 200 OK\r\nContent-Type: text/plain\r\n" +
                                "Content-Length: ${body.length}\r\n\r\n$body"
                            peer.getOutputStream().write(response.toByteArray(Charsets.US_ASCII))
                        }
                    }
                }
            }
        }
    }

    override fun close() = listener.close()
}
