package io.github.gamesbyian.chunks.discovery

import org.junit.Assert.*
import org.junit.Test

class DiscoverySourceFilterTest {
    private val hash = "a".repeat(40)
    private val v1 = "xt=urn:btih:$hash"
    private val v2 = "xt=urn:btmh:1220" + "b".repeat(64)
    private val item = FeedEntry("key", "Title", null, null, null, null, null, null)

    @Test fun compareOnlySurvivingProviderRowsAndKeepTheWinningListingIntact() {
        fun listing(id: String, seeds: Int?, peers: Int?, size: Long?) : DiscoverListing {
            val entry = item.copy(magnet = "magnet:?$v1", infoHash = hash, seeders = seeds, peers = peers, sizeBytes = size)
            val state = FeedRefreshState.Updated(null, listOf(entry), 0, false)
            return DiscoverListing(entry, id, "example.org", state, false, null, id, subscriptionId = id)
        }
        val first = listing("one", 2, 10, 800L)
        val second = listing("two", 90, null, 900L)
        val unknown = listing("one", null, 20, null)
        val rows = listOf(DiscoverRow("group", listOf(first, second, unknown)))
        fun filtered(group: ListingGroupFilter, sort: DiscoverSort, id: String? = null) =
            DiscoveryResults.filterRows(rows, DiscoveryFilter.parse(""), 0, sort, providerId = id, group = group) { false }
        val multi = ListingGroupFilter.MULTIPLE
        val sizes = ListingGroupFilter.SIZE_DISAGREEMENT
        assertSame(second, filtered(multi, DiscoverSort.BEST_SEEDS).first.single().preferred)
        assertSame(unknown, filtered(sizes, DiscoverSort.BEST_PEERS).first.single().preferred)
        assertSame(first, rows.single().preferred)
        for (group in listOf(multi, sizes)) {
            val (visible, hidden) = filtered(group, DiscoverSort.BEST_PEERS, "one")
            assertTrue(visible.isEmpty())
            assertEquals(3, hidden.size)
            assertEquals("from another subscription", hidden.single { it.first == second }.second)
        }
    }

    @Test fun sourceUsesAllMagnetTopicsAndRefusesConflictingClaims() {
        fun kinds(entry: FeedEntry) = DiscoverySourceFilter.entries.filter {
            it != DiscoverySourceFilter.ALL && it.accepts(entry)
        }.map { it.name }
        val first = item.copy(magnet = "magnet:?$v1", infoHash = hash)
        assertEquals(listOf("MAGNET", "V1"), kinds(first))
        assertEquals(listOf("MAGNET", "V2"), kinds(item.copy(magnet = "magnet:?$v2")))
        assertEquals(listOf("MAGNET", "HYBRID"), kinds(first.copy(magnet = "magnet:?$v1&$v2")))
        assertEquals(listOf("UNAVAILABLE"), kinds(first.copy(conflictingIdentity = true)))
        assertEquals(listOf("FILE"), kinds(item.copy(torrentLink = "https://example.org/a.torrent", infoHash = hash)))
        assertEquals(listOf("UNAVAILABLE"), kinds(item.copy(insecureLinkOnly = true)))
    }

    @Test fun exactIndexerKeepsItsOwnFactsAndExplainsEarlierListings() {
        fun sub(id: String) = FeedSubscription(id, "Index", "https://example.org/$id/api", 0, FeedSubscription.Kind.TORZNAB)
        fun update(title: String) = FeedRefreshState.Updated(null,
            listOf(item.copy(title = title, magnet = "magnet:?$v1", infoHash = hash)), 0, false)
        val rows = DiscoveryResults.rows(listOf(sub("one"), sub("two")),
            mapOf("one" to update("First"), "two" to FeedRefreshState.Failed("Offline", update("Second"))))
        assertEquals(2, rows.single().listings.size)
        fun results(latest: Boolean, query: String = "") = DiscoveryResults.filterRows(rows, DiscoveryFilter.parse(query),
            0, DiscoverSort.TITLE, providerId = "two", latestOnly = latest) { false }
        val (shown, hidden) = results(false)
        assertEquals("Second", shown.single().listings.single().entry.title)
        assertEquals("First", hidden.single().first.entry.title)
        assertTrue(results(false, "First").first.isEmpty())
        assertTrue(results(true).first.isEmpty())
        assertTrue(results(true).second.any { it.second.contains("failed refresh") })
    }

    @Test fun unknownSizeIsLastInBothDirectionsAndTitleIgnoresCase() {
        fun row(title: String, size: Long?): DiscoverRow {
            val entry = item.copy(title = title, sizeBytes = size)
            val state = FeedRefreshState.Updated(null, listOf(entry), 0, false)
            return DiscoverRow(title, listOf(DiscoverListing(entry, "source", "example.org", state, false, null, title)))
        }
        val rows = listOf(row("A", null), row("Z", 12), row("b", 17))
        fun sort(mode: DiscoverSort) = DiscoveryResults.sortRows(rows, mode).map { it.key }
        assertEquals(listOf("A", "b", "Z"), sort(DiscoverSort.TITLE))
        assertEquals(listOf("Z", "b", "A"), sort(DiscoverSort.SMALLEST))
        assertEquals(listOf("b", "Z", "A"), sort(DiscoverSort.LARGEST))
    }
}
