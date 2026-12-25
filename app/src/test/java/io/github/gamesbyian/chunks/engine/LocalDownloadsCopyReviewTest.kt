package io.github.gamesbyian.chunks.engine

import io.github.gamesbyian.chunks.LocalMultiLibraryMediaStoreCopy
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.libtorrent4j.TorrentBuilder
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

/** Same sandbox as the other native-engine suites under Robolectric. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35], shadows = [ResumeHostOsShadow::class])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class LocalDownloadsCopyReviewTest {
    @get:Rule val temp = TemporaryFolder()

    /** An ordinary v1 pack has folders, repeated names and small extra files. All of it can be copied after review. */
    @Test fun aV1PackInFoldersIsReviewedWithOneNamePerFile() {
        DesktopLibtorrent.ensureLoaded()
        val root = temp.newFolder()
        val pack = File(root, "Show [2026]")
        val paths = listOf("Season 1/e01.mkv", "Season 2/e01.mkv", "Season 2/Extras & more/note.nfo")
        paths.forEachIndexed { n, path -> File(pack, path).apply { parentFile!!.mkdirs(); writeBytes(ByteArray(30_000 + n) { it.toByte() }) } }
        val torrent = TorrentBuilder().path(pack).pieceSize(16_384).flags(TorrentBuilder.V1_ONLY).generate().entry().bencode()
        LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0")).use { engine ->
            engine.start()
            val row = (engine.addStopped(torrent, root) as LocalAddResult.AddedStopped).status
            assertEquals(LocalCommandOutcome.VERIFIED, engine.recheckRegistration(row).outcome)
            val token = requireNotNull(engine.status(row.infoHash)).nativeReviewToken
            fun review(flatten: Boolean = true) = LocalMultiLibraryMediaStoreCopy.review(engine, row.infoHash, token, flatten)
            assertNull("Folders are only dropped after review", review(flatten = false))
            assertEquals(mapOf(paths[0] to "Season 1 - e01.mkv", paths[1] to "Season 2 - e01.mkv", paths[2] to "note.bin"), review()?.names)
            // A folder that became a link no longer proves which file this is.
            val real = File(pack, "Season 1")
            val moved = File(root, "elsewhere").also { check(real.renameTo(it)) }
            java.nio.file.Files.createSymbolicLink(real.toPath(), moved.toPath())
            assertNull(review())
        }
    }
}
