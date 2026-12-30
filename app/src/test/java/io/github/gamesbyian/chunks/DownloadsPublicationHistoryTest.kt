package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.storage.OwnedMediaStorePublicationJournal.Assessment
import io.github.gamesbyian.chunks.storage.OwnedMediaStorePublicationJournal.Evidence
import io.github.gamesbyian.chunks.storage.OwnedMediaStorePublicationJournal.Phase
import io.github.gamesbyian.chunks.storage.OwnedMediaStorePublicationJournal.Verdict
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DownloadsPublicationHistoryTest {
    @Test fun estimateExcludesUnknownReceiptsAndRefusesDuplicatePhysicalFiles() {
        val file = io.github.gamesbyian.chunks.model.CleanupPhysicalObject("primary", "1",
            io.github.gamesbyian.chunks.model.CleanupObjectKind.INDEPENDENT_LIBRARY_COPY,
            4096, true, true, false, 0, emptySet())
        fun report(second: io.github.gamesbyian.chunks.model.CleanupPhysicalObject) =
            DownloadsCleanup.plan(3, listOf(
                DownloadsCleanup.Candidate("first", "one", file),
                DownloadsCleanup.Candidate("second", "two", second),
            )).summary
        org.junit.Assert.assertTrue(report(file).contains("No total"))
        org.junit.Assert.assertTrue(report(file.copy(physicalId = "2", allocatedBytes = null)).contains("Total allocation unavailable"))
        val distinct = report(file.copy(physicalId = "2"))
        org.junit.Assert.assertTrue(distinct.contains("8192 bytes"))
        org.junit.Assert.assertTrue(distinct.contains("2 of 3"))
    }

    @Test fun reviewRanksExactReceiptsAndExcludesSharedAndStaleFiles() {
        fun copy(id: String, size: Long?) = DownloadsCleanup.Candidate(id, "same name",
            io.github.gamesbyian.chunks.model.CleanupPhysicalObject("primary", id,
                io.github.gamesbyian.chunks.model.CleanupObjectKind.INDEPENDENT_LIBRARY_COPY,
                size, true, true, false, 0, emptySet()))
        val first = copy("a", 1024)
        val other = copy("b", 4096)
        val shared = copy("c", 8192)
        val stale = copy("d", 8192)
        val plan = DownloadsCleanup.plan(5, listOf(copy("e", null), first, other,
            shared.copy(file = shared.file.copy(torrentReferences = setOf("torrent"))),
            stale.copy(file = stale.file.copy(inventoryFresh = false))))
        assertEquals(listOf("b", "a", "e"), plan.choices.map { it.operation })
        assertEquals(emptyList<String>(), DownloadsCleanup.plan(2, listOf(first, other.copy(file = first.file))).choices)
        assertEquals(emptyList<String>(), DownloadsCleanup.plan(2, listOf(first, other.copy(operation = "a"))).choices)
    }

    @Test fun checkedReportKeepsExactRecordedFactsSeparateFromAnUnconfirmedCurrentFile() {
        val operation = "a1".repeat(16)
        val digest = "7c".repeat(32)
        val evidence = Evidence(operation, Phase.VERIFIED_PUBLISHED, "Original fixture.txt", "text/plain",
            1025, digest, "content://fixture-do-not-copy/private/123")
        val row = DownloadsPublicationHistory.Row(operation, evidence)
        val check = Assessment(Verdict.NEEDS_ATTENTION, Phase.VERIFIED_PUBLISHED, operation)
        val revised = DownloadsPublicationHistory.checkedText(row, check,
            io.github.gamesbyian.chunks.storage.OwnedReplacement.Result.MATCH)
        assertEquals("The replacement matches its receipt. The original digest above is historical.",
            revised?.substringAfterLast("Current check: "))
        assertEquals(
            "Downloads export receipt\nOperation ID: $operation\nRecorded name: Original fixture.txt\n" +
                "Recorded size: 1025 bytes\nRecorded SHA-256: $digest\n" +
                "Current check: The current Downloads file could not be confirmed.",
            DownloadsPublicationHistory.checkedText(row, check)
        )
        assertNull(DownloadsPublicationHistory.checkedText(row, check.copy(operationId = "b2".repeat(16))))
        assertNull(DownloadsPublicationHistory.checkedText(row.copy(recorded = null), check))
    }
}
