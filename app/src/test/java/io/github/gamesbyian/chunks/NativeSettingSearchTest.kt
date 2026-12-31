package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.PortableNativeSettings.Client
import org.junit.Assert.*
import org.junit.Test

/** O150: a remote client's reported settings are found by plain words or by the client's own names, with their live value. */
class NativeSettingSearchTest {
    private val readings = mapOf(
        Client.QBITTORRENT_QUEUE to mapOf("downloads" to 3L, "seeds" to -1L, "queueing" to 1L),
        Client.QBITTORRENT_NETWORK to mapOf("peers_global" to 500L),
        Client.QBITTORRENT_BANDWIDTH to mapOf("download-policy" to 0L, "upload-policy" to 1024L))

    private fun find(query: String) = NativeSettingSearch.find(readings, query).shown

    @Test fun nativeAndPlainNamesFindTheSameTypedSetting() {
        val byName = find("max_active_downloads").first()
        assertEquals(Client.QBITTORRENT_QUEUE to "downloads", byName.section to byName.key)
        assertEquals("3 slots", byName.value)
        assertEquals("500", find("overall peer").single().value)
        assertEquals("500", find("max_connec").first().value)
        assertEquals("1024 B/s", find("normal upload").single().value)
        assertEquals("Unlimited", find("DL_LIMIT").first().value)
    }

    @Test fun unreportedSettingsAreNotShownAsIfTheyHadAValue() {
        // The client has this limit, but this reading does not include it.
        assertTrue(find("max_active_torrents").isEmpty())
        assertTrue(find("scheduler_enabled").isEmpty())
        assertTrue(find("  ").isEmpty())
        // Switches are shown in their section and have no comparable number.
        val dht = find("dht").single()
        assertEquals("DHT", dht.label)
        assertNull(dht.value)
    }

    @Test fun theSharedCatalogAlwaysUsesTheCurrentClientReading() {
        val section = Client.QBITTORRENT_QUEUE
        val named = ClientSettings.find("max_active_downloads").first()
        fun current(values: Map<String, Long>) = mapOf(section to values)
        assertEquals(section to "downloads", named.section to named.key)
        assertEquals("3 slots", NativeSettingSearch.find(current(mapOf("downloads" to 3L)), "max_active_downloads").shown.first().value)
        assertEquals("9 slots", NativeSettingSearch.find(current(mapOf("downloads" to 9L)), "max_active_downloads").shown.first().value)
        assertTrue(NativeSettingSearch.find(current(emptyMap()), "max_active_downloads").shown.isEmpty())
    }

    @Test fun broadSearchCountsHiddenRowsAndKeepsStableRankAcrossSections() {
        val observed = Client.entries.reversed().associateWith { section ->
            buildMap {
                for (setting in NativeSettingSearch.settings(section)) {
                    val value = (-1L..128L).firstOrNull { PortableNativeSettings.accepts(section, setting.key, it) }
                    if (value != null) put(setting.key, value)
                }
            }
        }
        val phrase = "e"
        val expected = observed.keys.flatMap(NativeSettingSearch::settings)
            .filter { phrase in it.searchText && (!it.comparable || it.key in observed.getValue(it.section)) }
            .sortedBy { it.rank(phrase) }
        val search = NativeSettingSearch.find(observed, phrase)
        assertTrue(expected.size > 12)
        assertEquals(expected.size, search.total)
        assertEquals(expected.take(12).map { it.section to it.key }, search.shown.map { it.section to it.key })
    }

    @Test fun everyIndexedNameBelongsToARealSetting() {
        for (kind in listOf("Transmission", "qBittorrent", "Deluge", "rTorrent"))
            for (section in NativeSettingsGroup.sections(kind))
                assertTrue(section.wire, NativeSettingSearch.unknownKeys(section).isEmpty())
        for (section in listOf(Client.ARIA2, Client.BIGLYBT)) assertTrue(NativeSettingSearch.unknownKeys(section).isEmpty())
        assertTrue(NativeSettingSearch.knows("max-overall-download-limit"))
        assertTrue(NativeSettingSearch.knows("alt-speed-time-day"))
        assertFalse(NativeSettingSearch.knows("dht"))
        assertFalse(NativeSettingSearch.knows("not_a_setting"))
    }
}
