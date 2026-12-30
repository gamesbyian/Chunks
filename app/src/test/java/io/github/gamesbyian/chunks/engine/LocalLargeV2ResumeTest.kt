package io.github.gamesbyian.chunks.engine

import java.io.File
import java.net.InetSocketAddress
import java.util.Random
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.libtorrent4j.AddTorrentParams
import org.libtorrent4j.SessionManager
import org.libtorrent4j.SessionParams
import org.libtorrent4j.SettingsPack
import org.libtorrent4j.TcpEndpoint
import org.libtorrent4j.TorrentBuilder
import org.libtorrent4j.TorrentFlags
import org.libtorrent4j.TorrentHandle
import org.libtorrent4j.TorrentInfo
import org.libtorrent4j.Vectors
import org.libtorrent4j.swig.error_code
import org.libtorrent4j.swig.libtorrent
import org.libtorrent4j.swig.torrent_flags_t
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

/**
 * Dependency assurance #2662 / libtorrent#8012: libtorrent keeps every verified 16 KiB block hash of
 * a v2 or hybrid torrent in its resume data (about 2 KiB per MiB), so a fully verified job of about
 * 8 GiB exceeds the 16 MiB resume snapshot limit and silently stopped being saved. The limit is
 * lowered here so small real payloads cross it; the native behaviour is the same at any size.
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35], shadows = [ResumeHostOsShadow::class])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class LocalLargeV2ResumeTest {
    @get:Rule val temp = TemporaryFolder()
    private val engines = NativeEngineFixtures()

    @Before fun native() = DesktopLibtorrent.ensureLoaded()
    @After fun close() = engines.close()

    private val limit = 12_000

    private fun waitFor(timeoutMs: Long, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition()) {
            if (System.currentTimeMillis() > deadline) fail("Timed out waiting")
            Thread.sleep(100)
        }
    }

    private fun engine(state: File? = null, snapshotLimit: Int = limit) = engines.start(LocalEngineConfig(
        listenInterfaces = "127.0.0.1:0", allowMultipleConnectionsPerIp = true, stateDirectory = state,
        resumeSnapshotLimitBytes = snapshotLimit
    ))

    @Test fun metadataOnlyBtmhCanBindFromInfoExactlyWhenNoPieceLayerIsMissing() {
        for (size in listOf(12_345, 65_537)) for (hybrid in listOf(false, true)) {
            val source = temp.newFolder()
            val file = File(source, "data.bin").apply { writeBytes(ByteArray(size) { (it % 251).toByte() }) }
            val bytes = TorrentBuilder().path(file).pieceSize(16_384).apply {
                if (!hybrid) flags(TorrentBuilder.V2_ONLY)
            }.generate().entry().bencode()
            val original = io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.inspectV2(bytes).identity
            val seed = engine()
            val key = added(seed.addStopped(bytes, source))
            seed.resume(key)
            waitFor(20_000) { seed.status(key)?.state == LocalTransferState.SEEDING }
            val manager = SessionManager(false)
            manager.start(SessionParams(SettingsPack().listenInterfaces("127.0.0.1:0").also {
                it.setEnableDht(false)
                it.setEnableLsd(false)
            }))
            try {
                val params = AddTorrentParams.parseMagnetUri("magnet:?xt=urn:btmh:1220${original.v2}")
                params.setSavePath(temp.newFolder().absolutePath)
                params.setFlags(torrent_flags_t().or_(TorrentFlags.UPLOAD_MODE))
                val error = error_code()
                val raw = manager.swig().add_torrent(params.swig(), error)
                assertEquals(0, error.value())
                raw.connect_peer(TcpEndpoint("127.0.0.1", seed.listenPort()).swig())
                val handle = TorrentHandle(raw)
                waitFor(20_000) { handle.status(TorrentHandle.QUERY_NAME).hasMetadata() }
                handle.pause()
                val info = requireNotNull(handle.torrentFile())
                assertEquals(original, LocalResumeIdentity.read(info))
                val bytesFromInfo = LocalResumeIdentity.verifiedInfoSection(info)
                if (size > 16_384) assertEquals(null, bytesFromInfo)
                else assertEquals(original, LocalResumeIdentity.verifyV2Definition(requireNotNull(bytesFromInfo), info)?.identity)
                assertEquals(0L, handle.status(TorrentHandle.QUERY_NAME).totalPayloadDownload())
            } finally {
                manager.stop()
                engines.retire(seed)
            }
        }
    }

    private class Fixture(val parent: File, val torrent: ByteArray, val a: ByteArray, val b: ByteArray)

    private fun fixture(v2Only: Boolean): Fixture {
        val parent = temp.newFolder()
        val root = File(parent, "Large v2 resume fixture").apply { mkdirs() }
        val a = ByteArray(10 shl 20).also { Random(81).nextBytes(it) }
        val b = ByteArray((14 shl 20) - 5_000).also { Random(82).nextBytes(it) }
        File(root, "a.bin").writeBytes(a)
        File(root, "b.bin").writeBytes(b)
        val torrent = TorrentBuilder().path(root).pieceSize(1 shl 20)
            .let { if (v2Only) it.flags(TorrentBuilder.V2_ONLY) else it }.generate().entry().bencode()
        return Fixture(parent, torrent, a, b)
    }

    private fun added(result: LocalAddResult): String {
        assertTrue(result.toString(), result is LocalAddResult.AddedStopped)
        return (result as LocalAddResult.AddedStopped).status.infoHash
    }

    private fun storedResume(state: File, key: String): ByteArray =
        LocalResumeStore.open(state, LocalResumeDirectoryInventory.prepare(state)).use { requireNotNull(it.current(key)) }

    /** Stored leaf hashes per file index, in the native resume record. */
    private fun storedLeafHashes(resume: ByteArray): List<Int> {
        val trees = AddTorrentParams(libtorrent.read_resume_data_ex(Vectors.bytes2byte_vector(resume), error_code()))
            .swig().get_merkle_trees()
        return (0 until trees.size).map { trees.get(it).size }
    }

    @Test fun anOversizedVerifiedSeedIsSavedWithoutLeafHashesRestoresWithoutRecheckAndServesAV2MagnetPeer() {
        for (v2Only in listOf(true, false)) {
            val fixture = fixture(v2Only)
            val state = temp.newFolder()
            val first = engine(state)
            val key = added(first.addStopped(fixture.torrent, fixture.parent))
            assertEquals(LocalCommandOutcome.VERIFIED, first.resume(key).outcome)
            waitFor(60_000) { first.status(key)?.progressPpm == 1_000_000 }
            assertTrue(first.saveResumeData() >= 1)
            assertTrue("v2Only=$v2Only", first.trimmedResumeSaveCount >= 1)
            assertEquals(0, first.oversizedResumeRefusalCount)
            engines.retire(first)
            val saved = storedResume(state, key)
            assertTrue("Saved within the limit: ${saved.size}", saved.size <= limit)
            assertEquals("Leaf hashes of complete files were dropped", 0, storedLeafHashes(saved).sum())

            val restarted = engine(state)
            assertTrue(restarted.restoreProblems.toString(), restarted.restoreProblems.isEmpty())
            val restored = requireNotNull(restarted.status(key))
            assertEquals("Restored as verified without a recheck", 1_000_000, restored.progressPpm)
            assertEquals(LocalCommandOutcome.VERIFIED, restarted.resume(key).outcome)
            waitFor(10_000) { restarted.status(key)?.state == LocalTransferState.SEEDING }

            // A pure v2 magnet peer has no piece layers of its own: the restored seed must serve them.
            val v2 = TorrentInfo(fixture.torrent).swig().info_hashes().getV2().to_hex()
            val manager = SessionManager(false)
            manager.start(SessionParams(SettingsPack().listenInterfaces("127.0.0.1:0").also {
                it.setEnableDht(false); it.setEnableLsd(false)
            }))
            try {
                val destination = temp.newFolder()
                val params = AddTorrentParams.parseMagnetUri("magnet:?xt=urn:btmh:1220$v2")
                params.setSavePath(destination.absolutePath)
                params.setFlags(torrent_flags_t())
                val error = error_code()
                val handle = manager.swig().add_torrent(params.swig(), error)
                assertEquals(0, error.value())
                handle.connect_peer(TcpEndpoint("127.0.0.1", restarted.listenPort()).swig())
                waitFor(90_000) { handle.status().getIs_seeding() }
                assertArrayEquals(fixture.a, File(destination, "Large v2 resume fixture/a.bin").readBytes())
                assertArrayEquals(fixture.b, File(destination, "Large v2 resume fixture/b.bin").readBytes())
            } finally {
                manager.stop()
            }
            assertEquals(null, restarted.status(key)?.error)
            engines.retire(restarted)
        }
    }

    @Test fun aPartialDownloadTrimmedMidwayFinishesWithExactBytesAfterRestart() {
        for (v2Only in listOf(true, false)) partialDownloadTrimmedMidway(v2Only)
    }

    private fun partialDownloadTrimmedMidway(v2Only: Boolean) {
        val fixture = fixture(v2Only)
        val seeder = engine(snapshotLimit = LocalResumeDatabase.MAX_PAYLOAD_BYTES)
        val seed = added(seeder.addStopped(fixture.torrent, fixture.parent))
        assertEquals(LocalCommandOutcome.VERIFIED, seeder.resume(seed).outcome)
        waitFor(60_000) { seeder.status(seed)?.state == LocalTransferState.SEEDING }
        val peer = listOf(InetSocketAddress("127.0.0.1", seeder.listenPort()))

        val state = temp.newFolder()
        val destination = temp.newFolder()
        val leecher = engine(state)
        val identity = io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.inspectV2(fixture.torrent).identity
        val key = added(leecher.addStoppedChecked(fixture.torrent, destination, identity, peer))
        // Only a.bin first: a partially verified job with leaf hashes for one file.
        assertEquals(LocalCommandOutcome.VERIFIED, leecher.setFileWanted(key, leecher.reviewFile(key, 1), false))
        assertEquals(LocalCommandOutcome.VERIFIED, leecher.resume(key).outcome)
        waitFor(90_000) { leecher.files(key)?.firstOrNull()?.let { it.doneBytes == it.sizeBytes } == true }
        assertTrue(leecher.saveResumeData() >= 1)
        assertTrue(leecher.trimmedResumeSaveCount >= 1)
        engines.retire(leecher)
        val leaves = storedLeafHashes(storedResume(state, key))
        assertEquals("The complete file's hashes were dropped", 0, leaves.first())

        val restarted = engine(state)
        assertTrue(restarted.restoreProblems.toString(), restarted.restoreProblems.isEmpty())
        assertEquals(LocalCommandOutcome.VERIFIED, restarted.setFileWanted(key, restarted.reviewFile(key, 1), true))
        assertEquals(LocalCommandOutcome.VERIFIED, restarted.resume(key).outcome)
        restarted.connectPeer(key, peer.single())
        waitFor(90_000) { restarted.status(key)?.progressPpm == 1_000_000 }
        assertArrayEquals(fixture.a, File(destination, "Large v2 resume fixture/a.bin").readBytes())
        assertArrayEquals(fixture.b, File(destination, "Large v2 resume fixture/b.bin").readBytes())
        assertEquals(null, restarted.status(key)?.error)
    }

    @Test fun aSnapshotWithinTheLimitIsSavedUnchangedWithItsLeafHashes() {
        val fixture = fixture(v2Only = false)
        val state = temp.newFolder()
        val instance = engine(state, snapshotLimit = LocalResumeDatabase.MAX_PAYLOAD_BYTES)
        val key = added(instance.addStopped(fixture.torrent, fixture.parent))
        assertEquals(LocalCommandOutcome.VERIFIED, instance.resume(key).outcome)
        waitFor(60_000) { instance.status(key)?.progressPpm == 1_000_000 }
        assertTrue(instance.saveResumeData() >= 1)
        assertEquals(0, instance.trimmedResumeSaveCount)
        engines.retire(instance)
        assertTrue("Within the limit nothing is dropped", storedLeafHashes(storedResume(state, key)).sum() >= 640 + 896)
    }
}
