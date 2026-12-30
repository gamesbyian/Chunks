package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.rpc.RemoteTransfer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Cadence policy for automatic read-only restore of saved, non-active profiles. */
class SavedProfileAutoReadTest {
    @Test fun manualAndUnrecognizedModesSuppressAutomaticDiscoveryOfAnUnloadedProfile() {
        assertEquals(RemoteInventoryRefresh.ADAPTIVE, RemoteInventoryRefresh.read(null))
        val manual = RemoteInventoryRefresh.read("manual")
        assertFalse(SavedProfileAutoRead.due(null, null, 1_000L, manual))
        assertFalse(CombinedProtocolRefreshPolicy.due(null, null, 1_000L, manual))
        assertEquals(RemoteInventoryRefresh.MANUAL, RemoteInventoryRefresh.read("invalid"))
    }

    @Test fun boundedModeRespectsActualCadenceSingleFlightAndFailureBackoff() {
        val mode = RemoteInventoryRefresh.THIRTY_SECONDS
        assertFalse(mode.due(false, 0, true, 1_000L, 30_999L))
        assertTrue(mode.due(false, 0, true, 1_000L, 31_000L))
        assertFalse(mode.due(true, 0, true, 1_000L, 90_001L))
        assertEquals(listOf(60L, 120L, 240L, 480L, 960L, 1_800L, 1_800L),
            (1..7).map { requireNotNull(mode.delayAfter(it)) / 1_000 })
        assertEquals(90_000L, RemoteInventoryRefresh.NINETY_SECONDS.delayAfter(1))
        assertFalse(mode.due(false, 3, true, 1_000L, 240_999L))
        assertTrue(mode.due(false, 3, true, 1_000L, 241_000L))
        assertFalse("a refused sign-in waits for the person", mode.due(false, 1, true, 1_000L, 9_000_000L, true))
        assertEquals("3 failed reads in a row. Next retry in 4 minutes.", mode.retryText(3, 1_000L, 1_000L))
    }

    @Test fun activeClientBacksOffAfterAFirstReadFailsBeforeAnyListing() {
        val mode = RemoteInventoryRefresh.THIRTY_SECONDS
        assertFalse(mode.due(false, 1, false, 1_000L, 60_999L))
        assertTrue(mode.due(false, 1, false, 1_000L, 61_000L))
    }

    @Test fun activeClientReadsCountFailuresFromEveryCaller() {
        val reads = ActiveRemoteReads()
        reads.observe(loading = false, failed = false, now = 1)
        assertEquals(null, reads.lastAttempt)
        repeat(2) {
            reads.observe(loading = true, failed = false, now = 10L + it)
            reads.observe(loading = false, failed = true, now = 20L + it)
        }
        assertEquals(2, reads.failures)
        assertEquals(11L, reads.lastAttempt)
        reads.observe(loading = true, failed = false, now = 30)
        reads.observe(loading = false, failed = false, now = 31)
        assertEquals(0, reads.failures)
        reads.observe(loading = true, failed = false, now = 40)
        reads.observe(loading = false, failed = true, now = 41)
        reads.observe(loading = true, failed = false, now = 50)
        reads.attached()
        reads.observe(loading = false, failed = false, now = 51)
        assertEquals("a read cancelled by recreation keeps the retry delay", 1, reads.failures)
        assertEquals(50L, reads.lastAttempt)
    }
    private val scope = "https://a.example/RPC2\u0000ann"
    private val ok = SavedServerListing(listOf(RemoteTransfer("a".repeat(40), "ISO", 1, 1, true, "/d")),
        observedAtEpochMillis = 1_000, sourceAliasScope = scope)

    @Test fun neverReadIdentityIsDueImmediately() {
        assertTrue(SavedProfileAutoRead.due(null, null, now = 5))
    }

    @Test fun retiredRowsAreRestoredAfresh() {
        // Lock/account change removed the listing; the same identity reads again.
        assertTrue(SavedProfileAutoRead.due(null, lastAttemptAt = 1_000, now = 1_001))
    }

    @Test fun inFlightReadIsNeverDuplicated() {
        assertFalse(SavedProfileAutoRead.due(ok.copy(loading = true), null, now = 10_000_000))
        assertFalse(SavedProfileAutoRead.due(ok.copy(loading = true), 0, now = 10_000_000))
    }

    @Test fun healthyListingRefreshesInsideTheFreshnessWindow() {
        val t = 1_000L
        assertFalse(SavedProfileAutoRead.due(ok, t, t + SavedProfileAutoRead.HEALTHY_REFRESH_MS - 1))
        assertTrue(SavedProfileAutoRead.due(ok, t, t + SavedProfileAutoRead.HEALTHY_REFRESH_MS))
        assertTrue("refresh must precede the stale threshold",
            SavedProfileAutoRead.HEALTHY_REFRESH_MS < SAVED_LISTING_FRESH_MS)
    }

    @Test fun failedListingBacksOffInsteadOfHammeringTheServer() {
        val failed = ok.failedAgain(java.net.ConnectException(), 1_000L).failedAgain(java.net.ConnectException(), 1_000L)
        val t = 1_000L
        assertFalse(SavedProfileAutoRead.due(failed, t, t + SavedProfileAutoRead.HEALTHY_REFRESH_MS))
        assertFalse(SavedProfileAutoRead.due(failed, t, t + 120_000L - 1))
        assertTrue(SavedProfileAutoRead.due(failed, t, t + 120_000L))
    }

    @Test fun backwardsClockDoesNotSuppressReadsForever() {
        assertTrue(SavedProfileAutoRead.due(ok, lastAttemptAt = 50_000, now = 10))
    }
}
