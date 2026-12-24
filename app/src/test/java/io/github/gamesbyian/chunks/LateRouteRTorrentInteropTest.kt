package io.github.gamesbyian.chunks

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.engine.DesktopLibtorrent
import io.github.gamesbyian.chunks.engine.LocalAddResult
import io.github.gamesbyian.chunks.engine.LocalEngineConfig
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.model.SmartRoutingPolicyStore
import io.github.gamesbyian.chunks.model.SmartRoutingPreview
import io.github.gamesbyian.chunks.rpc.ClientOperations
import io.github.gamesbyian.chunks.rpc.ClientRunState
import io.github.gamesbyian.chunks.rpc.RTorrentClientAdapter
import io.github.gamesbyian.chunks.rpc.RTorrentRemote
import io.github.gamesbyian.chunks.rpc.RemoteCredentials
import java.io.File
import java.net.InetSocketAddress
import java.security.MessageDigest
import java.security.SecureRandom
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * O153 against REAL rTorrent: a permission saved for one magnet copies the job once, stopped, after its metadata reaches
 * this device's engine. Skipped unless CHUNKS_INTEROP_RTORRENT_URL/_PASS are set. Prints no endpoint, credential, path or
 * name; removes only its own job.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LateRouteRTorrentInteropTest {
    @get:Rule val temp = TemporaryFolder()
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val engines = ArrayList<LocalTorrentEngine>()

    @Before fun native() = DesktopLibtorrent.ensureLoaded()
    @After fun stop() { engines.forEach { it.close() } }

    private fun env(name: String) = System.getenv("CHUNKS_INTEROP_RTORRENT_$name").orEmpty()
    private fun engine() = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0",
        allowMultipleConnectionsPerIp = true)).also { it.start(); engines += it }

    @Test fun aSavedPermissionCopiesOneStoppedJobToRealRTorrentOnce(): Unit = runBlocking {
        assumeTrue("Real rTorrent not configured", env("URL").isNotBlank() && env("PASS").isNotBlank())
        val remote = RTorrentRemote(RemoteCredentials(env("URL"), env("USER"), env("PASS")))
        val target = ClientOperations(RTorrentClientAdapter(remote), 60, 500)
        val directory = requireNotNull(target.session().defaultDownloadDirectory)
        val id = requireNotNull(RTorrentStallClient.idOf(remote))

        val song = ByteArray(1024).also(SecureRandom()::nextBytes)
        val name = "chunks-late-" + System.nanoTime().toString(36) + ".mp3"
        val metainfo = "d4:infod6:lengthi1024e4:name${name.length}:${name}12:piece lengthi16384e6:pieces20:".toByteArray() +
            MessageDigest.getInstance("SHA-1").digest(song) + "ee".toByteArray()
        val seeder = engine()
        val seedPlace = temp.newFolder("seeder").canonicalFile
        File(seedPlace, name).writeBytes(song)
        val hash = (seeder.addStopped(metainfo, seedPlace) as LocalAddResult.AddedStopped).status.infoHash

        val source = engine()
        val place = temp.newFolder("source").canonicalFile
        val fence = LocalScreenObservationRevision()
        val places = object : LocalClientPlaces {
            override fun defaultDirectory() = place.path
            override fun resolve(directory: String?) =
                if (directory == null) place else LocalClientPlaces.within(listOf(place), directory)
        }
        val sourceOps = ClientOperations(LocalTorrentClient({ source }, places = places, fence = LocalWriteFence.of(fence)), 40, 100)

        val policies = SmartRoutingPolicyStore(context)
        assertEquals(SmartRoutingPolicyStore.Save.SAVED, policies.save((policies.read() as SmartRoutingPolicyStore.Read.Ready).revision,
            SmartRoutingPolicyStore.Policy(true,
                rules = listOf(SmartRoutingPreview.Rule("music", 0, SmartRoutingPreview.Kind.MUSIC, 90, id)))))
        val revision = (policies.read() as SmartRoutingPolicyStore.Read.Ready).revision
        val store = LateRouteGrantStore(context)
        val pending = source.addMagnet("magnet:?xt=urn:btih:$hash&tr=http%3A%2F%2F127.0.0.1%3A1%2Fannounce", place,
            listOf(InetSocketAddress("127.0.0.1", seeder.listenPort()))) as LocalAddResult.FetchingMetadata
        assertTrue(store.add(LateRouteGrants.grant(hash, pending.status.savePath,
            requireNotNull(pending.status.addedAtEpochMillis), id, id, directory, revision, "music")))
        // The same admission a background check uses for the saved client.
        val saved = RememberedRemoteProtocolProfiles.Profile(id, io.github.gamesbyian.chunks.model.RemoteBackendKind.RTORRENT, "Seedbox",
            RemoteCredentials(env("URL"), env("USER"), env("PASS")), null, 1000L)
        assertTrue(RemoteBackgroundMonitor.eligible(saved))
        assertNull("a changed owner", RemoteBackgroundMonitor.rTorrentCopyTarget(saved) { false })
        assertNull("another saved account", RemoteBackgroundMonitor.rTorrentCopyTarget(saved.copy(id = "$id-other")) { true })
        val move = requireNotNull(RemoteBackgroundMonitor.rTorrentCopyTarget(saved) { true })
        suspend fun tick() = LateRouteGrants.tick(context, move, id, { true }, { true }, engine = { source },
            source = { sourceOps }, store = store, policies = policies, receipts = ProtocolOperationReceiptOwner())
        try {
            assertEquals("metadata has not arrived", 0, tick())
            assertNull(target.client.torrent(hash))
            seeder.resume(hash)
            val deadline = System.currentTimeMillis() + 60_000
            while (source.status(hash)?.let { it.metadataKnown && it.stopped } != true) {
                check(System.currentTimeMillis() < deadline) { "Metadata did not arrive" }
                delay(50)
            }
            fence.acceptObservation(fence.snapshot(), source.list())
            assertEquals(1, tick())
            assertEquals(LateRouteGrant.State.COPIED, store.read()?.single()?.state)
            val copied = requireNotNull(target.client.torrent(hash))
            assertEquals(ClientRunState.STOPPED, copied.runState)
            assertEquals(song.size.toLong(), copied.totalBytes)
            assertNotNull("the job here stays", source.status(hash))
            assertEquals("used once", 0, tick())
            println("CHUNKS_LATE_ROUTE: RTORRENT copied=once state=stopped source=kept")
        } finally {
            if (target.client.torrent(hash) != null) target.remove(hash, deleteData = false)
        }
        assertNull(target.client.torrent(hash))
    }
}
