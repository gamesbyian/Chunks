package io.github.gamesbyian.chunks

import org.junit.Assert.assertEquals
import org.junit.Test

class ArchiveGroupPublicationReceiptsTest {
    @Test fun automaticSubsetStillUsesTheLegacyReceiptId() {
        assertEquals("d3faf30d408dda68412d4c460d20d656",
            ArchiveGroupPublicationReceipts.automaticSubsetId("a".repeat(32)))
    }
}
