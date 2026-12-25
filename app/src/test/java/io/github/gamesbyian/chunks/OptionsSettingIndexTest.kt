package io.github.gamesbyian.chunks

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The Options index only points to existing screens; it holds no values. */
class OptionsSettingIndexTest {
    @Test fun remotePollingSearchOpensTheForegroundRefreshPreference() {
        val result = LocalOptionsShortcut.search("remote polling").first()
        assertEquals(LocalOptionsShortcut.REMOTE_INVENTORY_REFRESH, result)
        assertEquals(OptionsCategory.PRIVACY, result.category)
    }
    @Test fun authenticatedServerDestinationsAreSearchableWithoutInventingSettingWrites() {
        assertTrue(LocalOptionsShortcut.SERVER_PLACES in LocalOptionsShortcut.search("server folder"))
        assertTrue(LocalOptionsShortcut.SERVER_ORGANIZE in LocalOptionsShortcut.search("server collections"))
        assertTrue(LocalOptionsShortcut.SERVER_NAMES in LocalOptionsShortcut.search("alias"))
        assertTrue(LocalOptionsShortcut.SERVER_BACKUP in LocalOptionsShortcut.search("server backup"))
        assertTrue(LocalOptionsShortcut.CONNECTIONS in LocalOptionsShortcut.search("remote login"))
        // Remote-client terminology finds the same destinations; "server" stays a search alias.
        assertTrue(LocalOptionsShortcut.SERVER_PLACES in LocalOptionsShortcut.search("remote client folder"))
        assertTrue(LocalOptionsShortcut.SERVER_BACKUP in LocalOptionsShortcut.search("client backup"))
        assertTrue(LocalOptionsShortcut.CONNECTIONS in LocalOptionsShortcut.search("remote client connection"))
    }

    @Test fun nativeRemoteClientSettingsAreFoundBesideTheDeviceEquivalents() {
        // Each scope keeps its own entry: device speed limits stay in Options, a remote client's in Connections.
        val bandwidth = LocalOptionsShortcut.search("bandwidth")
        assertTrue(LocalOptionsShortcut.SPEED_LIMITS in bandwidth)
        assertTrue(LocalOptionsShortcut.REMOTE_CLIENT_SETTINGS in bandwidth)
        assertEquals(setOf(LocalOptionsShortcut.REMOTE_CLIENT_SETTINGS, LocalOptionsShortcut.QUEUE_ACTIVITY),
            LocalOptionsShortcut.search("queue").toSet())
        assertEquals(LocalOptionsShortcut.QUEUE_ACTIVITY, LocalOptionsShortcut.search("local queue").first())
        assertEquals(OptionsCategory.SEEDING, LocalOptionsShortcut.QUEUE_ACTIVITY.category)
        assertTrue(LocalOptionsShortcut.REMOTE_CLIENT_SETTINGS in LocalOptionsShortcut.search("qbittorrent"))
        assertTrue(LocalOptionsShortcut.REMOTE_CLIENT_SETTINGS in LocalOptionsShortcut.search("preallocate"))
        assertTrue(LocalOptionsShortcut.REMOTE_CLIENT_SETTINGS in LocalOptionsShortcut.search("disk cache"))
        assertTrue(LocalOptionsShortcut.REMOTE_CLIENT_SETTINGS in LocalOptionsShortcut.search("hashing threads"))
        assertTrue(LocalOptionsShortcut.REMOTE_CLIENT_SETTINGS in LocalOptionsShortcut.search("speed schedule"))
        assertTrue(LocalOptionsShortcut.REMOTE_CLIENT_SETTINGS in LocalOptionsShortcut.search("alt-speed-time-day"))
        assertTrue(LocalOptionsShortcut.REMOTE_CLIENT_SETTINGS in LocalOptionsShortcut.search("scheduler_days"))
        assertEquals(OptionsCategory.CONNECTIONS, LocalOptionsShortcut.REMOTE_CLIENT_SETTINGS.category)
    }

    @Test fun aRemoteClientsOwnSettingNamesLeadToItsSettings() {
        for (name in listOf("max_active_downloads", "alt-speed-down", "throttle.max_peers.normal", "add_to_top_of_queue"))
            assertEquals(name, LocalOptionsShortcut.REMOTE_CLIENT_SETTINGS, LocalOptionsShortcut.search(name).first())
        // This device owns the same native name for its own queue.
        assertEquals(LocalOptionsShortcut.QUEUE_ACTIVITY, LocalOptionsShortcut.search("dont_count_slow_torrents").first())
        assertEquals(LocalOptionsShortcut.REMOTE_CLIENT_SETTINGS, LocalOptionsShortcut.search("dont_count_slow_torrents")[1])
    }

