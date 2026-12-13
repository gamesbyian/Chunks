package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.storage.OwnedMediaStorePublicationJournal.Assessment
import io.github.gamesbyian.chunks.storage.OwnedMediaStorePublicationJournal.Evidence
import io.github.gamesbyian.chunks.storage.OwnedMediaStorePublicationJournal.Phase
import io.github.gamesbyian.chunks.storage.OwnedMediaStorePublicationJournal.Verdict
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DownloadsPublicationHistoryTest {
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
