package io.github.gamesbyian.chunks

import android.net.Uri
import io.github.gamesbyian.chunks.DownloadsCleanupBatch.Copy
import io.github.gamesbyian.chunks.storage.OwnedMediaStoreCopyRemoval.Outcome
import io.github.gamesbyian.chunks.storage.OwnedMediaStoreCopyRemoval.Result
import io.github.gamesbyian.chunks.storage.OwnedMediaStoreCopyRemoval.Review
import io.github.gamesbyian.chunks.storage.OwnedMediaStoreCopyRemoval.Reviewed
import io.github.gamesbyian.chunks.storage.OwnedMediaStorePublicationJournal
import io.github.gamesbyian.chunks.storage.OwnedMediaStorePublicationJournal.Evidence
import io.github.gamesbyian.chunks.storage.OwnedMediaStorePublicationJournal.Phase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class DownloadsCleanupBatchTest {
    private fun id(n: Int) = n.toString().padStart(32, '0')
    private fun copy(n: Int) = Copy(id(n), "file-$n.mkv", 100L * n)
    private fun reviewed(n: Int, uri: Int = n, allocated: Long? = 4096L * n) =
        Reviewed(id(n), Uri.parse("content://media/external_primary/downloads/$uri"), "file-$n.mkv", 100L * n, "a".repeat(64), 7, allocated, 0)

    @Test fun onlyPublishedCopiesWithoutAnEarlierRequestAreListedLargestFirst() {
        fun row(n: Int, phase: Phase = Phase.VERIFIED_PUBLISHED, uri: String? = "content://media/external_primary/downloads/$n") =
            DownloadsPublicationHistory.Row(id(n), Evidence(operationId = id(n), requestedName = "file-$n.mkv", mime = "video/x-matroska",
                expectedSize = 100L * n, expectedSha256 = "a".repeat(64), rowUri = uri, phase = phase))
        val listing = DownloadsCleanupBatch.list(DownloadsPublicationHistory.Inventory(listOf(row(1), row(3), row(2),
            row(4, uri = null), DownloadsPublicationHistory.Row(id(5), null), row(6)) + Phase.entries.filter { it != Phase.VERIFIED_PUBLISHED }
            .mapIndexed { index, phase -> row(10 + index, phase) }, true)) { it == id(6) }
        assertEquals(listOf(3, 2, 1).map(::copy), listing.copies)
        assertTrue(listing.limited)
    }

    @org.robolectric.annotation.Config(shadows = [io.github.gamesbyian.chunks.engine.ResumeHostOsShadow::class])
    @Test fun theNewestCopiesAreFoundAmongManyReceiptsAndRemovedOnesTakeNoPlace() {
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val root = java.nio.file.Files.createDirectories(OwnedMediaStorePublicationJournal.journalRoot(context))
        val total = 700
        for (n in 1..total) {
            // Every third receipt never finished; it is no copy to remove.
            val lines = listOf("INTENT\t${id(n)}\tfile-$n.mkv\tvideo/x-matroska\t${100L * n}\t" + "a".repeat(64),
                "ROW\tcontent://media/external_primary/downloads/$n", "SYNCED", "PUBLISH", "VERIFIED").take(if (n % 3 == 0) 2 else 5)
            val file = root.resolve(id(n) + ".log")
            java.nio.file.Files.write(file, lines.joinToString("") { "CHUNKS_MS1\t$it\n" }.toByteArray())
            java.nio.file.Files.setLastModifiedTime(file, java.nio.file.attribute.FileTime.fromMillis(1_000_000L * n))
        }
        val recent = requireNotNull(DownloadsPublicationHistory.recent(context))
        assertEquals((total downTo total - 11).map(::id), recent.rows.map { it.operationId })
        assertTrue(recent.limited)
        val finished = (total downTo 1).filter { it % 3 != 0 }
        val listing = requireNotNull(DownloadsCleanupBatch.list(context))
        assertEquals(finished.take(100).map(::copy), listing.copies)
        assertTrue(listing.limited)
        val last = requireNotNull(DownloadsPublicationHistory.recent(context, 5) { it.operationId <= id(5) && it.recorded?.phase == Phase.VERIFIED_PUBLISHED })
        assertEquals(listOf(5, 4, 2, 1).map(::id), last.rows.map { it.operationId })
        assertFalse(last.limited)

        // A tie at the page boundary still chooses the lower ID first.
        val tied = java.nio.file.attribute.FileTime.fromMillis(1_000_000L * (total + 1))
        for (n in total - 2..total) java.nio.file.Files.setLastModifiedTime(root.resolve(id(n) + ".log"), tied)
        assertEquals(listOf(total - 2, total - 1).map(::id),
            requireNotNull(DownloadsPublicationHistory.recent(context, 2)).rows.map { it.operationId })
    }

    @Test fun eachCopyIsReviewedAndTwoReceiptsOfOneFileAreBothKept() {
        val checked = requireNotNull(DownloadsCleanupBatch.check(listOf(copy(1), copy(2), copy(3), copy(4)), { true }, {}) {
            when (it) {
                copy(2) -> Review.Blocked("changed")
                copy(4) -> Review.Ready(reviewed(4, uri = 3))
                copy(3) -> Review.Ready(reviewed(3))
                else -> Review.Ready(reviewed(1))
            }
        })
        assertEquals(listOf(reviewed(1)), checked.ready)
        assertEquals(listOf(copy(2), copy(3), copy(4)), checked.kept.map { it.first })
        assertEquals(4096L, checked.allocated)
        assertNull(DownloadsCleanupBatch.Checked(listOf(reviewed(1), reviewed(2, allocated = null)), emptyList()).allocated)
        assertNull(DownloadsCleanupBatch.Checked(listOf(reviewed(1, allocated = Long.MAX_VALUE), reviewed(2)), emptyList()).allocated)
        var live = 2
        assertNull("a stopped check offers nothing", DownloadsCleanupBatch.check(listOf(copy(1), copy(2)), { live-- > 0 }, {}) { Review.Ready(reviewed(1)) })
    }

    @Test fun anUnconfirmedRemovalStopsTheRestAndIsReported() {
        val sent = ArrayList<String>()
        val removed = DownloadsCleanupBatch.remove((1..4).map { reviewed(it) }, { true }) {
            sent += it.name
            when (it.name) {
                "file-2.mkv" -> Result(Outcome.BLOCKED, "This copy changed.")
                "file-3.mkv" -> Result(Outcome.UNCERTAIN, "Not confirmed.")
                else -> Result(Outcome.REMOVED, "Removed.")
            }
        }
        assertEquals(listOf("file-1.mkv", "file-2.mkv", "file-3.mkv"), sent)
        val report = DownloadsCleanupBatch.report(removed, "SPACE")
        assertEquals(listOf("Removed 1 of 4 copies.", "file-2.mkv: This copy changed.", "file-3.mkv: Not confirmed.",
            "file-4.mkv: Not removed. The cleanup stopped before it.", "SPACE"), report.lines())
        assertFalse(DownloadsCleanupBatch.report(DownloadsCleanupBatch.remove(listOf(reviewed(1)), { false }) { error("sent") }, "SPACE").contains("SPACE"))
    }
}
