package io.github.gamesbyian.chunks.engine

import io.github.gamesbyian.chunks.EngineLocalDetailsPort
import io.github.gamesbyian.chunks.verifiedDiscovery
import io.github.gamesbyian.chunks.LocalStoppedSwarmReview
import io.github.gamesbyian.chunks.checkV2Disk
import io.github.gamesbyian.chunks.reviewV2Files
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.UnifiedTransferObservations
import java.io.File
import java.util.Random
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.libtorrent4j.TorrentBuilder

import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

/** Use the actual verified resume database required for pure v2 registration. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35], shadows = [ResumeHostOsShadow::class])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class LocalV2DiskCheckTest {
    @get:Rule val temp = TemporaryFolder()
    private val engines = ArrayList<LocalTorrentEngine>()

    @Before fun native() = DesktopLibtorrent.ensureLoaded()
    @After fun stop() { engines.forEach { runCatching { it.close() } } }

    private fun engine(state: File? = null) = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0",
        allowMultipleConnectionsPerIp = true, stateDirectory = state)).also { it.start(); engines += it }

    @Test fun localSourceLookupRequiresAllSuppliedTopicsAndRejectsV2Locator() {
        val engine = engine(temp.newFolder("state"))
        for (pure in listOf(true, false)) {
            val dir = temp.newFolder("source-$pure")
            val file = File(dir, "seed-$pure.bin").apply { writeBytes(ByteArray(65536).also { Random(55).nextBytes(it) }) }
            val torrent = TorrentBuilder().path(file).pieceSize(16384).apply {
                if (pure) flags(TorrentBuilder.V2_ONLY)
            }.generate().entry().bencode()
            val id = io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.inspectV2(torrent).identity
            val added = (engine.addStoppedChecked(torrent, dir, id) as LocalAddResult.AddedStopped).status
            assertEquals(LocalCommandOutcome.VERIFIED, engine.recheckRegistration(added).outcome)
            val digest = requireNotNull(id.v2)
            val magnet = "magnet:?xt=urn:btmh:1220$digest" + id.v1?.let { "&xt=urn:btih:$it" }.orEmpty()
            val input = requireNotNull(LocalStoppedSwarmReview.sourceInput(magnet))
            val found = requireNotNull(LocalStoppedSwarmReview.source(engine, input))
            assertEquals(id, found.key.identity)
            val owner = LocalFolderOwner(id, found.token, found.place)
            assertEquals(emptyList<LocalConnectedPeer>(), engine.reviewedPeers(owner))
            assertEquals(null, engine.reviewedPeers(owner.copy(token = "old")))
            assertEquals(null, engine.reviewedPeers(owner.copy(place = "/different")))
            assertEquals(listOf(found), LocalStoppedSwarmReview.choices(engine, found))
            assertEquals(null, LocalStoppedSwarmReview.source(engine, digest.take(40)))
            assertEquals(null, LocalStoppedSwarmReview.source(engine, "1:" + "f".repeat(40) + ":" + digest))
        }
    }

    @Test fun reviewedDiscoveryPinsBothTopicsRegistrationAndPlaceWithoutWideningTheSession() {
        val engine = engine(temp.newFolder("discovery"))
        val port = EngineLocalDetailsPort(engine)
        for (pure in listOf(true, false)) {
            val file = temp.newFile("discovery-$pure.bin").apply { writeBytes(ByteArray(65536)) }
            val bytes = TorrentBuilder().path(file).pieceSize(16384).apply {
                if (pure) flags(TorrentBuilder.V2_ONLY)
            }.generate().entry().bencode()
            val id = io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.inspectV2(bytes).identity
            val row = (engine.addStoppedChecked(bytes, temp.newFolder(), id) as LocalAddResult.AddedStopped).status
            val owner = LocalFolderOwner(id, row.nativeReviewToken, row.savePath)
            assertEquals(null, port.verifiedDiscovery(owner.copy(token = "old")))
            assertEquals(null, port.verifiedDiscovery(owner.copy(place = "/changed")))
            val before = requireNotNull(port.verifiedDiscovery(owner))
            assertTrue(!before.engineDht && before.pexAllowed)
            assertEquals(LocalDiscoveryOutcome.APPLIED,
                port.setDiscovery(row.infoHash, before.dhtAllowed, false, before.lsdAllowed, before))
            val blocked = requireNotNull(port.verifiedDiscovery(owner))
            assertEquals(before.copy(pexAllowed = false), blocked)
            assertEquals(LocalDiscoveryOutcome.UNCONFIRMED,
                port.setDiscovery(row.infoHash, before.dhtAllowed, true, before.lsdAllowed, before))
            assertEquals(blocked, port.verifiedDiscovery(owner))
            assertTrue(requireNotNull(engine.exactStatus(id)).stopped)
        }
    }

    @Test fun diskReviewRejectsAChangedRegistrationAndLayout() {
        val engine = engine(temp.newFolder("state"))
        val dir = temp.newFolder("source")
        val bytes = ByteArray(65536).also { Random(55).nextBytes(it) }
        val file = File(dir, "seed.bin").apply { writeBytes(bytes) }
        val torrent = TorrentBuilder().path(file).pieceSize(16384).flags(TorrentBuilder.V2_ONLY)
            .generate().entry().bencode()
        val id = io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.inspectV2(torrent).identity
        val added = (engine.addStoppedChecked(torrent, dir, id) as LocalAddResult.AddedStopped).status
        assertEquals(LocalCommandOutcome.VERIFIED, engine.recheckRegistration(added).outcome)
        val row = requireNotNull(engine.exactStatus(id))
        val expected = UnifiedTransferObservations.fromLocal(EnvironmentSnapshots.LOCAL, row)
        val files = requireNotNull(engine.reviewV2Files(expected)).files
        assertEquals(List(4) { true }, engine.swarmSearchPieces(id, row.nativeReviewToken, row.savePath))
        val digest = requireNotNull(id.v2)
        val alias = id.copy(v2 = digest.dropLast(1) + if (digest.endsWith("0")) "1" else "0")
        assertEquals(null, engine.swarmSearchPieces(alias, row.nativeReviewToken, row.savePath))
        assertEquals(4, engine.readVerifiedPieceMap(row.infoHash, row.nativeReviewToken, row.savePath, id)?.verifiedPieces)
        assertEquals(null, engine.readVerifiedPieceMap(row.infoHash, row.nativeReviewToken, row.savePath, alias))
        assertEquals(null, engine.readVerifiedPieceMap(row.infoHash, row.nativeReviewToken, row.savePath))
        val present = requireNotNull(engine.checkV2Disk(expected, files) { true })
        assertEquals(1, present.count(LocalFileDiskCheck.Status.PRESENT))
        assertEquals(null, engine.checkV2Disk(expected.copy(localRegistration = "stale"), files) { true })
        assertEquals(null, engine.checkV2Disk(expected, listOf(files.single().copy(path = "other"))) { true })
        var samples = 0
        assertEquals(null, engine.checkV2Disk(expected, files) { ++samples == 1 })
        assertArrayEquals(bytes, file.readBytes())
        assertTrue(requireNotNull(engine.exactStatus(id)).stopped)
    }
}
