package io.github.gamesbyian.chunks.engine

import io.github.gamesbyian.chunks.EngineLocalDetailsPort
import io.github.gamesbyian.chunks.reviewSuperSeed
import io.github.gamesbyian.chunks.reviewUploadOnly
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
class LocalV2SuperSeedTest {
    @get:Rule val temp = TemporaryFolder()
    private val engines = ArrayList<LocalTorrentEngine>()

    @Before fun native() = DesktopLibtorrent.ensureLoaded()
    @After fun stop() { engines.forEach { runCatching { it.close() } } }

    private fun engine(state: File? = null) = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0",
        allowMultipleConnectionsPerIp = true, stateDirectory = state)).also { it.start(); engines += it }

    @Test fun stoppedV2UploadChoiceSurvivesRestartAndClearingKeepsTheEngineHold() {
        val state = temp.newFolder("state")
        val dir = temp.newFolder("payload")
        val file = temp.newFile("partial.bin").apply { writeBytes(ByteArray(65536)) }
        val torrent = TorrentBuilder().path(file).pieceSize(16384).flags(TorrentBuilder.V2_ONLY)
            .generate().entry().bencode()
        val id = io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.inspectV2(torrent).identity
        val hash = requireNotNull(id.v2)
        val first = engine(state)
        val port = EngineLocalDetailsPort(first)
        val added = (first.addStoppedChecked(torrent, dir, id) as LocalAddResult.AddedStopped).status
        val owner = UnifiedTransferObservations.fromLocal(EnvironmentSnapshots.LOCAL, added)
        val before = requireNotNull(port.reviewUploadOnly(hash, owner))
        assertEquals(false, before.chosen)
        assertEquals(null, port.reviewUploadOnly(hash, owner.copy(reportedSaveFolder = "/foreign")))
        assertEquals(LocalUploadOnlyOutcome.APPLIED, port.setReviewedUploadOnly(before.registration, true))
        assertEquals(true, port.reviewUploadOnly(hash, owner)?.chosen)
        first.close()
        engines.remove(first)
        val next = engine(state)
        val reopened = EngineLocalDetailsPort(next)
        val restored = requireNotNull(next.exactStatus(id))
        val current = UnifiedTransferObservations.fromLocal(EnvironmentSnapshots.LOCAL, restored)
        assertEquals(null, reopened.reviewUploadOnly(hash, owner))
        assertEquals(LocalUploadOnlyOutcome.NOT_SAVED, reopened.setReviewedUploadOnly(before.registration, false))
        val held = requireNotNull(reopened.reviewUploadOnly(hash, current))
        assertTrue(held.chosen && held.flag)
        assertEquals(LocalUploadOnlyOutcome.OFF_HELD, reopened.setReviewedUploadOnly(held.registration, false))
        val after = requireNotNull(reopened.reviewUploadOnly(hash, current))
        assertTrue(!after.chosen && after.flag && after.registration.stopped)
        assertEquals(0L, after.registration.payloadDownloadedBytes)
    }

    @Test fun pureV2UsesTheReviewedSeedAndRejectsReplacedOwners() {
        val engine = engine(temp.newFolder("state"))
        val port = EngineLocalDetailsPort(engine)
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
        val hash = requireNotNull(id.v2)
        assertEquals(null, port.reviewSuperSeed(hash, expected.copy(localRegistration = "stale")))
        assertEquals(null, port.reviewSuperSeed(hash, expected.copy(reportedSaveFolder = "/wrong")))
        val view = requireNotNull(port.reviewSuperSeed(hash, expected))
        assertTrue(view.verifiedSeed)
        val reviewed = requireNotNull(view.reviewed)
        val other = id.copy(v2 = hash.take(40) + if (hash.endsWith("0".repeat(24))) "1".repeat(24) else "0".repeat(24))
        for (wrong in listOf(reviewed.copy(nativeReviewToken = "stale"), reviewed.copy(verifiedV2Identity = other))) {
            assertEquals(LocalSuperSeedingOutcome.UNCONFIRMED, port.setSuperSeeding(wrong, true))
            assertEquals(false, engine.superSeeding(row.infoHash))
        }
        assertEquals(LocalSuperSeedingOutcome.APPLIED, port.setSuperSeeding(reviewed, true))
        assertEquals(true, port.reviewSuperSeed(hash, expected)?.on)
        assertEquals(LocalSuperSeedingOutcome.APPLIED, port.setSuperSeeding(reviewed, false))
        assertEquals(false, port.reviewSuperSeed(hash, expected)?.on)
        assertTrue(requireNotNull(engine.exactStatus(id)).stopped)
        assertArrayEquals(bytes, file.readBytes())
    }
}
