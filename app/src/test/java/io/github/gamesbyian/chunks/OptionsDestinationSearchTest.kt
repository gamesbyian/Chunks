package io.github.gamesbyian.chunks

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tests only existing screen discovery; there is no new settings authority. Uses the real
 * [Section] values: aliases keyed by stale label text (e.g. "Server" after the section became
 * "Connections") silently stopped matching anything.
 */
class OptionsDestinationSearchTest {
    private val routes = listOf(Section.TRANSFERS, Section.LOCAL, Section.PLACES, Section.ORGANIZE,
        Section.SERVER, Section.ARCHIVES, Section.CREATE, Section.MEDIA)

    private fun find(query: String) = routes.filter { optionsDestinationMatches(it, query) }

    @Test fun nativeNamesFindOnlyRelevantClientsIncludingSharedKeysAndLateAccounts() {
        val clients = listOf("BiglyBT", "aria2", "Transmission", "Deluge", "qBittorrent", "rTorrent")
        val saved = clients.map { SavedClientSettingsShortcut("account-$it", "Studio", it) }
        fun matches(query: String, general: Boolean = false) =
            saved.filter { it.matches(query, general) }.map { it.clientName }
        assertEquals(listOf("BiglyBT", "Transmission"), matches("download-queue-size", true))
        assertEquals(listOf("BiglyBT"), matches("biglybt speed-limit-down"))
        assertEquals(listOf("aria2"), matches("bt-tracker-timeout"))
        assertEquals(listOf("Deluge"), matches("QUEUE_NEW_TO_TOP"))
        assertEquals(listOf("qBittorrent"), matches("add_to_top_of_queue"))
        assertEquals(listOf("Transmission"), matches("transmission", true))
        assertEquals(listOf("BiglyBT", "Transmission"), matches("seedRatioLimited", true))
        assertEquals(listOf("BiglyBT", "Transmission"), matches("peer-port-random-on-start", true))
        assertEquals(listOf("Deluge"), matches("max_connections_per_torrent", true))
        assertEquals(listOf("qBittorrent"), matches("max_connec_per_torrent", true))
        assertEquals(listOf("qBittorrent"), matches("alt_dl_limit", true))
        assertEquals(listOf("Transmission"), matches("alt-speed-time-begin", true))
        assertEquals(listOf("Deluge"), matches("cache_expiry", true))
        assertEquals(emptyList<String>(), matches("Deluge max_ratio_act", true))
        assertEquals(clients, matches("DHT", true))
        assertEquals(listOf("rTorrent"), matches("throttle.max_peers.normal", true))
        assertEquals(listOf("rTorrent"), matches("protocol.pex", true))
        assertEquals(clients, matches("studio"))
        assertEquals(clients, matches("native settings", true))
    }

    @Test fun blankSearchRetainsEveryExistingDestination() {
        assertEquals(routes, find("   "))
    }

    @Test fun exactDestinationAndDocumentedAliasesFindSameExistingRoutes() {
        assertEquals(listOf(Section.SERVER), find("SERVER settings"))
        assertEquals(listOf(Section.SERVER), find("remote client"))
        assertEquals(listOf(Section.PLACES), find("folder"))
        assertEquals(listOf(Section.ARCHIVES), find("archive"))
        assertEquals(listOf(Section.ORGANIZE), find("collections"))
        assertEquals(listOf(Section.MEDIA), find("poster"))
        assertTrue(optionsDestinationMatches(Section.LOCAL, "local storage"))
        assertTrue(optionsDestinationMatches(Section.TRANSFERS, "torrent list"))
    }

    @Test fun relabelledConnectionsAndLocalDestinationsKeepTheirAliases() {
        // Regression: these aliases were keyed by the old labels and matched no destination.
        assertEquals(listOf(Section.SERVER), find("endpoint"))
        assertEquals(listOf(Section.SERVER), find("login"))
        assertEquals(listOf(Section.SERVER), find("Connections"))
        assertEquals(listOf(Section.LOCAL), find("local storage"))
    }

    @Test fun unknownOrContradictoryWordsDoNotCreateFakeScreenLinks() {
        assertEquals(emptyList<Section>(), find("paywall"))
        assertFalse(optionsDestinationMatches(Section.SERVER, "local storage"))
        assertFalse(optionsDestinationMatches(Section.CREATE, "delete payload"))
    }

    @Test fun casingAndWhitespaceDoNotChangeSelectedActualDestination() {
        assertEquals(listOf(Section.SERVER), find("  CoNnEcTiOn     ACCOUNT "))
    }
}
