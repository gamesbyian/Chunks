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
        assertEquals(listOf("network.localTrackerPolicy", "network.localPeerExchange", "network.localPeerTransports", "network.localWebSeedLimit", "network.localListenPort"), SettingsRegistry.pageSettings(privacy).map { it.id })
    }

    @Test fun reusedDefinitionHasNoIndependentValueOrPersistence() {
        val descriptor = SettingsRegistry.definition("artwork.showArtwork")!!
        assertEquals(SettingControl.SWITCH, descriptor.control)
        // The descriptor has no state/store accessor: existing media controller retains ownership.
        assertEquals("Show artwork", descriptor.label)
    }
}
