package io.github.gamesbyian.chunks.engine

import java.io.File
import java.net.InetSocketAddress
import java.util.Random
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.libtorrent4j.TorrentBuilder

/**
 * A magnet Add that is still fetching metadata survives an engine restart. libtorrent has nothing
 * restorable before metadata, so the engine keeps its own record ([LocalPendingMagnets]); without it
 * the job silently vanished. The restored magnet comes back stopped like every restored job, keeps its
 * save folder and BEP 53 selection, and a removed one never comes back.
 */
class LocalPendingMagnetRestartEngineTest {
    @get:Rule val temp = TemporaryFolder()
    private val engines = ArrayList<LocalTorrentEngine>()

    @Before fun native() = DesktopLibtorrent.ensureLoaded()
    @After fun stop() { engines.forEach { runCatching { it.close() } } }

    private fun engine(state: File? = null) = LocalTorrentEngine(LocalEngineConfig(
        listenInterfaces = "127.0.0.1:0", allowMultipleConnectionsPerIp = true, minReconnectSeconds = 1,
        stateDirectory = state
    )).also { it.start(); engines += it }

    private fun restart(engine: LocalTorrentEngine, state: File): LocalTorrentEngine {
        engine.close(); engines.remove(engine)
        return engine(state)
    }

    private fun waitFor(timeoutMs: Long = 60_000, what: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition()) {
            if (System.currentTimeMillis() > deadline) fail("Timed out waiting for $what\n" + safeDiagnostic(what))
            Thread.sleep(50)
        }
    }

    /**
     * One bounded CHUNKS_SAFE_DIAG line (tools/ci_failure_digest.py) with each engine's native state, so a
     * CI timeout says which wait failed and where the transfer stood. No paths, addresses or contents.
     */
    private fun safeDiagnostic(what: String): String {
        val engines = engines.joinToString(" ") { engine ->
            "[" + engine.list().joinToString(" ") { s ->
                "${s.state} stopped=${s.stopped} meta=${s.metadataKnown} wanted=${s.wantedBytes} done=${s.doneBytes} " +
                    "peers=${s.peers} err=${s.error != null} files=" +
                    (engine.files(s.infoHash)?.joinToString(",") { "${it.index}:${it.wanted}:${it.doneBytes}" } ?: "none")
            } + "]"
        }
        return ("CHUNKS_SAFE_DIAG wait=$what $engines").replace(Regex("[^A-Za-z0-9 _=.,:/\\[\\]-]"), "_").take(300)
    }

    private fun flushSelected(engine: LocalTorrentEngine, hash: String) {
        waitFor(what = "the selected files to verify") {
            engine.files(hash)?.filter { it.wanted }?.let { it.size == 2 && it.all { f -> f.doneBytes == f.sizeBytes } } == true
        }
        val status = requireNotNull(engine.status(hash))
        assertTrue("the verified selected files flush before readback", engine.flushVerifiedFilesForRead(
            hash, status.nativeReviewToken, status.savePath, requireNotNull(engine.files(hash)).filter { it.wanted }, 30_000L))
    }

    /**
     * The delivered file's bytes at its declared path. If it is not there, fail with one CHUNKS_SAFE_DIAG
     * line naming the engine-reported layout and what the destination holds (relative names only).
     */
    private fun readDelivered(engine: LocalTorrentEngine, hash: String, destination: File, name: String): ByteArray {
        val file = File(destination, "Set/$name")
        if (file.isFile) return file.readBytes()
        val reported = engine.files(hash)?.joinToString(",") { "${it.index}:${it.path}:${it.wanted}:${it.doneBytes}" }
        val held = destination.walkTopDown().filter { it != destination }
            .joinToString(",") { it.relativeTo(destination).path + (if (it.isFile) ":${it.length()}" else "/") }
        val savedAt = if (engine.status(hash)?.savePath == destination.absolutePath) "destination" else "elsewhere"
        fail("Delivered Set/$name is missing\n" + ("CHUNKS_SAFE_DIAG missing=Set/$name save=$savedAt engine=[$reported] disk=[$held]")
            .replace(Regex("[^A-Za-z0-9 _=.,:/\\[\\]-]"), "_").take(300))
        throw IllegalStateException()
    }

    private val names = listOf("a.bin", "b.bin", "c.bin")
    private lateinit var source: File

    private fun seeded(): Pair<LocalTorrentEngine, String> {
        source = File(temp.newFolder("seed"), "Set").apply { mkdirs() }
        for ((index, name) in names.withIndex())
            File(source, name).writeBytes(ByteArray(40_000).also { Random(index.toLong()).nextBytes(it) })
        val torrent = TorrentBuilder().path(source).pieceSize(16 * 1024).flags(TorrentBuilder.V1_ONLY)
            .generate().entry().bencode()
        val seeder = engine()
        val hash = (seeder.addStopped(torrent, source.parentFile) as LocalAddResult.AddedStopped).status.infoHash
        assertEquals(LocalCommandOutcome.VERIFIED, seeder.resume(hash).outcome)
        waitFor(what = "the seed") { seeder.status(hash)?.state == LocalTransferState.SEEDING }
        return seeder to hash
    }

    private fun records(state: File) = File(state, "pending-magnets").listFiles()?.map { it.name }.orEmpty()

    @Test fun aMagnetStillFetchingMetadataComesBackStoppedAndThenDeliversItsSelection() {
        val (seeder, hash) = seeded()
        val state = temp.newFolder("state")
        val destination = temp.newFolder("dest")
        var leecher = engine(state)
        // No peers: metadata cannot arrive before the restart.
        assertTrue(leecher.addMagnet("magnet:?xt=urn:btih:$hash&dn=Set&so=0,2", destination,
            autoStartAfterMetadata = true) is LocalAddResult.FetchingMetadata)
        assertEquals(listOf("$hash.magnet"), records(state))
        leecher = restart(leecher, state)

        val restored = requireNotNull(leecher.status(hash)) { "the fetching magnet was dropped by the restart" }
        assertTrue("restored jobs come back stopped", restored.stopped)
        assertFalse(restored.metadataKnown)
        assertEquals(destination.absolutePath, restored.savePath)
        assertTrue(leecher.restoreProblems.isEmpty())

        // Start on a stopped magnet means "start once metadata arrives", as for any stopped magnet.
        assertEquals(LocalCommandOutcome.VERIFIED, leecher.resume(hash).outcome)
        assertTrue(leecher.connectPeer(hash, InetSocketAddress("127.0.0.1", seeder.listenPort())))
        waitFor(what = "the selected files") {
            leecher.status(hash)?.let { it.metadataKnown && it.wantedBytes > 0 && it.doneBytes == it.wantedBytes } == true
        }
        assertEquals("the so= selection survived the restart",
            listOf(true, false, true), leecher.files(hash)!!.sortedBy { it.index }.map { it.wanted })
        // so= names torrent file indices; the builder's file order follows the directory listing, which
        // differs between file systems, so the expected names come from the torrent's own index order.
        val selected = leecher.files(hash)!!.filter { it.wanted }.map { it.path.substringAfter("Set/") }
        // As the app's own reads do, flush libtorrent's file writes for exactly the verified selected
        // files before reading them back; native writes are not guaranteed visible on disk before that.
        flushSelected(leecher, hash)
        for (name in selected)
            assertArrayEquals(File(source, name).readBytes(), readDelivered(leecher, hash, destination, name))

        // Once a snapshot with metadata is durable, the resume store owns the job.
        waitFor(what = "the pending record to retire") { records(state).isEmpty() }
        assertEquals(LocalCommandOutcome.VERIFIED, leecher.pause(hash).outcome)
        assertTrue(leecher.saveResumeDataFor(hash))
        leecher = restart(leecher, state)
        val again = requireNotNull(leecher.status(hash))
        assertTrue(again.metadataKnown)
        assertTrue(leecher.restoreProblems.isEmpty())
        assertTrue(records(state).isEmpty())
    }

    @Test fun aRemovedFetchingMagnetDoesNotComeBack() {
        val state = temp.newFolder("state")
        val hash = "cd".repeat(20)
        var engine = engine(state)
        assertTrue(engine.addMagnet("magnet:?xt=urn:btih:$hash", temp.newFolder("dest")) is LocalAddResult.FetchingMetadata)
        assertTrue(engine.removeKeepingData(hash))
        assertTrue(records(state).isEmpty())
        engine = restart(engine, state)
        assertNull(engine.status(hash))
        assertTrue(engine.restoreProblems.isEmpty())
    }

    @Test fun aRestoredMagnetWhoseFolderIsGoneIsReportedAndItsRecordKept() {
        val state = temp.newFolder("state")
        val hash = "ef".repeat(20)
        val destination = temp.newFolder("gone")
        var engine = engine(state)
        assertTrue(engine.addMagnet("magnet:?xt=urn:btih:$hash", destination) is LocalAddResult.FetchingMetadata)
        engine.close(); engines.remove(engine)
        assertTrue(destination.delete())
        engine = engine(state)
        assertNull(engine.status(hash))
        assertEquals(1, engine.restoreProblems.size)
        assertTrue(engine.restoreProblems.single(), engine.restoreProblems.single().contains(hash.take(12)))
        assertEquals("never deleted on a failed restore", listOf("$hash.magnet"), records(state))
    }

    @Test fun aMisfiledPendingRecordCannotRegisterAnotherJobOrBeOverwrittenByAnotherAdd() {
        val state = temp.newFolder("state")
        val pending = File(state, "pending-magnets")
        val place = temp.newFolder("place")
        val expected = "ab".repeat(20)
        val other = "cd".repeat(20)
        val store = LocalPendingMagnets(pending)
        assertTrue(store.record(other, "magnet:?xt=urn:btih:$other", place))
        val record = File(pending, "$expected.magnet")
        assertTrue(File(pending, "$other.magnet").renameTo(record))
        val original = record.readBytes()
        val engine = engine(state)
        assertEquals(1, engine.restoreProblems.size)
        assertTrue(engine.list().isEmpty())
        assertTrue(engine.addMagnet("magnet:?xt=urn:btih:$expected", place) is LocalAddResult.Refused)
        assertTrue(engine.list().isEmpty())
        assertArrayEquals(original, record.readBytes())
    }

    @Test fun pendingHybridRetirementRequiresEveryTopicAndTheOriginalPlace() {
        val store = LocalPendingMagnets(temp.newFolder("pending"))
        val place = temp.newFolder("place")
        val identity = io.github.gamesbyian.chunks.model.TorrentIdentity("ab".repeat(20), "cd".repeat(32))
        val key = requireNotNull(identity.v1)
        val magnet = "magnet:?xt=urn:btih:$key&xt=urn:btmh:1220${identity.v2}"
        assertTrue(store.record(key, magnet, place))
        assertFalse(store.clearMatching(key, identity.copy(v2 = null), place))
        assertFalse(store.clearMatching(key, identity.copy(v2 = "cd".repeat(31) + "ef"), place))
        assertFalse(store.clearMatching(key, identity, temp.newFolder("elsewhere")))
        assertEquals(magnet, store.all().single().second?.magnet)
        assertTrue(store.clearMatching(key, identity, place))
        assertTrue(store.all().isEmpty())
    }

    @Test fun anUnreadableRecordIsReportedNotDeleted() {
        val state = temp.newFolder("state")
        val hash = "12".repeat(20)
        File(state, "pending-magnets").mkdirs()
        File(state, "pending-magnets/$hash.magnet").writeText("not a record")
        val engine = engine(state)
        assertNull(engine.status(hash))
        assertEquals(1, engine.restoreProblems.size)
        assertEquals(listOf("$hash.magnet"), records(state))
    }

    @Test fun withoutEngineStateNothingIsRecorded() {
        val engine = engine()
        val hash = "34".repeat(20)
        assertTrue(engine.addMagnet("magnet:?xt=urn:btih:$hash", temp.newFolder("dest")) is LocalAddResult.FetchingMetadata)
        assertNull(LocalPendingMagnets(null).all().firstOrNull())
    }
}
