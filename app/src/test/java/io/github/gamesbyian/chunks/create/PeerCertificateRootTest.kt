package io.github.gamesbyian.chunks.create

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.CertificateFile
import io.github.gamesbyian.chunks.engine.DesktopLibtorrent
import io.github.gamesbyian.chunks.engine.LocalAddResult
import io.github.gamesbyian.chunks.engine.LocalEngineConfig
import io.github.gamesbyian.chunks.engine.LocalSslCredential
import io.github.gamesbyian.chunks.engine.LocalSslOutcome
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.SslTorrentFixture
import io.github.gamesbyian.chunks.model.TorrentIdentity
import java.io.ByteArrayInputStream
import java.io.File
import java.net.InetSocketAddress
import java.util.Date
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode
import org.robolectric.shadows.ShadowContentResolver

/** O223 creation: the published root is one checked public certificate, and it really decides who receives the files. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35], shadows = [io.github.gamesbyian.chunks.engine.ResumeHostOsShadow::class])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class PeerCertificateRootTest {
    @get:Rule val temp = TemporaryFolder()
    private val engines = mutableListOf<LocalTorrentEngine>()
    @After fun close() = engines.forEach { runCatching { it.close() } }

    private val payload = ByteArray(40_000) { (it * 7 + 3).toByte() }
    private val root get() = PeerCertificateRoot.read(SslTorrentFixture.ROOT.toByteArray())
    private fun request(hybrid: Boolean = false, chosen: PeerCertificateRoot? = root, seeds: List<String> = emptyList()) =
        TorrentMetainfoBuilder.Request("fixture.bin",
            listOf(TorrentMetainfoBuilder.Entry(listOf("fixture.bin"), payload.size.toLong()) { ByteArrayInputStream(payload) }),
            hybrid = hybrid, peerRoot = chosen, webSeeds = seeds)

    private fun refusal(file: ByteArray, now: Date = Date()) =
        assertThrows(IllegalArgumentException::class.java) { PeerCertificateRoot.read(file, now) }.message.orEmpty()

    @Test fun onlyOneCurrentRootIsAcceptedAndNothingElseInTheFileIsPublished() {
        val noted = "Issued for Example Person\n" + SslTorrentFixture.ROOT + "\ntrailing note\n"
        assertEquals(SslTorrentFixture.ROOT, PeerCertificateRoot.read(noted.toByteArray()).pem)
        assertTrue(refusal((SslTorrentFixture.ROOT + SslTorrentFixture.SOURCE_KEY).toByteArray()).contains("private key"))
        assertTrue(refusal((SslTorrentFixture.ROOT + SslTorrentFixture.SOURCE_CERT).toByteArray()).contains("exactly one"))
        assertTrue(refusal(SslTorrentFixture.SOURCE_CERT.toByteArray()).contains("cannot issue"))
        assertTrue(refusal("not a certificate".toByteArray()).contains("not a PEM or DER"))
        assertTrue(refusal((SslTorrentFixture.ROOT + SslTorrentFixture.SOURCE_CERT.dropLast(30)).toByteArray()).contains("not a PEM or DER"))
        assertEquals("DER", SslTorrentFixture.ROOT, PeerCertificateRoot.read(io.github.gamesbyian.chunks.CertificateFile
            .read(noted.toByteArray()).single().encoded).pem)
        assertTrue(refusal(ByteArray(PeerCertificateRoot.MAX_FILE + 1)).contains("64 KB"))
        assertTrue(refusal(SslTorrentFixture.ROOT.toByteArray(), Date(0)).contains("not yet valid"))
    }

    @Test fun selectedCertificateDocumentUsesTheBoundedProviderRead() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val file = temp.newFile("issuer.pem").apply { writeText(SslTorrentFixture.ROOT) }
        val uri = Uri.parse("content://chunks.fixture.certificate/issuer")
        val provider = object : ContentProvider() {
            override fun onCreate() = true
            override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
                assertEquals("r", mode)
                return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            }
            override fun getType(uri: Uri) = "application/x-x509-ca-cert"
            override fun query(uri: Uri, p: Array<out String>?, s: String?, a: Array<out String>?, o: String?) = null
            override fun insert(uri: Uri, values: ContentValues?) = null
            override fun delete(uri: Uri, s: String?, a: Array<out String>?) = 0
            override fun update(uri: Uri, values: ContentValues?, s: String?, a: Array<out String>?) = 0
        }
        provider.attachInfo(context, android.content.pm.ProviderInfo().apply { authority = uri.authority })
        ShadowContentResolver.registerProviderInternal(requireNotNull(uri.authority), provider)
        assertEquals(SslTorrentFixture.ROOT, PeerCertificateRoot.readDocument(context, uri).pem)
        file.writeBytes(ByteArray(PeerCertificateRoot.MAX_FILE + 8192))
        assertEquals(PeerCertificateRoot.MAX_FILE + 1,
            CertificateFile.readDocument(context.contentResolver, uri, PeerCertificateRoot.MAX_FILE)?.size)
    }

    @Test fun theRequirementChangesTheHashAndLeavesNoWayAroundIt() {
        val open = TorrentMetainfoBuilder.build(request(chosen = null))
        val closed = TorrentMetainfoBuilder.build(request())
        assertNotEquals(open.infoHashV1, closed.infoHashV1)
        assertNotNull(open.magnet)
        assertNull(closed.magnet)
        assertNull(closed.browserFileSha256)
        assertNull(BrowserSeederExport.prepare(closed, request()))
        assertFalse(PublicShareManifest.available(closed, false))
        assertThrows(IllegalArgumentException::class.java) {
            TorrentMetainfoBuilder.build(request(seeds = listOf("https://files.example/fixture.bin")))
        }
    }

    private fun engine() = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0", enableDht = false,
        enableLsd = false, allowMultipleConnectionsPerIp = true, minReconnectSeconds = 1,
        // Verified v2 and hybrid jobs are only accepted with the real resume database.
        stateDirectory = temp.newFolder())).also { it.start(); engines += it }

    private fun waitFor(timeoutMs: Long, condition: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000
        while (System.nanoTime() < deadline) { if (condition()) return true; Thread.sleep(50) }
        return condition()
    }

    private fun deliversOnlyToCertifiedPeers(hybrid: Boolean, v2Only: Boolean) {
        DesktopLibtorrent.ensureLoaded()
        val created = TorrentMetainfoBuilder.buildForShare(request(hybrid), v2Only)
        val seeder = engine()
        val outcome = CreateSeedCopy.copyVerifyAndSeed(request(hybrid), created, temp.newFolder(), seeder)
        assertTrue("$outcome", outcome is CreateSeedCopy.Outcome.Seeding)
        val seed = (outcome as CreateSeedCopy.Outcome.Seeding).registration
        fun certify(engine: LocalTorrentEngine, hash: String, cert: String, key: String) = assertEquals(LocalSslOutcome.INSTALLED,
            engine.installSslCertificate(engine.status(hash)!!, root.pem, LocalSslCredential(cert.toByteArray(), key.toByteArray())))
        certify(seeder, seed.infoHash, SslTorrentFixture.SOURCE_CERT, SslTorrentFixture.SOURCE_KEY)
        assertTrue(waitFor(5_000) { seeder.sslListenPort() > 0 })

        fun join(cert: String, key: String): Pair<LocalTorrentEngine, Pair<String, File>> {
            val peer = engine()
            val folder = temp.newFolder()
            val identity = TorrentIdentity((created as? TorrentMetainfoBuilder.Result)?.infoHashV1, created.infoHashV2)
            val added = if (identity.v2 == null) peer.addStopped(created.torrent, folder)
                else peer.addStoppedChecked(created.torrent, folder, identity)
            val hash = (added as LocalAddResult.AddedStopped).status.infoHash
            peer.resume(hash)
            certify(peer, hash, cert, key)
            assertTrue(peer.connectPeer(hash, InetSocketAddress("127.0.0.1", seeder.sslListenPort())))
            return peer to (hash to File(folder, "fixture.bin"))
        }
        val (peer, received) = join(SslTorrentFixture.RECIPIENT_CERT, SslTorrentFixture.RECIPIENT_KEY)
        assertTrue("A certified peer received the payload", waitFor(20_000) { peer.status(received.first)?.progressPpm == 1_000_000 })
        assertTrue(peer.flushCompletedForLibraryRead(received.first, timeoutMs = 20_000L))
        assertArrayEquals(payload, received.second.readBytes())
        val (stranger, refused) = join(SslTorrentFixture.FOREIGN_CERT, SslTorrentFixture.FOREIGN_KEY)
        Thread.sleep(3_000)
        assertEquals(0, stranger.status(refused.first)?.progressPpm)
    }

    @Test fun aCreatedV1TorrentReachesOnlyPeersCertifiedByItsRoot() = deliversOnlyToCertifiedPeers(hybrid = false, v2Only = false)
    @Test fun aCreatedHybridTorrentReachesOnlyPeersCertifiedByItsRoot() = deliversOnlyToCertifiedPeers(hybrid = true, v2Only = false)
    @Test fun aCreatedV2TorrentReachesOnlyPeersCertifiedByItsRoot() = deliversOnlyToCertifiedPeers(hybrid = false, v2Only = true)
}
