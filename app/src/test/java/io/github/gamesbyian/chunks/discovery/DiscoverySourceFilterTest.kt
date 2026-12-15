package io.github.gamesbyian.chunks.discovery

import org.junit.Assert.*
import org.junit.Test

class DiscoverySourceFilterTest {
    private val hash = "a".repeat(40)
    private val v1 = "xt=urn:btih:$hash"
    private val v2 = "xt=urn:btmh:1220" + "b".repeat(64)
    private val item = FeedEntry("key", "Title", null, null, null, null, null, null)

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
