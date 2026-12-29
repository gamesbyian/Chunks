package io.github.gamesbyian.chunks

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The Options index only points to existing screens; it holds no values. */
class OptionsSettingIndexTest {
    @Test fun remotePollingSearchOpensTheForegroundRefreshPreference() {
        val result = localOptionsRoutes("remote polling").first()
        assertEquals(LocalOptionsShortcut.REMOTE_INVENTORY_REFRESH, result)
        assertEquals(OptionsCategory.PRIVACY, result.category)
    }
    @Test fun authenticatedServerDestinationsAreSearchableWithoutInventingSettingWrites() {
        assertTrue(LocalOptionsShortcut.SERVER_PLACES in localOptionsRoutes("server folder"))
        assertTrue(LocalOptionsShortcut.SERVER_ORGANIZE in localOptionsRoutes("server collections"))
        assertTrue(LocalOptionsShortcut.SERVER_NAMES in localOptionsRoutes("alias"))
        assertTrue(LocalOptionsShortcut.SERVER_BACKUP in localOptionsRoutes("server backup"))
        assertTrue(LocalOptionsShortcut.CONNECTIONS in localOptionsRoutes("remote login"))
        // Remote-client terminology finds the same destinations; "server" stays a search alias.
        assertTrue(LocalOptionsShortcut.SERVER_PLACES in localOptionsRoutes("remote client folder"))
        assertTrue(LocalOptionsShortcut.SERVER_BACKUP in localOptionsRoutes("client backup"))
        assertTrue(LocalOptionsShortcut.CONNECTIONS in localOptionsRoutes("remote client connection"))
    }

    @Test fun nativeRemoteClientSettingsAreFoundBesideTheDeviceEquivalents() {
        // Each scope keeps its own entry: device speed limits stay in Options, a remote client's in Connections.
        val bandwidth = localOptionsRoutes("bandwidth")
        assertTrue(LocalOptionsShortcut.SPEED_LIMITS in bandwidth)
        assertTrue(LocalOptionsShortcut.REMOTE_CLIENT_SETTINGS in bandwidth)
        assertEquals(setOf(LocalOptionsShortcut.REMOTE_CLIENT_SETTINGS, LocalOptionsShortcut.QUEUE_ACTIVITY),
            localOptionsRoutes("queue").toSet())
        assertEquals(LocalOptionsShortcut.QUEUE_ACTIVITY, localOptionsRoutes("local queue").first())
        assertEquals(OptionsCategory.SEEDING, LocalOptionsShortcut.QUEUE_ACTIVITY.category)
        assertTrue(LocalOptionsShortcut.REMOTE_CLIENT_SETTINGS in localOptionsRoutes("qbittorrent"))
        assertTrue(LocalOptionsShortcut.REMOTE_CLIENT_SETTINGS in localOptionsRoutes("preallocate"))
        assertTrue(LocalOptionsShortcut.REMOTE_CLIENT_SETTINGS in localOptionsRoutes("disk cache"))
        assertTrue(LocalOptionsShortcut.REMOTE_CLIENT_SETTINGS in localOptionsRoutes("hashing threads"))
        assertTrue(LocalOptionsShortcut.REMOTE_CLIENT_SETTINGS in localOptionsRoutes("speed schedule"))
        assertTrue(LocalOptionsShortcut.REMOTE_CLIENT_SETTINGS in localOptionsRoutes("alt-speed-time-day"))
        assertTrue(LocalOptionsShortcut.REMOTE_CLIENT_SETTINGS in localOptionsRoutes("scheduler_days"))
        assertEquals(OptionsCategory.CONNECTIONS, LocalOptionsShortcut.REMOTE_CLIENT_SETTINGS.category)
    }

    @Test fun searchResultsCarryOnlyMatchedSettingsFromTheirOwnRoute() {
        val results = LocalOptionsShortcut.search("dont_count_slow_torrents")
        assertEquals(
            listOf(SettingsRegistry.localCountSlow.label),
            results.first { it.shortcut == LocalOptionsShortcut.QUEUE_ACTIVITY }.settingLabels
        )
        assertEquals(
            ClientSettings.find("dont_count_slow_torrents").map { it.section.title + ": " + it.descriptor.label },
            results.first { it.shortcut == LocalOptionsShortcut.REMOTE_CLIENT_SETTINGS }.settingLabels
        )
    }

    @Test fun aRemoteClientsOwnSettingNamesLeadToItsSettings() {
        for (name in listOf("max_active_downloads", "alt-speed-down", "throttle.max_peers.normal", "add_to_top_of_queue"))
            assertEquals(name, LocalOptionsShortcut.REMOTE_CLIENT_SETTINGS, localOptionsRoutes(name).first())
        // This device owns the same native name for its own queue.
        assertEquals(LocalOptionsShortcut.QUEUE_ACTIVITY, localOptionsRoutes("dont_count_slow_torrents").first())
        assertEquals(LocalOptionsShortcut.REMOTE_CLIENT_SETTINGS, localOptionsRoutes("dont_count_slow_torrents")[1])
    }

    @Test fun swarmAndQueueSearchOpenTheirOwnSettings() {
        for (query in listOf("swarm merge", "matching hashes", "stopped sources")) {
            val option = localOptionsRoutes(query).first()
            assertEquals(LocalOptionsShortcut.SWARM_COMPARISON, option)
            assertEquals(OptionsCategory.DOWNLOADS, option.category)
        }
        assertEquals(LocalOptionsShortcut.QUEUE_ACTIVITY, localOptionsRoutes("checking memory").first())
        assertEquals(LocalOptionsShortcut.QUEUE_ACTIVITY, localOptionsRoutes("queue interval").first())
    }

    @Test fun downloadsExportReceiptsOpenTheExistingDownloadsCategory() {
        val receipts = LocalOptionsShortcut.DOWNLOAD_EXPORT_RECEIPTS
        assertTrue(receipts in localOptionsRoutes("export receipt"))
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
        val lost = SettingsRegistry.descriptors.filter { it.shortcut !in localOptionsRoutes(it.label) }.map { it.id + " · " + it.label }
        assertEquals(emptyList<String>(), lost)
        // Placement shows under Appearance, Add and the other pages that the registry names as home.
        for (setting in SettingsRegistry.descriptors) assertEquals(setting.id, setting.canonicalHome, setting.shortcut.category)
        for (setting in SettingsRegistry.clientSettings) {
            val name = setting.descriptor.label
            assertTrue(setting.descriptor.id, LocalOptionsShortcut.REMOTE_CLIENT_SETTINGS in localOptionsRoutes(name))
            assertTrue(setting.descriptor.id, setting in ClientSettings.find(name))
        }
    }
}

internal fun localOptionsRoutes(query: String): List<LocalOptionsShortcut> =
    LocalOptionsShortcut.search(query).map { it.shortcut }
