package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.engine.DesktopLibtorrent
import io.github.gamesbyian.chunks.engine.LocalAddResult
import io.github.gamesbyian.chunks.engine.LocalCommandOutcome
import io.github.gamesbyian.chunks.engine.LocalEngineConfig
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.libtorrent4j.TorrentBuilder
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class LocalPlexRosterTest {
    @get:Rule val temp = TemporaryFolder()

    /** Pairing needs every sibling accounted for by one exactly identified native registration. */
    @Test fun onlyAnIdentifiedCompleteRosterOffersSubtitlePairing() {
        DesktopLibtorrent.ensureLoaded()
        val stem = "Some.Show.1x05.720p.HDTV"
        val names = listOf("$stem.mkv", "$stem.srt", "$stem.eng.forced.srt")
        val root = temp.newFolder()
        val source = File(root, "Source").apply { check(mkdir()) }
        names.forEachIndexed { index, name -> File(source, name).writeBytes(ByteArray(51_000 + index) { (it + index).toByte() }) }
        fun torrent(v1: Boolean) = TorrentBuilder().path(source).pieceSize(16_384)
            .apply { if (v1) flags(TorrentBuilder.V1_ONLY) }.generate().entry().bencode()
        fun complete(engine: LocalTorrentEngine, added: LocalAddResult): LocalLibraryCopySource {
            val row = (added as LocalAddResult.AddedStopped).status
            assertEquals(LocalCommandOutcome.VERIFIED, engine.recheckRegistration(row).outcome)
            return requireNotNull(LocalLibraryCopySource.forDownloads(engine, requireNotNull(engine.status(row.infoHash))))
        }
        LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0")).use { engine ->
            engine.start()
            // A hybrid added without its full identity stays unresolved and is refused.
            val unresolved = temp.newFolder()
            source.copyRecursively(File(unresolved, "Source"))
            assertFalse(complete(engine, engine.addStopped(torrent(v1 = false), unresolved)).allWanted)
            val added = engine.addStopped(torrent(v1 = true), root) as LocalAddResult.AddedStopped
            val files = complete(engine, added)
            assertTrue(files.allWanted)
            val paths = files.files.map { it.outputPath }
            val proposed = requireNotNull(LocalMultiLibraryMediaStoreCopy.plexTargets("Source", paths, paths))
            assertEquals("Some.Show.s01e05.720p.HDTV.eng.forced.srt", proposed["$stem.eng.forced.srt"]?.name)
            assertEquals(".eng.forced", proposed["$stem.eng.forced.srt"]?.subtitleTag)
            assertEquals("Some.Show.s01e05.720p.HDTV.mkv", proposed["$stem.mkv"]?.name)
            assertEquals("", proposed["$stem.mkv"]?.subtitleTag)

            var namingReads = 0
            val delivery = requireNotNull(LocalLibraryCopySource.of(engine, requireNotNull(engine.status(added.status.infoHash))) { roster ->
                namingReads++
                assertEquals(paths.toSet(), roster.toSet())
                PlexDeliveryNames.changes(roster, "Source")
            })
            assertEquals(1, namingReads)
            assertEquals(paths.associateWith { File(source, it) }, delivery.files.associate { it.source.name to it.source })
            assertEquals(proposed.mapValues { it.value.name }, delivery.files.associate { it.source.name to it.outputPath })
        }
    }
}
