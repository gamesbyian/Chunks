package io.github.gamesbyian.chunks.engine

import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import java.io.File
import java.nio.file.Files
import kotlin.random.Random
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * F03.20 with real libtorrent: a cross-seed whose episode is a hard link of another job's episode. The delete
 * review names the other transfer and counts only the unshared file as freed; real delete-data then removes this
 * job's names only, and the other transfer still holds every byte and is still registered.
 */
class LocalPayloadLinksEngineTest {
    @get:Rule val temp = TemporaryFolder()
    private val engines = ArrayList<LocalTorrentEngine>()

    @Before fun native() = DesktopLibtorrent.ensureLoaded()
    @After fun stop() { engines.forEach { runCatching { it.close() } } }

    private fun engine(stat: LocalLinkStat = NioLinkStat) = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0",
        linkStat = stat)).also { it.start(); engines += it }

    private fun torrent(name: String, files: Map<String, ByteArray>) = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request(name,
        files.map { (n, b) -> TorrentMetainfoBuilder.Entry(n.split('/'), b.size.toLong()) { b.inputStream() } }, pieceLength = 16 * 1024)).torrent

    @Test fun aHardLinkedCrossSeedIsNamedAndSurvivesTheOtherJobsDelete() {
        val episode = Random(7).nextBytes(200_003)
        val notes = Random(8).nextBytes(9_001)
        val first = temp.newFolder("first")
        File(first, "Show/ep.mkv").apply { parentFile!!.mkdirs() }.writeBytes(episode)
        File(first, "Show/notes.nfo").writeBytes(notes)
        val second = temp.newFolder("second")
        File(second, "Show.Other").mkdirs()
        Files.createLink(File(second, "Show.Other/ep.mkv").toPath(), File(first, "Show/ep.mkv").toPath())

        val device = engine()
        val a = (device.addStopped(torrent("Show", linkedMapOf("ep.mkv" to episode, "notes.nfo" to notes)), first)
            as LocalAddResult.AddedStopped).status
        val b = (device.addStopped(torrent("Show.Other", linkedMapOf("ep.mkv" to episode)), second)
            as LocalAddResult.AddedStopped).status

        val review = device.deleteDataLinks(a.infoHash) as LocalPayloadLinks.Review.Known
        assertEquals(2, review.present)
        assertEquals(1, review.linkedElsewhere)
        assertEquals(listOf("Show/ep.mkv"), review.linkedExamples)
        assertEquals(listOf("Show.Other"), review.sharedWith)
        assertEquals("only the unshared file is freed", notes.size.toLong(), review.freedBytes)
        assertEquals(episode.size.toLong(), review.keptBytes)

        val current = requireNotNull(device.status(a.infoHash))
        val receipt = device.removeWithDataIfMatching(current.infoHash, current.name, current.savePath, current.nativeReviewToken)
        assertEquals(LocalDeleteDataDispatch.REQUESTED, receipt.dispatch)
        val deadline = System.nanoTime() + 30_000_000_000L
        var readback = receipt.payloadReadback()
        while (readback == LocalDeleteDataReadback.UNAVAILABLE && System.nanoTime() < deadline) {
            Thread.sleep(100); readback = receipt.payloadReadback()
        }
        assertEquals(LocalDeleteDataReadback.ABSENT, readback)
        assertFalse(File(first, "Show/ep.mkv").exists())
        assertArrayEquals("the other name keeps every byte", episode, File(second, "Show.Other/ep.mkv").readBytes())
        assertNotNull("the cross-seed is still registered", device.status(b.infoHash))

        val after = device.deleteDataLinks(b.infoHash) as LocalPayloadLinks.Review.Known
        assertEquals("now the last name: deleting it would free the bytes", 0, after.linkedElsewhere)
        assertEquals(episode.size.toLong(), after.freedBytes)
        println("CHUNKS_LOCAL_PAYLOAD_LINKS: linked=${review.linkedElsewhere} shared_with=${review.sharedWith.size} " +
            "freed=${review.freedBytes} kept=${review.keptBytes} survivor_bytes_intact=true survivor_registered=true")
    }

    @Test fun linksThatCannotBeReadAreUnknownNotUnshared() {
        val folder = temp.newFolder("plain")
        val bytes = Random(9).nextBytes(40_000)
        File(folder, "One/a.bin").apply { parentFile!!.mkdirs() }.writeBytes(bytes)
        val device = engine { throw java.io.IOException("no lstat here") }
        val added = (device.addStopped(torrent("One", linkedMapOf("a.bin" to bytes)), folder) as LocalAddResult.AddedStopped).status
        val review = device.deleteDataLinks(added.infoHash)
        assertTrue(review.toString(), review is LocalPayloadLinks.Review.Unknown)
        assertTrue(LocalPayloadLinks.describe(review!!) { "$it B" }.contains("unknown"))
    }
}
