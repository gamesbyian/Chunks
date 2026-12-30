package io.github.gamesbyian.chunks

import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.engine.ResumeHostOsShadow
import io.github.gamesbyian.chunks.model.LibraryCopyFile
import io.github.gamesbyian.chunks.storage.OwnedMediaStoreDocumentPublication
import io.github.gamesbyian.chunks.storage.OwnedMediaStoreZipBatchJournal
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [ResumeHostOsShadow::class])
class LocalDownloadsCopyNamesTest {
    private val root = File("/data/pack")
    private fun files(vararg rows: Pair<String, Long>) = rows.map { (path, size) -> LibraryCopyFile(File(root, path), path, size) }

    @Test fun everyOrdinaryFileGetsOneNameOfItsOwn() {
        val planned = LocalDownloadsCopyNames.plan(files("Season 1/e01.mkv" to (5L shl 30), "Season 2/E01.mkv" to 4L, "Season 1/Caf\u00e9 (2026) [x].srt" to 3L,
            "readme.nfo" to 2L, "a, b.mkv" to 1L, "empty.txt" to 0L, "bad\u202e.mkv" to 1L, "x".repeat(200) + ".mkv" to 1L))
        assertEquals(mapOf("Season 1/e01.mkv" to "Season 1 - e01.mkv", "Season 2/E01.mkv" to "Season 2 - E01.mkv",
            "Season 1/Caf\u00e9 (2026) [x].srt" to "Caf\u00e9 (2026) [x].srt", "readme.nfo" to "readme.bin", "a, b.mkv" to "a_ b.mkv",
            "x".repeat(200) + ".mkv" to "x".repeat(120) + ".mkv"), planned)
        assertTrue(planned.values.all { OwnedMediaStoreDocumentPublication.zipMemberMime(it) != null })
        // Two files that would still share a name are both left for the person to copy one at a time.
        assertEquals(mapOf("c.txt" to "c.txt"), LocalDownloadsCopyNames.plan(files("a?.txt" to 1L, "a*.txt" to 1L, "c.txt" to 1L)))
    }

    @Test fun aCopyThatCannotFitIsRefusedBeforeItStarts() {
        val margin = 64L * 1024 * 1024
        assertNull(LocalDownloadsCopyNames.shortage(null, Long.MAX_VALUE))
        assertNull(LocalDownloadsCopyNames.shortage(margin + 100, 100))
        assertNotNull(LocalDownloadsCopyNames.shortage(margin + 99, 100))
        assertNotNull(LocalDownloadsCopyNames.shortage(1, Long.MAX_VALUE))
    }

    @Test fun aLargeBatchKeepsAReadableRecord() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val names = (1..OwnedMediaStoreZipBatchJournal.MAX_FILES).map { "Episode $it \u65e5\u672c.mkv" }
        val kind = OwnedMediaStoreZipBatchJournal.Kind.LIBRARY
        val result = OwnedMediaStoreZipBatchJournal.begin(context, names, kind)
            .publishReviewed(stop = { true }) { error("Stopped batch attempted publication") }
        assertEquals(OwnedMediaStoreZipBatchJournal.Settlement.STOPPED, result.settlement)
        assertTrue(result.receipts.isEmpty())
        assertEquals(listOf("An earlier library copy batch was stopped after 0 of 200 verified new files. Earlier copies were preserved."),
            OwnedMediaStoreZipBatchJournal.unfinishedDescriptions(context, kind))
        assertTrue(runCatching { OwnedMediaStoreZipBatchJournal.begin(context, names + "one more.mkv", kind) }.isFailure)
        assertTrue(runCatching { OwnedMediaStoreZipBatchJournal.begin(context, names + "one more.mkv", OwnedMediaStoreZipBatchJournal.Kind.ZIP) }.isFailure)
    }
}
