package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.PortableNativeSettings.Client
import io.github.gamesbyian.chunks.rpc.NativeNetwork
import io.github.gamesbyian.chunks.rpc.NetworkField
import io.github.gamesbyian.chunks.rpc.NetworkTarget
import org.junit.Assert.*
import org.junit.Test

class PortableNetworkSettingsTest {
    private val fixed = NativeNetwork(6881, NativeNetwork.Encryption.REQUIRED, true, true, false, false,
        NativeNetwork.Limit(true, 500), NativeNetwork.Limit(true, 100), false)

    @Test fun attemptRateIsAnOptionalPositiveRateSeparateFromPeerCapacity() {
        val target = fixed.copy(unlimitedPeersExpressible = true, attemptsPerSecond = NativeNetwork.Limit(true, 30))
        val key = "attempts_per_second"
        assertNull(PortableNetworkSettings.review(Client.TRANSMISSION_NETWORK, target, key, 17))
        for (client in listOf(Client.QBITTORRENT_NETWORK, Client.DELUGE_NETWORK)) {
            val values = PortableNetworkSettings.capture(client, target)
            assertEquals(30L, values.getValue(key))
            val text = PortableNativeSettings.export(client, values)
            assertEquals(values, PortableNativeSettings.parse(client, text))
            for (bad in listOf(-1L, 0L, 101L)) {
                assertNull(PortableNativeSettings.parse(client, text.replace("$key=30", "$key=$bad")))
                assertNull(PortableNetworkSettings.review(client, target, key, bad))
            }
            assertNull(PortableNetworkSettings.review(client, target, key, 30))
            assertNull(PortableNetworkSettings.review(client, fixed, key, 17))
            assertEquals(NetworkField.ATTEMPTS_PER_SECOND to NetworkTarget.Count(17),
                PortableNetworkSettings.review(client, target, key, 17))
        }
    }

    @Test fun globalCeilingsAreDistinctFromDefaultsAndPreserveZero() {
        val network = fixed.copy(transferDefaults = true, slotRatesKiB = 27L to 0L,
            globalUploadCeiling = NativeNetwork.Limit(true, 7), globalDownloadCeiling = NativeNetwork.Limit(true, 0))
        val client = Client.RTORRENT_NETWORK
        val values = PortableNetworkSettings.capture(client, network)
        assertEquals(7L, values.getValue("global_upload_ceiling"))
        assertEquals(0L, values.getValue("global_download_ceiling"))
        assertEquals(values, PortableNativeSettings.parse(client, PortableNativeSettings.export(client, values)))
        assertEquals(NetworkField.GLOBAL_UPLOAD_CEILING to NetworkTarget.Count(0),
            PortableNetworkSettings.review(client, network, "global_upload_ceiling", 0))
        assertNull(PortableNetworkSettings.review(client, network, "global_upload_ceiling", -1))
        assertNull(PortableNetworkSettings.review(client, network.copy(slotRatesKiB = null), "global_upload_ceiling", 0))
    }

    @Test fun onlySameKindCountsAndNoDiscoveryOrPort() {
        val client = Client.TRANSMISSION_NETWORK
        val values = PortableNetworkSettings.capture(client, fixed)
        assertEquals(mapOf("peers_global" to 500L, "peers_per_torrent" to 100L), values)
        val text = PortableNativeSettings.export(client, values)
        assertEquals(values, PortableNativeSettings.parse(client, text))
        assertNull(PortableNativeSettings.parse(Client.DELUGE_NETWORK, text))
        for (bad in listOf("dht=1", "upload_slots_global=5", "peers_global=-1", "peers_global=0")) {
            assertNull(PortableNativeSettings.parse(client, text.replace("peers_global=500", bad)))
        }
        assertEquals(mapOf("peers_per_torrent" to 100L),
            PortableNetworkSettings.capture(Client.RTORRENT_NETWORK, fixed))
    }

    @Test fun seedMinimumPreservesInheritanceEvenWhenTheCountsMatch() {
        val live = fixed.copy(transferDefaults = true, seedPeerLimit = 80, seedPeerMinimum = 50,
            normalMinimum = NativeNetwork.Limit(true, 50), seedInheritsMinimum = true)
        val client = Client.RTORRENT_NETWORK
        val key = "seed_minimum"
        val field = NetworkField.SEED_MINIMUM
        fun saved(network: NativeNetwork): Long? {
            val text = PortableNativeSettings.export(client, PortableNetworkSettings.capture(client, network))
            return PortableNativeSettings.parse(client, text)?.get(key)
        }
        val explicit = live.copy(seedInheritsMinimum = false)
        assertEquals(-1L, saved(live))
        assertEquals(50L, saved(explicit))
        assertEquals(field to NetworkTarget.Count(50), PortableNetworkSettings.review(client, live, key, 50))
        assertEquals(field to NetworkTarget.Inherit, PortableNetworkSettings.review(client, explicit, key, -1))
        assertNull(PortableNetworkSettings.review(client, live, key, 81))
        assertNull(PortableNetworkSettings.review(client, live, key, 0))
        assertNull(PortableNetworkSettings.review(client, explicit.copy(normalMinimum = NativeNetwork.Limit(true, 90)), key, -1))
        assertNull(PortableNetworkSettings.review(client, fixed, key, 37))
    }

