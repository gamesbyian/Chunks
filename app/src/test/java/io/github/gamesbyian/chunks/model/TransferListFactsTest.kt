package io.github.gamesbyian.chunks.model

import io.github.gamesbyian.chunks.CombinedSortChoices
import io.github.gamesbyian.chunks.label
import io.github.gamesbyian.chunks.orderingKind
import io.github.gamesbyian.chunks.reported
import org.junit.Assert.*
import org.junit.Test

/** O096: time left, amount sent, last activity and queue place, as fields and as sort orders. */
class TransferListFactsTest {
    private val here = EnvironmentId("transmission:test")
    private fun row(digit: Char, left: Long? = null, speed: Long? = null, started: Boolean? = true, sent: Long? = null, place: Int? = null) =
        UnifiedTransferObservation(UnifiedTransferKey.of(here, digit.toString().repeat(40)), "$digit", "$digit", 1_000, 500_000, started, speed, 0, 0,
            remainingWantedBytes = left, uploadedBytes = sent, clientQueuePlace = place)

    @Test fun reportedNumbersThatMeanNothingStayUnknown() {
        val facts = ReportedTransferFacts
        assertEquals(0L, facts.counter(0))
        assertEquals(Long.MAX_VALUE, facts.counter(Long.MAX_VALUE))
        assertEquals(7L, facts.counter(java.math.BigInteger.valueOf(7)))
        for (bad in listOf(-1, 1.0, 1.5, "7", null, java.math.BigInteger.valueOf(Long.MAX_VALUE).add(java.math.BigInteger.ONE))) assertNull("$bad", facts.counter(bad))
        assertEquals(1, facts.queuePlace(0, first = 0)) // Transmission and Deluge count from 0.
        assertNull(facts.queuePlace(-1, first = 0))
        assertEquals(1, facts.queuePlace(1, first = 1)) // qBittorrent counts from 1, and 0 means not in the queue.
        assertNull(facts.queuePlace(0, first = 1))
        val now = 1_798_156_675_000L
        assertEquals(facts.momentsAgo(90, now), facts.momentsAgo(91, now + 1_000))
        assertTrue(now - facts.momentsAgo(90, now)!! in 90_000L..150_000L)
        assertNull("no transfer yet", facts.momentsAgo(-1, now))
    }

    @Test fun labelsKeepFirstOccurrenceAndRejectMalformedOrOversizedReplies() {
        val facts = ReportedTransferFacts
        assertEquals(listOf("one", "two"), facts.labels(org.json.JSONArray(listOf("one", " one ", "", "t\u0001wo"))))
        assertEquals(emptyList<String>(), facts.labels(org.json.JSONArray()))
        assertNull(facts.labels(org.json.JSONArray(listOf("ok", 3))))
        assertNull(facts.labels(org.json.JSONArray(List(201) { "same label" })))
        assertNull(facts.labels("a".repeat(1_025)))
    }

    @Test fun trackerCountsCannotOverflowTheirReportedTotal() {
        assertNull(TrackerFacts.of(Int.MAX_VALUE, Int.MAX_VALUE, 1, 0))
        assertEquals(0, TrackerFacts.of(Int.MAX_VALUE, Int.MAX_VALUE, 0, 0)?.notContacted)
    }

    @Test fun timeLeftNeedsAStartedTransferThatReceivesData() {
        assertEquals(1L, row('1', left = Long.MAX_VALUE, speed = Long.MAX_VALUE).secondsLeft)
        assertEquals(4L, row('1', left = 301, speed = 100).secondsLeft)
        assertNull(row('1', left = 301, speed = 0).secondsLeft)
        assertNull(row('1', left = 0, speed = 100).secondsLeft)
        assertNull(row('1', left = 301, speed = 100, started = false).secondsLeft)
    }

    @Test fun unknownValuesComeLastInBothDirections() {
        val rows = listOf(row('1', sent = null, place = 2), row('2', sent = 5, place = null), row('3', sent = 50, place = 1))
        val list = listOf(EnvironmentTransferSnapshot(here, EnvironmentAvailability.LIVE, true, 1, rows))
        fun order(key: UnifiedSortKey, direction: UnifiedSortDirection) =
            UnifiedTransferCatalog.query(list, UnifiedTransferQuery(sortKey = key, direction = direction)).transfers.joinToString("") { it.displayName }
        assertEquals("231", order(UnifiedSortKey.UPLOADED, UnifiedSortDirection.ASCENDING))
        assertEquals("321", order(UnifiedSortKey.UPLOADED, UnifiedSortDirection.DESCENDING))
        assertEquals("312", order(UnifiedSortKey.QUEUE_PLACE, UnifiedSortDirection.ASCENDING))
        assertEquals("132", order(UnifiedSortKey.QUEUE_PLACE, UnifiedSortDirection.DESCENDING))
    }

    @Test fun everyFieldAndSortHasItsOwnName() {
        assertEquals(TransferRowField.entries.size, TransferRowField.entries.map { it.label() }.toSet().size)
        assertEquals(UnifiedSortKey.entries.toSet(), CombinedSortChoices.map { it.first }.toSet())
        assertEquals(UnifiedSortDirection.ASCENDING, TransferSortOrdering.naturalDirection(UnifiedSortKey.TIME_LEFT.orderingKind()))
        assertEquals("50 bytes", TransferRowField.UPLOADED_BYTES.reported(row('1', sent = 50)))
        assertNull(TransferRowField.LAST_ACTIVE.reported(row('1')))
    }
}
