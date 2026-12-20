package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.media.CompletionHandoff
import org.junit.Assert.*
import org.junit.Test

class HandoffLookupTest {
    @Test fun everyExactReceiptIsKeptWithoutMatchingAPrefixOrAnAbsentEvent() {
        val hash = "a".repeat(40)
        val record = CompletionHandoff.Record("key", "rule", hash, CompletionHandoff.State.ACCEPTED, 10L, 321L)
        val other = record.copy(ruleId = "other", hash = "b".repeat(40))
        val event = CompletionHandoff.eventId("rule", hash)
        val rows = listOf(record, other)
        assertEquals(rows, rows.filter { it.matchesHandoff("321", null) })
        assertEquals(listOf(record), rows.filter { it.matchesHandoff(hash.uppercase(), null) })
        assertTrue(record.matchesHandoff(event.uppercase(), event))
        for (bad in listOf(hash.dropLast(1), event, event + "0", "0321", "32", "null"))
            assertFalse(record.matchesHandoff(bad, null))
        assertFalse(other.copy(commandId = null).matchesHandoff("321", null))
    }
}
