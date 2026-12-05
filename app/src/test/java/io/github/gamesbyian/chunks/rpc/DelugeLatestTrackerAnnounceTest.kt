package io.github.gamesbyian.chunks.rpc

import io.github.gamesbyian.chunks.model.LatestTrackerAnnounce
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DelugeLatestTrackerAnnounceTest {
    @Test fun recognizesOnlyNativeOutcomesAndDiscardsServerText() {
        assertEquals(LatestTrackerAnnounce.ANNOUNCE_OK, delugeLatestTrackerAnnounce("Announce OK"))
        assertEquals(LatestTrackerAnnounce.SENT, delugeLatestTrackerAnnounce("Announce Sent"))
        assertEquals(LatestTrackerAnnounce.WARNING, delugeLatestTrackerAnnounce("Warning: private tracker details"))
        assertEquals(LatestTrackerAnnounce.ERROR, delugeLatestTrackerAnnounce("Error: private tracker details"))
        listOf(null, "", 42, "Announce OK for a named tracker", "Unexpected response").forEach {
            assertNull(delugeLatestTrackerAnnounce(it))
        }
    }
}
