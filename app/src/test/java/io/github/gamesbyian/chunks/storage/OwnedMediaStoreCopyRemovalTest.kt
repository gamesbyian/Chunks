package io.github.gamesbyian.chunks.storage

import io.github.gamesbyian.chunks.storage.OwnedMediaStoreCopyRemoval.AttemptState
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OwnedMediaStoreCopyRemovalTest {
    private val op = "0123456789abcdef0123456789abcdef"
    private val intent = "CHUNKS_RM1\tINTENT\t$op\tcontent://media/external_primary/downloads/42\t513\t1700000000"

    @Test fun attemptRecordsAreDistinctPerReceiptAndAttempt() {
        val ids = (0 until OwnedMediaStoreCopyRemoval.MAX_ATTEMPTS).map { OwnedMediaStoreCopyRemoval.attemptId(op, it) }
        assertEquals(ids.size, ids.toSet().size)
        assertTrue(ids.all { Regex("[0-9a-f]{32}").matches(it) && it != op })
        assertEquals(ids[0], OwnedMediaStoreCopyRemoval.attemptId(op, 0))
        assertNotEquals(ids[0], OwnedMediaStoreCopyRemoval.attemptId("f".repeat(32), 0))
    }

    @Test fun parsesEachDurableStateInOrder() {
        assertEquals(AttemptState.PREPARED, OwnedMediaStoreCopyRemoval.parseAttempt(op, 0, listOf(intent))?.state)
        assertEquals(AttemptState.REQUESTED, OwnedMediaStoreCopyRemoval.parseAttempt(op, 0,
            listOf(intent, "CHUNKS_RM1\tREQUESTED"))?.state)
        val answered = OwnedMediaStoreCopyRemoval.parseAttempt(op, 1,
            listOf(intent, "CHUNKS_RM1\tREQUESTED", "CHUNKS_RM1\tANSWERED\t1"))!!
        assertEquals(AttemptState.ANSWERED, answered.state)
        assertEquals(1, answered.answeredCount)
        assertEquals(513L, answered.sizeBytes)
        assertEquals(1700000000L, answered.dateModified)
    }

    @Test fun aPresentRowCannotResolveAnUnansweredOrContradictoryRequest() {
        assertEquals(OwnedMediaStoreCopyRemoval.Outcome.NOT_REMOVED, OwnedMediaStoreCopyRemoval.stillPresent(0).outcome)
        for (count in listOf(null, 1, 2))
            assertEquals(OwnedMediaStoreCopyRemoval.Outcome.UNCERTAIN, OwnedMediaStoreCopyRemoval.stillPresent(count).outcome)
    }

    @Test fun laterRequestsCannotDisappearBehindGapsOrBeRedirectedToAnotherReceipt() {
        val dir = Files.createTempDirectory("removal-records")
        try {
            fun path(index: Int) = dir.resolve(OwnedMediaStoreCopyRemoval.attemptId(op, index) + ".log")
            fun history() = OwnedMediaStoreCopyRemoval.attempts(dir, op)
            assertTrue(requireNotNull(history()).isEmpty())
            Files.write(path(1), listOf(intent, "CHUNKS_RM1\tREQUESTED"))
            assertNull(history())
            Files.write(path(0), listOf(intent))
            val records = requireNotNull(history())
            assertEquals(listOf(AttemptState.PREPARED, AttemptState.REQUESTED), records.map { it.state })
            val receipt = OwnedMediaStorePublicationJournal.Evidence(op,
                OwnedMediaStorePublicationJournal.Phase.VERIFIED_PUBLISHED,
                "saved", "application/octet-stream", 513, "a".repeat(64), records.last().uri)
            assertTrue(OwnedMediaStoreCopyRemoval.matchesReceipt(records, receipt))
            assertFalse(OwnedMediaStoreCopyRemoval.matchesReceipt(records, null))
            assertFalse(OwnedMediaStoreCopyRemoval.matchesReceipt(records, receipt.copy(expectedSize = 514)))
            assertFalse(OwnedMediaStoreCopyRemoval.matchesReceipt(records, receipt.copy(rowUri = "content://other")))
            Files.createSymbolicLink(path(2), path(0))
            assertNull(history())
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test fun unknownReorderedOrForeignRecordsFailClosed() {
        val bad = listOf(
            emptyList(),
            listOf(intent.replace(op, "f".repeat(32))),
            listOf(intent.replace("content://", "file://")),
            listOf(intent, "CHUNKS_RM1\tANSWERED\t1"),
            listOf(intent, "CHUNKS_RM1\tREQUESTED", "CHUNKS_RM1\tREQUESTED"),
            listOf(intent, "CHUNKS_RM1\tREQUESTED", "CHUNKS_RM1\tANSWERED\t-1"),
            listOf(intent, "CHUNKS_RM1\tREQUESTED", "CHUNKS_RM1\tANSWERED\t1", "CHUNKS_RM1\tREQUESTED"),
            listOf(intent.replace("\t513\t", "\t-1\t")),
            listOf(intent, "CHUNKS_RM2\tREQUESTED"))
        bad.forEach { assertNull(it.toString(), OwnedMediaStoreCopyRemoval.parseAttempt(op, 0, it)) }
    }

    @Test fun anySaveFolderAtAboveOrInsideTheCopysFolderBlocks() {
        val root = Files.createTempDirectory("removal").toFile().canonicalFile
        try {
            val exports = File(root, "Download/Chunks Exports").apply { mkdirs() }
            val downloads = File(root, "Download/Chunks Downloads").apply { mkdirs() }
            assertFalse(OwnedMediaStoreCopyRemoval.sharesTransferFolder(exports, emptyList()))
            assertFalse(OwnedMediaStoreCopyRemoval.sharesTransferFolder(exports, listOf(downloads.path)))
            // A sibling whose name merely starts the same is not the folder.
            assertFalse(OwnedMediaStoreCopyRemoval.sharesTransferFolder(exports, listOf(File(root, "Download/Chunks Exports 2").path)))
            assertTrue(OwnedMediaStoreCopyRemoval.sharesTransferFolder(exports, listOf(exports.path)))
            assertTrue(OwnedMediaStoreCopyRemoval.sharesTransferFolder(exports, listOf(exports.path + "/")))
            assertTrue(OwnedMediaStoreCopyRemoval.sharesTransferFolder(exports, listOf(File(root, "Download").path)))
            assertTrue(OwnedMediaStoreCopyRemoval.sharesTransferFolder(exports, listOf(File(exports, "Season 1").path)))
            assertTrue(OwnedMediaStoreCopyRemoval.sharesTransferFolder(exports, listOf(downloads.path, "$root/Download/x/..")))
        } finally {
            root.deleteRecursively()
        }
    }
}
