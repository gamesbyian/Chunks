package io.github.gamesbyian.chunks

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.gamesbyian.chunks.create.PeerCertificateRoot
import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import io.github.gamesbyian.chunks.engine.LocalAddResult
import io.github.gamesbyian.chunks.engine.LocalCommandOutcome
import io.github.gamesbyian.chunks.engine.LocalEngineConfig
import io.github.gamesbyian.chunks.engine.LocalSslOutcome
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalTransferState
import io.github.gamesbyian.chunks.engine.SslTorrentFixture
import java.io.File
import java.net.InetSocketAddress
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * O223 on the installed app: Android's PKCS #12 provider reads the person's file, the keystore
 * seals it, and a stored certificate lets an SSL torrent receive exact bytes from a certified seed.
 * A peer with no certificate receives nothing.
 */
@RunWith(AndroidJUnit4::class)
class LocalSslTorrentInstrumentedTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    private fun waitFor(timeoutMs: Long, condition: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000
        while (System.nanoTime() < deadline) { if (condition()) return true; Thread.sleep(50) }
        return condition()
    }

    @Test fun keystoreSealedCertificateReceivesFromACertifiedSeedAndABarePeerDoesNot() {
        val work = File(context.cacheDir, "ssl-torrent-test").apply { deleteRecursively(); check(mkdirs()) }
        val engines = mutableListOf<LocalTorrentEngine>()
        val store = LocalSslCredentialStore(File(work, "creds"), LocalSslCredentialStore.Keystore())
        try {
            val payload = ByteArray(40_000) { (it * 13 + 1).toByte() }
            val seedFolder = File(work, "seed").apply { check(mkdirs()) }
            val source = File(seedFolder, "fixture.bin").apply { writeBytes(payload) }
            // Create reads the issuer with Android's certificate provider and publishes that certificate alone.
            val issuer = PeerCertificateRoot.read(("Issued for Example Person\n" + SslTorrentFixture.ROOT).toByteArray())
            assertEquals(SslTorrentFixture.ROOT, issuer.pem)
            assertThrows(IllegalArgumentException::class.java) { PeerCertificateRoot.read(SslTorrentFixture.SOURCE_CERT.toByteArray()) }
            val torrent = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request("fixture.bin",
                listOf(TorrentMetainfoBuilder.Entry(listOf("fixture.bin"), source.length()) { source.inputStream() }),
                peerRoot = issuer)).torrent
            fun engine(listen: Boolean, stored: (String) -> io.github.gamesbyian.chunks.engine.LocalSslCredential? = { null }) =
                LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0", allowMultipleConnectionsPerIp = true,
                    minReconnectSeconds = 1, sslListen = listen, sslCredentials = stored)).also { it.start(); engines += it }

            // The person's PKCS #12 file, read by Android's provider and checked against the torrent's root.
            val password = SslTorrentFixture.PASSWORD.toCharArray()
            val foreign = LocalSslCredentialImport.read(SslTorrentFixture.FOREIGN_P12, password, SslTorrentFixture.ROOT, "fixture.bin")
            assertTrue(foreign is LocalSslCredentialImport.Result.Refused)
            val accepted = LocalSslCredentialImport.read(SslTorrentFixture.RECIPIENT_P12, password, SslTorrentFixture.ROOT,
                "fixture.bin") as LocalSslCredentialImport.Result.Accepted

            val seed = engine(listen = false)
            val row = (seed.addStopped(torrent, seedFolder) as LocalAddResult.AddedStopped).status
            assertEquals(LocalCommandOutcome.VERIFIED, seed.resume(row.infoHash).outcome)
            assertEquals(LocalSslOutcome.INSTALLED, seed.installSslCertificate(seed.status(row.infoHash)!!, SslTorrentFixture.ROOT,
                io.github.gamesbyian.chunks.engine.LocalSslCredential(SslTorrentFixture.SOURCE_CERT.toByteArray(),
                    SslTorrentFixture.SOURCE_KEY.toByteArray())))
            assertTrue(waitFor(15_000) { seed.status(row.infoHash)?.state == LocalTransferState.SEEDING })
            val port = seed.sslListenPort()
            assertTrue(port > 0)

            val key = row.infoHash.lowercase()
            assertTrue(store.write(key, SslTorrentFixture.ROOT, accepted.credential))
            val sealed = File(work, "creds").listFiles()!!.single().readBytes()
            assertFalse(String(sealed, Charsets.ISO_8859_1).contains("PRIVATE KEY"))
            assertTrue(store.any())

            for (withCertificate in listOf(false, true)) {
                val folder = File(work, if (withCertificate) "certified" else "bare").apply { check(mkdirs()) }
                val receiver = engine(listen = true) { if (withCertificate) store.read(it) else null }
                val added = (receiver.addStopped(torrent, folder) as LocalAddResult.AddedStopped).status
                assertEquals(LocalCommandOutcome.VERIFIED, receiver.resume(added.infoHash).outcome)
                Thread.sleep(300)
                assertTrue(receiver.connectPeer(added.infoHash, InetSocketAddress("127.0.0.1", port)))
                if (withCertificate) {
                    assertTrue(waitFor(30_000) { receiver.status(added.infoHash)?.progressPpm == 1_000_000 })
                    assertArrayEquals(payload, File(folder, "fixture.bin").readBytes())
                    assertTrue(receiver.sslStatus(added.infoHash)!!.installed)
                } else {
                    assertTrue(waitFor(10_000) { receiver.sslStatus(added.infoHash)?.needsCertificate == true })
                    Thread.sleep(4_000)
                    assertEquals(0, receiver.status(added.infoHash)?.progressPpm)
                }
            }
            assertTrue(store.delete(key))
            assertNull(store.read(key))
        } finally {
            engines.forEach { runCatching { it.close() } }
            work.deleteRecursively()
        }
    }
}
