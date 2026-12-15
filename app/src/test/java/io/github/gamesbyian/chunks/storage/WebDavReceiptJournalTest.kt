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
        assertEquals(listOf(pending), LocalWebDavReceiptJournal(directory).verified(source, place))
        assertTrue(reopened.verified(source, sha256("other".encodeToByteArray())).isEmpty())
        assertNull(LocalWebDavReceiptJournal(directory).findPending(source, place))
        requireNotNull(reopened.tryBegin(next, intent.copy(name = "other.bin"))).use {
            it.append(org.json.JSONObject().put("etag", "\"version\"").toString())
            it.append(LocalWebDavReceiptJournal.CONFIRMED)
        }
        requireNotNull(reopened.tryBegin("c".repeat(32), intent)).use { it.append(LocalWebDavReceiptJournal.NOT_SENT) }
        val history = LocalWebDavReceiptJournal(directory).verified(source, place)
        assertEquals(listOf(intent.name, "other.bin"), history.map { it.name })
        assertEquals("\"version\"", history.last().etag)
        assertNull(reopened.findPending(source, place))
    }
}
