package io.github.gamesbyian.chunks

import android.net.Uri
import io.github.gamesbyian.chunks.DownloadsCleanupBatch.Copy
import io.github.gamesbyian.chunks.storage.OwnedMediaStoreCopyRemoval
import io.github.gamesbyian.chunks.storage.OwnedMediaStoreCopyRemoval.Outcome
import io.github.gamesbyian.chunks.storage.OwnedMediaStoreCopyRemoval.Result
import io.github.gamesbyian.chunks.storage.OwnedMediaStoreCopyRemoval.Review
import io.github.gamesbyian.chunks.storage.OwnedMediaStoreCopyRemoval.Reviewed
import io.github.gamesbyian.chunks.storage.OwnedMediaStorePublicationJournal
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
        val removals = java.nio.file.Files.createDirectories(context.filesDir.toPath().resolve("owned-mediastore-removals"))
        fun recordAttempt(n: Int, requested: Boolean) {
            val attempt = OwnedMediaStoreCopyRemoval.attemptId(id(n), 0)
            val intent = "CHUNKS_RM1\tINTENT\t${id(n)}\tcontent://media/external_primary/downloads/$n\t${100L * n}\t0\n"
            java.nio.file.Files.write(removals.resolve("$attempt.log"),
                (intent + if (requested) "CHUNKS_RM1\tREQUESTED\n" else "").toByteArray())
        }
        recordAttempt(total, requested = true)
        recordAttempt(total - 2, requested = false)
        val finished = (total downTo 1).filter { it % 3 != 0 && it != total }
        val listing = requireNotNull(DownloadsCleanupBatch.list(context))
        assertEquals(finished.take(100).map(::copy), listing.copies)
        assertTrue(listing.limited)
        val (last, limited) = requireNotNull(DownloadsPublicationHistory.recentMatching(context, 5, { true }) { row ->
            row.takeIf { it.operationId <= id(5) && it.recorded?.phase == Phase.VERIFIED_PUBLISHED }
        })
        assertEquals(listOf(5, 4, 2, 1).map(::id), last.map { it.operationId })
        assertFalse(limited)
        var decoded = 0
        assertNull(DownloadsPublicationHistory.recentMatching(context, 5, { decoded == 0 }) {
            decoded++
            it
        })
        assertEquals(1, decoded)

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
    @Test fun aRevokedBatchCannotSendLaterCopiesWhenTheCallerBecomesCurrentAgain() {
        var checks = 0
        val sent = mutableListOf<String>()
        val removed = DownloadsCleanupBatch.remove((1..4).map { reviewed(it) }, { ++checks != 2 }) {
            sent += it.name
            Result(Outcome.REMOVED, "Removed.")
        }
        assertEquals(listOf("file-1.mkv"), sent)
        assertEquals(listOf(Outcome.REMOVED, null, null, null), removed.map { it.result?.outcome })
    }

}
