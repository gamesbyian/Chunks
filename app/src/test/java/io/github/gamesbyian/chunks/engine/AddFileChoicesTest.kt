package io.github.gamesbyian.chunks.engine

import io.github.gamesbyian.chunks.AddFileChoices
import io.github.gamesbyian.chunks.DeclaredAddFile
import io.github.gamesbyian.chunks.model.LocalAddStoragePlanner
import io.github.gamesbyian.chunks.model.LocalFolderInventory
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import java.io.File
import java.net.InetSocketAddress
import java.util.Random
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.libtorrent4j.TorrentBuilder
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

/**
 * Universal Add "Files to download": libtorrent's own declared files, matched to the
 * registered job by native index and path, and applied while stopped. Real libtorrent,
 * loopback seeder: a file skipped at Add is never downloaded; the chosen one is exact.
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35], shadows = [ResumeHostOsShadow::class])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class AddFileChoicesTest {
    @get:Rule val temp = TemporaryFolder()
    private val engines = ArrayList<LocalTorrentEngine>()
    private val piece = 64 * 1024

    @Before fun native() = DesktopLibtorrent.ensureLoaded()
    @After fun stop() { engines.forEach { it.close() } }

    private fun engine(state: File? = null) = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0",
        stateDirectory = state, allowMultipleConnectionsPerIp = true)).also { it.start(); engines += it }

    private fun waitFor(condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 60_000
        while (!condition()) {
            if (System.currentTimeMillis() > deadline) fail("Timed out waiting for engine state")
            Thread.sleep(100)
        }
    }

    /** Two piece-aligned files, so skipping one shares no piece with the other. */
    private fun fixture(): Triple<File, ByteArray, Map<String, ByteArray>> {
        val root = File(temp.newFolder("seed"), "Pack").apply { mkdirs() }
        val files = linkedMapOf(
            "a.bin" to ByteArray(10 * piece).also { Random(1).nextBytes(it) },
            "b.bin" to ByteArray(10 * piece).also { Random(2).nextBytes(it) })
        for ((name, bytes) in files) File(root, name).writeBytes(bytes)
        return Triple(root, TorrentBuilder().path(root).pieceSize(piece).generate().entry().bencode(), files)
    }

    @Test fun declaredFilesComeFromLibtorrentsOwnView() {
        val (_, torrent, files) = fixture()
        val declared = requireNotNull(AddFileChoices.declared(torrent))
        assertEquals(listOf("Pack/a.bin", "Pack/b.bin"), declared.map { it.path })
        assertEquals(files.values.map { it.size.toLong() }, declared.map { it.sizeBytes })
        assertNull(AddFileChoices.declared("not bencode".toByteArray()))
    }

    @Test fun skippedPayloadCountsBothEdgesOnceAndExcludesPadding() {
        val dir = temp.newFolder("edges")
        for (name in listOf("a", "b", "c")) File(dir, name).writeBytes(ByteArray(3000))
        fun layout(v2: Boolean): List<DeclaredAddFile> {
            val bytes = TorrentBuilder().path(dir).pieceSize(16384)
                .flags(if (v2) TorrentBuilder.V2_ONLY else TorrentBuilder.V1_ONLY).generate().entry().bencode()
            return requireNotNull(AddFileChoices.declared(bytes))
        }
        val packed = layout(false)
        assertEquals(mapOf(packed[1].index to 3000L), AddFileChoices.sharedBytes(packed, setOf(packed[1].index)))
        val aligned = layout(true)
        assertTrue(AddFileChoices.sharedBytes(aligned, setOf(aligned[1].index)).isEmpty())
        val edges = listOf(DeclaredAddFile(0, "a", 5, 0, 16), DeclaredAddFile(1, "b", 45, 5, 16),
            DeclaredAddFile(2, "c", 1, 50, 16))
        assertEquals(mapOf(1 to 13L), AddFileChoices.sharedBytes(edges, setOf(1)))
        assertEquals(9000L, AddFileChoices.selection(packed, setOf(packed[1].index))?.bytes)
        assertEquals(6000L, AddFileChoices.selection(aligned, setOf(aligned[1].index))?.bytes)
        val selected = requireNotNull(AddFileChoices.selection(edges, setOf(1)))
        assertEquals(19L, selected.bytes)
        val space = LocalAddStoragePlanner.assess(51, LocalFolderInventory(20, 2, true), 38, 18)
        assertEquals(1L, selected.volumeShortfall(space))
        assertEquals(true, selected.aboveCap(space))
        assertEquals(false, selected.aboveCap(space.copy(folderCapBytes = 39)))
        assertEquals(true, selected.aboveCap(space.copy(existingLogicalBytes = Long.MAX_VALUE)))
        assertNull(selected.aboveCap(space.copy(existingLogicalBytes = null)))
        assertNull(selected.volumeShortfall(space.copy(availableVolumeBytes = null)))
        assertNull(AddFileChoices.selection(edges, setOf(4)))
        assertNull(AddFileChoices.selection(edges + edges.last(), setOf(1)))
        assertNull(AddFileChoices.selection(edges.map { it.copy(offset = null) }, setOf(1)))
        assertTrue(AddFileChoices.sharedBytes(edges, setOf(0, 1, 2)).isEmpty())
        assertTrue(AddFileChoices.sharedBytes(edges + edges.last(), setOf(1)).isEmpty())
    }

    @Test fun reviewedSkipsRequireTheSameIndexAndPath() {
        val job = listOf(LocalTransferFile(0, "Pack/a.bin", 1, 0, true), LocalTransferFile(1, "Pack/b.bin", 1, 0, true))
        assertEquals(listOf(job[1]), AddFileChoices.reviewedSkips(job, mapOf(1 to "Pack/b.bin")))
        assertNull("a different path at that index is not what was reviewed",
            AddFileChoices.reviewedSkips(job, mapOf(1 to "Pack/other.bin")))
        assertNull(AddFileChoices.reviewedSkips(job, mapOf(5 to "Pack/b.bin")))
        assertEquals(emptyList<LocalTransferFile>(), AddFileChoices.reviewedSkips(job, emptyMap()))
        assertTrue(AddFileChoices.outcomeNote(LocalFileBatchOutcome.UNCERTAIN, 1, startRequested = true)!!.contains("not started"))
        assertTrue(!AddFileChoices.outcomeNote(LocalFileBatchOutcome.UNCERTAIN, 1, startRequested = false)!!.contains("not started"))
        assertNull(AddFileChoices.outcomeNote(null, 0, startRequested = true))
    }

    @Test fun aFileSkippedAtAddIsNeverDownloadedWhileTheChosenOneIsExact() {
        val (root, torrent, files) = fixture()
        val seeder = engine()
        val seed = (seeder.addStopped(torrent, root.parentFile) as LocalAddResult.AddedStopped).status
        assertEquals(LocalCommandOutcome.VERIFIED, seeder.resume(seed.infoHash).outcome)
        waitFor { seeder.status(seed.infoHash)?.state == LocalTransferState.SEEDING }

        val destination = temp.newFolder("dest")
        val leecher = engine(temp.newFolder("state"))
        val identity = TorrentMetainfoReader.inspectV2(torrent).identity
        val job = (leecher.addStoppedChecked(torrent, destination, identity,
            listOf(InetSocketAddress("127.0.0.1", seeder.listenPort()))) as LocalAddResult.AddedStopped).status
        assertEquals(identity, job.verifiedV2Identity)
        val declared = requireNotNull(AddFileChoices.declared(torrent))
        val skips = declared.filter { it.path.endsWith("b.bin") }.associate { it.index to it.path }
        val reviewed = requireNotNull(AddFileChoices.reviewedSkips(requireNotNull(leecher.files(job.infoHash)), skips))
        assertEquals(LocalFileBatchOutcome.VERIFIED, leecher.setFilesWantedBatch(job.infoHash, reviewed, false))

        assertEquals(LocalCommandOutcome.VERIFIED, leecher.resume(job.infoHash).outcome)
        waitFor { leecher.files(job.infoHash)?.firstOrNull { it.path.endsWith("a.bin") }?.let { it.doneBytes == it.sizeBytes } == true }
        assertTrue(leecher.flushCompletedForLibraryRead(job.infoHash, timeoutMs = 30_000L))
        assertArrayEquals(files.getValue("a.bin"), File(destination, "Pack/a.bin").readBytes())
        Thread.sleep(1_500)
        val skipped = File(destination, "Pack/b.bin")
        assertTrue("the skipped file was not written: ${skipped.length()}", !skipped.exists() || skipped.length() == 0L)
        val verified = requireNotNull(leecher.readVerifiedInfohashes(job.infoHash))
        val selective = requireNotNull(io.github.gamesbyian.chunks.LocalWantedMagnet.read(leecher, verified))
        assertEquals("magnet:?xt=urn:btih:${identity.v1}&xt=urn:btmh:1220${identity.v2}&so=0", selective.link)
        val b = requireNotNull(leecher.files(job.infoHash)).first { it.path.endsWith("b.bin") }
        assertEquals("no skipped bytes verified", 0L, b.doneBytes)
        assertTrue("nothing beyond the chosen file was downloaded: ${leecher.status(job.infoHash)}",
            requireNotNull(leecher.status(job.infoHash)).payloadDownloadedBytes <= files.getValue("a.bin").size + piece)
    }
}
