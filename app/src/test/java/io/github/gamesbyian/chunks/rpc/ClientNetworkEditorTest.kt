package io.github.gamesbyian.chunks.rpc

import org.junit.Assert.*
import org.junit.Test

/** Network edit rules; native wire shapes and exact restore are covered by real-daemon interop. */
class ClientNetworkEditorTest {
    private val transmission = NativeNetwork(51413, NativeNetwork.Encryption.PREFERRED, false, true, false, false,
        NativeNetwork.Limit(true, 200), NativeNetwork.Limit(true, 50), unlimitedPeersExpressible = false)
    private val qbittorrent = transmission.copy(peersPerTorrent = NativeNetwork.Limit(false, -1), unlimitedPeersExpressible = true)

    @Test fun switchesTakeOnlyOnOrOffAndLimitsTakeOnlyCounts() {
        assertNull(ClientNetworkEditor.representable(transmission, NetworkField.DHT, NetworkTarget.Switch(true)))
        assertNotNull(ClientNetworkEditor.representable(transmission, NetworkField.DHT, NetworkTarget.Count(3)))
        assertNotNull(ClientNetworkEditor.representable(transmission, NetworkField.PEERS_GLOBAL, NetworkTarget.Switch(true)))
        assertNotNull(ClientNetworkEditor.representable(transmission, NetworkField.PEERS_GLOBAL, NetworkTarget.Count(0)))
        assertNotNull(ClientNetworkEditor.representable(transmission, NetworkField.PEERS_GLOBAL,
            NetworkTarget.Count(ClientNetworkEditor.MAX_PEERS + 1)))
    }

    @Test fun unlimitedPeersOnlyWhereTheClientCanExpressIt() {
        assertNotNull(ClientNetworkEditor.representable(transmission, NetworkField.PEERS_GLOBAL, NetworkTarget.Unlimited))
        assertNull(ClientNetworkEditor.representable(qbittorrent, NetworkField.PEERS_GLOBAL, NetworkTarget.Unlimited))
        assertTrue(ClientNetworkEditor.satisfies(qbittorrent, NetworkField.PEERS_PER_TORRENT, NetworkTarget.Unlimited))
    }

    @Test fun anyOtherChangeIncludingPortOrEncryptionIsNotVerified() {
        val after = transmission.copy(dht = true)
        assertTrue(ClientNetworkEditor.unchangedExcept(transmission, after, NetworkField.DHT))
        assertFalse(ClientNetworkEditor.unchangedExcept(transmission, after.copy(pex = false), NetworkField.DHT))
        assertFalse(ClientNetworkEditor.unchangedExcept(transmission, after.copy(listenPort = 6881), NetworkField.DHT))
        assertFalse(ClientNetworkEditor.unchangedExcept(transmission,
            after.copy(encryption = NativeNetwork.Encryption.REQUIRED), NetworkField.DHT))
    }
}