    @Test fun swarmAndQueueSearchOpenTheirOwnSettings() {
        for (query in listOf("swarm merge", "matching hashes", "stopped sources")) {
            val option = LocalOptionsShortcut.search(query).first()
            assertEquals(LocalOptionsShortcut.SWARM_COMPARISON, option)
            assertEquals(OptionsCategory.DOWNLOADS, option.category)
        }
        assertEquals(LocalOptionsShortcut.QUEUE_ACTIVITY, LocalOptionsShortcut.search("checking memory").first())
        assertEquals(LocalOptionsShortcut.QUEUE_ACTIVITY, LocalOptionsShortcut.search("queue interval").first())
    }

    @Test fun downloadsExportReceiptsOpenTheExistingDownloadsCategory() {
        val receipts = LocalOptionsShortcut.DOWNLOAD_EXPORT_RECEIPTS
        assertTrue(receipts in LocalOptionsShortcut.search("export receipt"))
        assertEquals(OptionsCategory.DOWNLOADS, receipts.category)
    }

    @Test fun emptySearchShowsNoShortcuts() {
        assertEquals(emptyList<OptionsShortcut>(), OptionsShortcut.search("   "))
    }

    @Test fun commonSettingWordsFindTheirExistingScreen() {
        assertEquals(listOf(OptionsShortcut.SEEDING_RULES), OptionsShortcut.search("seeding ratio"))
        assertEquals(listOf(OptionsShortcut.LOCAL_SETTINGS), OptionsShortcut.search("Speed LIMIT"))
        assertEquals(listOf(OptionsShortcut.LOCAL_SETTINGS), OptionsShortcut.search("dht"))
        assertEquals(listOf(OptionsShortcut.ENVIRONMENT_COLOURS), OptionsShortcut.search("color"))
        assertEquals(listOf(OptionsShortcut.NAMES), OptionsShortcut.search("rename"))
        assertEquals(listOf(OptionsShortcut.PRIVACY), OptionsShortcut.search("biometric"))
        assertEquals(listOf(OptionsShortcut.MEDIA), OptionsShortcut.search("artwork"))
        assertEquals(listOf(OptionsShortcut.MEDIA), OptionsShortcut.search("tmdb key"))
        assertTrue(OptionsShortcut.MEDIA in OptionsShortcut.search("poster"))
        assertTrue(OptionsShortcut.BACKUP in OptionsShortcut.search("export"))
        assertTrue(OptionsShortcut.INSPECT_BACKUP in OptionsShortcut.search("restore backup"))
    }

    @Test fun prefixesMatchAsPeopleType() {
        assertEquals(listOf(OptionsShortcut.LOCAL_SETTINGS), OptionsShortcut.search("spe"))
        assertTrue(OptionsShortcut.PRIVACY in OptionsShortcut.search("priv"))
    }

    @Test fun everyWordMustMatchTheSameSetting() {
        assertEquals(emptyList<OptionsShortcut>(), OptionsShortcut.search("seeding colour"))
        assertEquals(emptyList<OptionsShortcut>(), OptionsShortcut.search("paywall"))
        assertEquals(emptyList<OptionsShortcut>(), OptionsShortcut.search("delete payload"))
    }

    /** O150: whatever a registered setting is called on its page, Options search leads somewhere for it. */
    @Test fun everyRegisteredSettingIsFoundByItsOwnName() {
        val lost = SettingsRegistry.descriptors.filter { it.shortcut !in LocalOptionsShortcut.search(it.label) }.map { it.id + " · " + it.label }
        assertEquals(emptyList<String>(), lost)
        // Placement shows under Appearance, Add and the other pages that the registry names as home.
        for (setting in SettingsRegistry.descriptors) assertEquals(setting.id, setting.canonicalHome, setting.shortcut.category)
        for (setting in SettingsRegistry.clientSettings) {
            val name = setting.descriptor.label
            assertTrue(setting.descriptor.id, LocalOptionsShortcut.REMOTE_CLIENT_SETTINGS in LocalOptionsShortcut.search(name))
            assertTrue(setting.descriptor.id, setting in ClientSettings.find(name))
        }
    }
}
