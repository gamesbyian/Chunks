package io.github.gamesbyian.chunks

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsRegistryTest {
    @Test fun descriptorsHaveUniqueStableIdsAndOneCanonicalHome() {
        val descriptors = SettingsRegistry.descriptors
        assertEquals(descriptors.size, descriptors.map { it.id }.toSet().size)
        val artwork = descriptors.filter { it.id.startsWith("artwork.") }
        assertTrue(artwork.all { it.scope == SettingScope.GLOBAL && it.canonicalHome == OptionsCategory.ARTWORK })
        val listenPort = requireNotNull(SettingsRegistry.definition("network.localListenPort"))
        assertEquals(SettingScope.CLIENT, listenPort.scope)
        assertEquals(OptionsCategory.PRIVACY, listenPort.canonicalHome)
        assertEquals(SettingControl.TEXT, listenPort.control)
        assertNotNull(SettingsRegistry.definition("artwork.showArtwork"))
        assertNull(SettingsRegistry.definition("artwork.unknown"))
    }

    @Test fun pageComposesKnownSettingsInDeclaredOrder() {
        val page = SettingsRegistry.pages.single { it.category == OptionsCategory.ARTWORK }
        assertEquals(OptionsCategory.ARTWORK, page.category)
        assertEquals(
            listOf("artwork.automaticLookup", "artwork.showArtwork", "artwork.downloadArtwork"),
            SettingsRegistry.pageSettings(page).map { it.id }
        )
        val seeding = SettingsRegistry.pages.single { it.category == OptionsCategory.SEEDING }
        val countSlow = SettingsRegistry.pageSettings(seeding).single { it.id == "queue.localCountSlow" }
        assertEquals(SettingScope.CLIENT, countSlow.scope)
        assertEquals(SettingControl.CHOICE, countSlow.control)
        val privacy = SettingsRegistry.pages.single { it.category == OptionsCategory.PRIVACY }
        assertEquals(listOf("network.remoteRefresh", "network.localDht", "network.localAnonymousMode", "network.localTrackerPolicy", "network.localPeerExchange", "network.localPeerTransports", "network.localWebSeedLimit", "network.localListenPort", "network.localVpnRequired"), SettingsRegistry.pageSettings(privacy).map { it.id })
    }

    @Test fun everyNativeTuningNameOpensItsExistingClientEditor() {
        val queue = SettingsRegistry.queueTuning
        val peers = SettingsRegistry.peerTuning
        val tuning = queue + peers
        assertEquals(38, tuning.size)
        assertEquals(38, tuning.flatMap { it.searchAliases }.distinct().size)
        assertEquals(29, tuning.count { it.control == SettingControl.TEXT })
        for (field in tuning) {
            assertEquals(SettingScope.CLIENT, field.scope)
            assertEquals(OptionsCategory.SEEDING, field.canonicalHome)
            assertEquals(field, SettingsRegistry.definition(field.id))
            val key = field.searchAliases.single()
            val expected = if (field in queue) LocalOptionsShortcut.QUEUE_ACTIVITY else LocalOptionsShortcut.CONNECTION_PRESET
            assertEquals(key, expected, localOptionsRoutes(" ${key.uppercase()} ").first())
        }
        assertEquals(LocalOptionsShortcut.QUEUE_ACTIVITY, localOptionsRoutes("dont_count_slow_torrents").first())
    }

    @Test fun everyRegisteredSettingIsBoundOnceToTheStoreThatOwnsIt() {
        val bound = DevicePreferences.all.flatMap { listOfNotNull(it.setting, it.includes) }
        // The language has a store of its own, and its packs are files, so a settings file cannot carry the choice.
        assertEquals(SettingsRegistry.descriptors.toSet() - SettingsRegistry.language, bound.toSet())
        assertEquals(bound.size, bound.toSet().size)
    }

    @Test fun reusedDefinitionHasNoIndependentValueOrPersistence() {
        val descriptor = SettingsRegistry.definition("artwork.showArtwork")!!
        assertEquals(SettingControl.SWITCH, descriptor.control)
        // The descriptor has no state/store accessor: existing media controller retains ownership.
        assertEquals("Show artwork", descriptor.label)
    }

    /** O150: a remote client's settings are registered from the definitions their editors use. */
    @Test fun everyClientSettingHasOneTypedDefinitionAndNoValueOfItsOwn() {
        val all = SettingsRegistry.clientSettings
        assertEquals(all.size, all.map { it.descriptor.id }.distinct().size)
        assertTrue(all.none { it.section == PortableNativeSettings.Client.LOCAL_QUEUE })
        for (section in PortableNativeSettings.Client.entries - PortableNativeSettings.Client.LOCAL_QUEUE)
            assertTrue(section.wire, all.filter { it.section == section }.map { it.key }.containsAll(PortableNativeSettings.labels(section).keys))
        all.forEach { assertEquals(it.descriptor, SettingsRegistry.definition(it.descriptor.id)) }
        val limit = all.single { it.descriptor.id == "client.qbittorrentQueue.downloads" }
        assertEquals(setOf("max_active_downloads"), limit.descriptor.searchAliases)
        val mine = mapOf(limit.section to mapOf("downloads" to 3L))
        assertEquals(3L, limit.value(mine))
        assertEquals("3 slots", limit.describe(3))
        assertEquals("another client's reading never answers for this one", null,
            limit.value(mapOf(PortableNativeSettings.Client.DELUGE_QUEUE to mapOf("downloads" to 3L))))
        assertEquals(null, limit.value(mapOf(limit.section to mapOf("downloads" to -40L))))
    }

    /** O121/O150: a remote setting names the control and owner that its editor really has. */
    @Test fun clientSettingsNameTheirRealControlAndScope() {
        fun setting(id: String) = requireNotNull(SettingsRegistry.definition("client.$id")) { id }
        assertEquals(SettingControl.SWITCH, setting("qbittorrentQueue.queueing").control)
        assertEquals(SettingControl.TEXT, setting("qbittorrentQueue.downloads").control)
        assertEquals(SettingControl.SWITCH, setting("transmissionNetwork.dht").control)
        assertEquals(SettingControl.CHOICE, setting("transmissionSchedule.days").control)
        assertEquals(SettingControl.CHOICE, setting("aria2.fileAllocation").control)
        assertEquals(SettingControl.TEXT, setting("aria2.split").control)
        assertEquals(SettingControl.CHOICE, setting("biglybt.encryption").control)
        assertEquals(SettingControl.REPORTED, setting("biglybt.peerLimitGlobal").control)
        assertEquals(SettingControl.CHOICE, setting("transmissionTransfer.bandwidthPriority").control)
        val clients = SettingsRegistry.clientSettings
        assertTrue(clients.filter { it.section.wire.endsWith("-transfer") }.all { it.descriptor.scope == SettingScope.TRANSFER })
        assertTrue(clients.filterNot { it.section.wire.endsWith("-transfer") }.all { it.descriptor.scope == SettingScope.CLIENT })
        // A choice or switch accepts only values with a name of their own.
        for (it in clients.filter { it.descriptor.control == SettingControl.SWITCH && it.describe(1) != null }) {
            assertTrue(it.descriptor.id, it.describe(0) != it.describe(1) && !it.accepts(2) && !it.accepts(-1))
        }
        assertEquals("max_active_downloads", ClientSettings.destination(" max_active_downloads "))
        assertEquals("a client's name is not one of its settings", null, ClientSettings.destination("my seedbox"))
    }
}
