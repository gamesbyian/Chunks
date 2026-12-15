package io.github.gamesbyian.chunks.storage

import io.github.gamesbyian.chunks.LocalWebDavReceiptJournal
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class WebDavReceiptJournalTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun unresolvedReceiptSurvivesReopenAndRequiresAnIndependentObservation() {
        val directory = temp.newFolder().toPath()
        val source = sha256("source".encodeToByteArray())
        val place = sha256("place".encodeToByteArray())
        val digest = sha256("fixture bytes".encodeToByteArray())
        val intent = LocalWebDavReceiptJournal.Intent(source, place, "fixture-copy.bin", 13, digest)
        val first = "a".repeat(32)
        val next = "b".repeat(32)
        LocalWebDavReceiptJournal(directory).tryBegin(first, intent)?.use { }
            ?: error("The first write intent was not persisted")
        val reopened = LocalWebDavReceiptJournal(directory)
        val pending = requireNotNull(reopened.findPending(source, place))
        assertEquals(first, pending.id)
        assertEquals(intent.name, pending.name)
        assertEquals(intent.size, pending.size)
        assertEquals(digest, pending.digest)
        assertNull(pending.etag)
        assertNull(reopened.tryBegin(next, intent))
        assertNull(reopened.findPending(source, sha256("other place".encodeToByteArray())))
        assertTrue(reopened.confirm(pending))
        assertNull(LocalWebDavReceiptJournal(directory).findPending(source, place))
        requireNotNull(LocalWebDavReceiptJournal(directory).tryBegin(next, intent)).close()
    }
}
