package io.github.gamesbyian.chunks.engine

import java.io.File
import java.net.InetSocketAddress
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.libtorrent4j.Entry
import org.libtorrent4j.TorrentBuilder

/**
 * O223 with the real native library: a certificate given in memory lets an SSL torrent seed and a
 * restarted or newly added transfer pick up its stored certificate on the engine's own request.
 * Peers without a certificate, or with one from another issuer, receive nothing.
 */
class LocalSslTorrentEngineTest {
    @get:Rule val temp = TemporaryFolder()
    private val engines = mutableListOf<LocalTorrentEngine>()

    @Before fun native() = DesktopLibtorrent.ensureLoaded()
    @After fun close() = engines.forEach { runCatching { it.close() } }

    private fun credential(cert: String, key: String) = LocalSslCredential(cert.toByteArray(), key.toByteArray())

    private fun engine(sslListen: Boolean = false, proxy: LocalPeerProxy? = null, route: LocalRequiredRoute? = null,
                       stored: (String) -> LocalSslCredential? = { null }) =
        LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0", enableDht = false, enableLsd = false,
            allowMultipleConnectionsPerIp = true, minReconnectSeconds = 1, peerProxy = proxy, requiredRoute = route,
            sslListen = sslListen, sslCredentials = stored)).also { it.start(); engines += it }

    private fun waitFor(timeoutMs: Long, condition: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000
        while (System.nanoTime() < deadline) { if (condition()) return true; Thread.sleep(50) }
        return condition()
    }

    private val payload = ByteArray(40_000) { (it * 7 + 3).toByte() }

    private fun sslTorrent(): Pair<File, ByteArray> {
        val folder = temp.newFolder()
        val file = File(folder, "fixture.bin").apply { writeBytes(payload) }
        val root = TorrentBuilder().path(file).pieceSize(16_384).flags(TorrentBuilder.V1_ONLY).generate().entry()
        root.dictionary().getValue("info").dictionary()["ssl-cert"] = Entry(SslTorrentFixture.ROOT)
        return folder to root.bencode()
    }

    private fun receive(engine: LocalTorrentEngine, torrent: ByteArray, seedPort: Int): Pair<String, File> {
        val folder = temp.newFolder()
        val row = (engine.addStopped(torrent, folder) as LocalAddResult.AddedStopped).status
        assertEquals(LocalCommandOutcome.VERIFIED, engine.resume(row.infoHash).outcome)
        Thread.sleep(300)
        assertTrue(engine.connectPeer(row.infoHash, InetSocketAddress("127.0.0.1", seedPort)))
        return row.infoHash to File(folder, "fixture.bin")
    }

    @Test fun aGivenCertificateSeedsAndAStoredOneIsAppliedOnTheEnginesRequest() {
        val seed = engine()
        val (folder, torrent) = sslTorrent()
        val row = (seed.addStopped(torrent, folder) as LocalAddResult.AddedStopped).status
        assertEquals(0, seed.sslListenPort())
        assertEquals(LocalCommandOutcome.VERIFIED, seed.resume(row.infoHash).outcome)
        assertTrue(waitFor(10_000) { seed.sslStatus(row.infoHash)?.needsCertificate == true })
        val wrongRoot = SslTorrentFixture.FOREIGN_CERT
        assertEquals(LocalSslOutcome.CHANGED,
            seed.installSslCertificate(seed.status(row.infoHash)!!, wrongRoot, credential(SslTorrentFixture.SOURCE_CERT, SslTorrentFixture.SOURCE_KEY)))
        assertEquals(LocalSslOutcome.INSTALLED, seed.installSslCertificate(seed.status(row.infoHash)!!,
            SslTorrentFixture.ROOT, credential(SslTorrentFixture.SOURCE_CERT, SslTorrentFixture.SOURCE_KEY)))
        val status = requireNotNull(seed.sslStatus(row.infoHash))
        assertTrue(status.installed && status.listening && !status.needsCertificate)
        assertEquals(SslTorrentFixture.ROOT, status.rootPem)
        assertTrue(waitFor(10_000) { seed.status(row.infoHash)?.state == LocalTransferState.SEEDING })
        val port = seed.sslListenPort()
        assertTrue(port > 0)

        // A stored certificate is applied when the engine asks for it, with no Details action.
        val asked = mutableListOf<String>()
        val recipient = engine(sslListen = true) { key ->
            asked += key
            credential(SslTorrentFixture.RECIPIENT_CERT, SslTorrentFixture.RECIPIENT_KEY)
        }
        val (hash, received) = receive(recipient, torrent, port)
        assertTrue("SSL peer delivered the payload", waitFor(20_000) { recipient.status(hash)?.progressPpm == 1_000_000 })
        assertArrayEquals(payload, received.readBytes())
        assertEquals(listOf(hash), asked.distinct())
        assertTrue(recipient.sslStatus(hash).toString().replace(SslTorrentFixture.ROOT, "ROOT"), recipient.sslStatus(hash)!!.installed)

        // No certificate: the engine reports the need and nothing arrives.
        var stored = false
        val bare = engine(sslListen = true) {
            if (stored) credential(SslTorrentFixture.RECIPIENT_CERT, SslTorrentFixture.RECIPIENT_KEY) else null
        }
        val (bareHash, late) = receive(bare, torrent, port)
        assertTrue(waitFor(5_000) { bare.sslStatus(bareHash)?.needsCertificate == true })
        Thread.sleep(3_000)
        assertEquals(0, bare.status(bareHash)?.progressPpm)
        assertFalse(bare.sslStatus(bareHash)!!.installed)
        // A certificate stored later is applied when the state is read again, with no restart.
        stored = true
        assertTrue(bare.sslStatus(bareHash)!!.installed)
        assertTrue(bare.connectPeer(bareHash, InetSocketAddress("127.0.0.1", port)))
        assertTrue(waitFor(20_000) { bare.status(bareHash)?.progressPpm == 1_000_000 })
        assertArrayEquals(payload, late.readBytes())

        // A same-name certificate from another issuer is rejected by the seed.
        val foreign = engine(sslListen = true) { credential(SslTorrentFixture.FOREIGN_CERT, SslTorrentFixture.FOREIGN_KEY) }
        val (foreignHash, _) = receive(foreign, torrent, port)
        Thread.sleep(4_000)
        assertEquals(0, foreign.status(foreignHash)?.progressPpm)
    }

    @Test fun ordinaryTorrentsAreRefusedAndNoStoredCertificateIsUsedWithoutListening() {
        val engine = engine()
        val folder = temp.newFolder()
        File(folder, "plain.bin").writeBytes(payload)
        val torrent = TorrentBuilder().path(File(folder, "plain.bin")).pieceSize(16_384).flags(TorrentBuilder.V1_ONLY)
            .generate().entry().bencode()
        val row = (engine.addStopped(torrent, folder) as LocalAddResult.AddedStopped).status
        assertNull(engine.sslStatus(row.infoHash))
        assertEquals(LocalSslOutcome.NOT_SSL, engine.installSslCertificate(row, SslTorrentFixture.ROOT,
            credential(SslTorrentFixture.SOURCE_CERT, SslTorrentFixture.SOURCE_KEY)))
        assertEquals(0, engine.sslListenPort())
        assertEquals(LocalSslOutcome.NOT_FOUND, engine.installSslCertificate(row.copy(infoHash = "0".repeat(40)),
            SslTorrentFixture.ROOT, credential(SslTorrentFixture.SOURCE_CERT, SslTorrentFixture.SOURCE_KEY)))
    }

    @Test fun sslListeningNeverOpensUnderAProxyOrAHeldRoute() {
        val proxied = engine(sslListen = true, proxy = LocalPeerProxy("127.0.0.1", 9))
        assertEquals("Proxy read back with SSL listening configured", 9, proxied.peerProxy()?.port)
        assertEquals(0, proxied.sslListenPort())
        assertEquals(0, proxied.listenPort())
        val held = engine(sslListen = true, route = LocalRequiredRoute.HELD)
        assertEquals(LocalRequiredRoute.HELD, held.requiredRoute())
        assertEquals(0, held.sslListenPort())
        val open = engine(sslListen = true)
        assertTrue(waitFor(3_000) { open.sslListenPort() > 0 })
        assertNotNull(open.listenPort().takeIf { it > 0 })
        // Turning on a proxy or a held route later closes the SSL listener too.
        assertEquals(LocalPeerProxyChange.VERIFIED, open.setPeerProxy(LocalPeerProxy("127.0.0.1", 9)))
        assertEquals(0, open.sslListenPort())
        assertEquals(LocalPeerProxyChange.VERIFIED, open.setPeerProxy(null))
        assertTrue(waitFor(3_000) { open.sslListenPort() > 0 })
        assertTrue(open.setRequiredRoute(LocalRequiredRoute.HELD))
        assertEquals(0, open.sslListenPort())
        assertTrue(open.setRequiredRoute(null))
        assertTrue(waitFor(3_000) { open.sslListenPort() > 0 })
    }
}
