package io.github.gamesbyian.chunks.engine

import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import java.io.File
import java.net.InetSocketAddress
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.libtorrent4j.Entry
import org.libtorrent4j.TorrentBuilder
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** O175/O223: an SSL torrent with only a v2 identity takes a certificate and moves data between two certified peers. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35], shadows = [ResumeHostOsShadow::class])
class LocalSslPureV2EngineTest {
    @get:Rule val temp = TemporaryFolder()

    private fun waitFor(what: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + 20_000_000_000L
        while (!condition()) {
            assertTrue(what, System.nanoTime() < deadline)
            Thread.sleep(50)
        }
    }

    @Test fun aCertifiedPeerReceivesEveryByte() {
        DesktopLibtorrent.ensureLoaded()
        val payload = ByteArray(40_000) { (it * 7 + 3).toByte() }
        val source = temp.newFolder()
        val file = File(source, "fixture.bin").apply { writeBytes(payload) }
        val root = TorrentBuilder().path(file).pieceSize(16_384).flags(TorrentBuilder.V2_ONLY).generate().entry()
        root.dictionary().getValue("info").dictionary()["ssl-cert"] = Entry(SslTorrentFixture.ROOT)
        val torrent = root.bencode()
        val identity = TorrentMetainfoReader.inspectV2(torrent).identity
        assertNull(identity.v1)
        fun engine() = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0", enableDht = false, enableLsd = false,
            allowMultipleConnectionsPerIp = true, minReconnectSeconds = 1, stateDirectory = temp.newFolder())).also { it.start() }
        fun start(engine: LocalTorrentEngine, place: File, cert: String, key: String): String {
            val added = engine.addStoppedChecked(torrent, place, identity)
            assertTrue("$added", added is LocalAddResult.AddedStopped)
            val row = (added as LocalAddResult.AddedStopped).status
            assertEquals(LocalSslOutcome.INSTALLED, engine.installSslCertificate(row, SslTorrentFixture.ROOT,
                LocalSslCredential(cert.toByteArray(), key.toByteArray())))
            assertEquals(LocalCommandOutcome.VERIFIED, engine.resume(row.infoHash).outcome)
            assertTrue(engine.sslStatus(row.infoHash)!!.installed)
            return row.infoHash
        }
        engine().use { seed ->
            engine().use { recipient ->
                val hash = start(seed, source, SslTorrentFixture.SOURCE_CERT, SslTorrentFixture.SOURCE_KEY)
                waitFor("seeding") { seed.status(hash)?.state == LocalTransferState.SEEDING }
                val place = temp.newFolder()
                start(recipient, place, SslTorrentFixture.RECIPIENT_CERT, SslTorrentFixture.RECIPIENT_KEY)
                Thread.sleep(300)
                assertTrue(recipient.connectPeer(hash, InetSocketAddress("127.0.0.1", seed.sslListenPort())))
                waitFor("received") { recipient.status(hash)?.progressPpm == 1_000_000 }
                assertArrayEquals(payload, File(place, "fixture.bin").readBytes())
            }
        }
    }
}
