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

    @Test fun onlyChangedExpressibleValuesReachReview() {
        assertNull(PortableNetworkSettings.review(fixed, "peers_global", -1))
        assertNull(PortableNetworkSettings.review(fixed, "peers_global", 500))
        assertNull(PortableNetworkSettings.review(fixed, "peers_global", 65536))
        assertNull(PortableNetworkSettings.review(fixed, "upload_slots_global", 1))
        assertNull(PortableNetworkSettings.review(fixed, "pex", 1))
        val network = fixed.copy(unlimitedPeersExpressible = true, uploadSlotsGlobal = NativeNetwork.Limit(false, -1))
        for (client in listOf(Client.QBITTORRENT_NETWORK, Client.DELUGE_NETWORK)) {
            val values = PortableNetworkSettings.capture(client, network)
            assertEquals(-1L, values.getValue("upload_slots_global"))
            assertEquals(values, PortableNativeSettings.parse(client, PortableNativeSettings.export(client, values)))
        }
        assertEquals(NetworkField.PEERS_GLOBAL to NetworkTarget.Unlimited,
            PortableNetworkSettings.review(network, "peers_global", -1))
    }
}