    @Test fun normalMinimumMustFitBothApplicablePeerLimits() {
        val live = fixed.copy(transferDefaults = true, seedPeerLimit = 80, seedPeerMinimum = 50,
            normalMinimum = NativeNetwork.Limit(true, 50), seedInheritsMinimum = true)
        val client = Client.RTORRENT_NETWORK
        val text = PortableNativeSettings.export(client, PortableNetworkSettings.capture(client, live))
        assertEquals(50L, PortableNativeSettings.parse(client, text)?.get("normal_minimum"))
        assertNull(PortableNetworkSettings.review(client, live, "normal_minimum", 81))
        assertNull(PortableNetworkSettings.review(client, live, "peers_per_torrent", 49))
        assertEquals(NetworkField.NORMAL_MINIMUM to NetworkTarget.Count(81),
            PortableNetworkSettings.review(client, live.copy(seedInheritsMinimum = false), "normal_minimum", 81))
    }

    @Test fun inheritedSeedPeersNeverBecomeAnUnlimitedOrPresetRequest() {
        val client = Client.RTORRENT_NETWORK
        val seed = NetworkField.SEED_PEERS
        val live = fixed.copy(transferDefaults = true, seedPeerLimit = -1L, seedPeerMinimum = 100)
        val values = PortableNetworkSettings.capture(client, live)
        assertEquals(-1L, values["seed_peers"])
        val text = PortableNativeSettings.export(client, values)
        assertEquals(values, PortableNativeSettings.parse(client, text))
        assertNull(PortableNetworkSettings.review(client, live, "seed_peers", 99))
        assertNull(PortableNetworkSettings.review(client, fixed, "seed_peers", 151))
        assertEquals(seed to NetworkTarget.Count(151), PortableNetworkSettings.review(client, live, "seed_peers", 151))
        assertEquals(seed to NetworkTarget.Inherit,
            PortableNetworkSettings.review(client, live.copy(seedPeerLimit = 151), "seed_peers", -1))
        assertFalse(seed in io.github.gamesbyian.chunks.rpc.ClientConnectionPreset.ORDER)
    }

    @Test fun rtorrentSlotsRequireLiveSupportAndARepresentableCount() {
        val client = Client.RTORRENT_NETWORK
        val current = fixed.copy(uploadSlotsPerTorrent = NativeNetwork.Limit(true, 50), transferDefaults = true)
        val values = PortableNetworkSettings.capture(client, current)
        val downloads = current.copy(downloadSlotsPerTorrent = NativeNetwork.Limit(true, 12))
        val report = PortableNativeSettings.export(client, PortableNetworkSettings.capture(client, downloads))
        assertEquals(12L, PortableNativeSettings.parse(client, report)?.get("download_slots_per_torrent"))
        assertNull(PortableNetworkSettings.review(client, current, "download_slots_per_torrent", 7))
        assertEquals(NetworkField.DOWNLOAD_SLOTS_PER_TORRENT to NetworkTarget.Count(7),
            PortableNetworkSettings.review(client, downloads, "download_slots_per_torrent", 7))
        val floors = downloads.copy(minimumUploadSlots = NativeNetwork.Limit(true, 0),
            minimumDownloadSlots = NativeNetwork.Limit(true, 4))
        val stored = PortableNativeSettings.export(client, PortableNetworkSettings.capture(client, floors))
        assertEquals(0L, PortableNativeSettings.parse(client, stored)?.get("min_upload_slots"))
        assertEquals(4L, PortableNativeSettings.parse(client, stored)?.get("min_download_slots"))
        assertNull(PortableNetworkSettings.review(client, downloads, "min_download_slots", 3))
        assertNull(PortableNetworkSettings.review(client, floors, "download_slots_per_torrent", 3))
        assertNull(PortableNetworkSettings.review(client, floors, "min_download_slots", 13))
        assertNull(PortableNetworkSettings.review(client, floors, "min_upload_slots", -1))
        assertEquals(NetworkField.MIN_DOWNLOAD_SLOTS to NetworkTarget.Count(0),
            PortableNetworkSettings.review(client, floors, "min_download_slots", 0))
        val key = "upload_slots_per_torrent"
        assertEquals(50L, values[key])
        assertEquals(values, PortableNativeSettings.parse(client, PortableNativeSettings.export(client, values)))
        assertNull(PortableNetworkSettings.review(client, fixed, key, 7))
        assertNull(PortableNetworkSettings.review(client, current, key, -1))
        assertNull(PortableNetworkSettings.review(client, current, key, 0))
        assertEquals(NetworkField.UPLOAD_SLOTS_PER_TORRENT to NetworkTarget.Count(7),
            PortableNetworkSettings.review(client, current, key, 7))
    }

    @Test fun onlyChangedExpressibleValuesReachReview() {
        val client = Client.QBITTORRENT_NETWORK
        assertNull(PortableNetworkSettings.review(client, fixed, "peers_global", -1))
        assertNull(PortableNetworkSettings.review(client, fixed, "peers_global", 500))
        assertNull(PortableNetworkSettings.review(client, fixed, "peers_global", 65536))
        assertNull(PortableNetworkSettings.review(client, fixed, "upload_slots_global", 1))
        assertNull(PortableNetworkSettings.review(client, fixed, "pex", 1))
        val network = fixed.copy(unlimitedPeersExpressible = true, uploadSlotsGlobal = NativeNetwork.Limit(false, -1))
        for (kind in listOf(Client.QBITTORRENT_NETWORK, Client.DELUGE_NETWORK)) {
            val values = PortableNetworkSettings.capture(kind, network)
            assertEquals(-1L, values.getValue("upload_slots_global"))
            assertEquals(values, PortableNativeSettings.parse(kind, PortableNativeSettings.export(kind, values)))
        }
        assertEquals(NetworkField.PEERS_GLOBAL to NetworkTarget.Unlimited,
            PortableNetworkSettings.review(client, network, "peers_global", -1))
    }
}
