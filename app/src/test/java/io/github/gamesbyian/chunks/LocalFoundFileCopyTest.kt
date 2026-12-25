package io.github.gamesbyian.chunks

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.engine.DesktopLibtorrent
import io.github.gamesbyian.chunks.engine.LocalAddResult
import io.github.gamesbyian.chunks.engine.LocalCommandOutcome
import io.github.gamesbyian.chunks.engine.LocalEngineConfig
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalTransferState
import io.github.gamesbyian.chunks.engine.ResumeHostOsShadow
import io.github.gamesbyian.chunks.storage.WritableTreeProvider
import java.io.File
import kotlin.random.Random
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.libtorrent4j.TorrentBuilder
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

/** O100: the files of one transfer, scattered over other folders, are copied in, verified by the real engine and used. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35], shadows = [ResumeHostOsShadow::class])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class LocalFoundFileCopyTest {
    @get:Rule val temp = TemporaryFolder()
    private val resolver get() = ApplicationProvider.getApplicationContext<Context>().contentResolver
    // Odd sizes: the two files share a v1 piece, so each needs the other to be proven.
    private val first = Random(1).nextBytes(100_123)
    private val second = Random(2).nextBytes(70_007)

    private fun scattered(test: (LocalTorrentEngine, String, File, List<Uri>) -> Unit) {
        DesktopLibtorrent.ensureLoaded()
        val place = temp.newFolder("place").canonicalFile
        val show = File(place, "Show").apply { mkdirs() }
        File(show, "one.mkv").writeBytes(first)
        File(show, "two.mkv").writeBytes(second)
        val torrent = TorrentBuilder().path(show).pieceSize(16 * 1024).flags(TorrentBuilder.V1_ONLY).generate().entry().bencode()
        LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0", enableDht = false, enableLsd = false,
            enablePortMapping = false, stateDirectory = temp.newFolder("state"))).use { engine ->
            engine.start()
            val hash = (engine.addStoppedChecked(torrent, place) as LocalAddResult.AddedStopped).status.infoHash
            assertEquals(LocalCommandOutcome.VERIFIED, engine.resume(hash).outcome)
            val end = System.currentTimeMillis() + 30_000
            while (engine.status(hash)?.state != LocalTransferState.SEEDING && System.currentTimeMillis() < end) Thread.sleep(50)
            assertEquals(LocalCommandOutcome.VERIFIED, engine.pause(hash).outcome)
            test(engine, hash, place, scatter(show))
        }
    }

    /** Another app moved and renamed both files, each to a different folder. */
    private fun scatter(show: File): List<Uri> {
        val tree = WritableTreeProvider.install(temp.newFolder("elsewhere"))
        return listOf("Films/renamed a.mkv" to "one.mkv", "Old/deep/b.mkv" to "two.mkv").map { (to, from) ->
            val file = File(WritableTreeProvider.root, to).apply { parentFile!!.mkdirs() }
            assertTrue(File(show, from).renameTo(file))
            DocumentsContract.buildDocumentUriUsingTree(tree, "root/$to")
        }
    }

    private fun found(engine: LocalTorrentEngine, hash: String, documents: List<Uri>): LocalSelectedFileSearch.Report {
        val port = EngineLocalDetailsPort(engine)
        val owner = requireNotNull(LocalCrossSeedComparison.Source.capture(hash, requireNotNull(port.status(hash)))).owner()
        return requireNotNull(LocalSelectedFileSearch.check(resolver, documents, owner, { port }) { false })
    }

    @Test fun filesFromTwoOtherFoldersAreCopiedInAndVerifiedTogether() = scattered { engine, hash, place, documents ->
        val report = found(engine, hash, documents.reversed())
        val offers = requireNotNull(report.together)
        assertTrue(offers.size == 2 && offers.all { it.copyIn })
        assertEquals(emptyList<String>(), place.walk().filter { it.isFile }.map { it.name }.toList())
        var copied = 0L
        var switched = 0
        val result = LocalFileReattachment.reattachAll(resolver, offers, { EngineLocalDetailsPort(engine) },
            copying = { copied += it }, switching = { switched++ })
        assertTrue(result.message, (result as? LocalFileReattachment.Outcome.Group)?.verified == true)
        assertEquals((first.size + second.size).toLong(), copied)
        assertEquals(1, switched)
        assertEquals(1_000_000, engine.status(hash)?.progressPpm)
        val files = requireNotNull(engine.files(hash)).associate { it.path.substringAfterLast('/') to File(place, it.path) }
        assertArrayEquals(first, files.getValue("one.mkv").readBytes())
        assertArrayEquals(second, files.getValue("two.mkv").readBytes())
        // The originals are where they were.
        assertArrayEquals(first, File(WritableTreeProvider.root, "Films/renamed a.mkv").readBytes())
        assertArrayEquals(second, File(WritableTreeProvider.root, "Old/deep/b.mkv").readBytes())
    }

    @Test fun stoppingOrAChangedOriginalLeavesNothingBehind() = scattered { engine, hash, place, documents ->
        val offers = requireNotNull(found(engine, hash, documents).together)
        val before = engine.files(hash)
        var copied = 0L
        val stopped = LocalFileReattachment.reattachAll(resolver, offers, { EngineLocalDetailsPort(engine) },
            copying = { copied += it }) { copied > first.size }
        assertTrue("$stopped", stopped is LocalFileReattachment.Outcome.Refused && "stopped" in stopped.message)
        fun untouched() {
            assertEquals(before, engine.files(hash))
            assertTrue(place.list().orEmpty().none { it.startsWith("found-") })
        }
        untouched()
        File(WritableTreeProvider.root, "Old/deep/b.mkv").writeBytes(second.copyOf().apply { this[0]++ })
        assertTrue(LocalFileReattachment.reattachAll(resolver, offers, { EngineLocalDetailsPort(engine) })
            is LocalFileReattachment.Outcome.Refused)
        untouched()
    }

    @Test fun aCopyNeverUsesOrRemovesAFolderItDidNotMake() {
        val place = requireNotNull(LocalReattachmentBackingProof.Place.observe(temp.newFolder("own").canonicalFile))
        val tree = WritableTreeProvider.install(temp.newFolder("source").apply { File(this, "a").writeBytes(first) })
        val document = DocumentsContract.buildDocumentUriUsingTree(tree, "root/a")
        val pin = LocalPinnedReadIdentity.from(android.system.Os.lstat(File(WritableTreeProvider.root, "a").path))
        File(place.root, "taken").mkdir()
        LocalFoundFileCopy().use { assertEquals(null, it.copy(resolver, document, pin, place, "taken/a", {}) { false }) }
        assertTrue(File(place.root, "taken").isDirectory)
        LocalFoundFileCopy().use {
            requireNotNull(it.copy(resolver, document, pin, place, "found-1/a", {}) { false })
            File(place.root, "found-1/mine").writeText("kept")
        }
        assertFalse(File(place.root, "found-1/a").exists())
        assertEquals("kept", File(place.root, "found-1/mine").readText())
    }
}
