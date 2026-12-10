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

    @Test fun uploadSlotsArePresentOnlyWhereTheClientReportsThemAndKeepTheirOwnWording() {
        assertFalse(ClientNetworkEditor.present(transmission, NetworkField.UPLOAD_SLOTS_GLOBAL))
        assertNotNull(ClientNetworkEditor.representable(transmission, NetworkField.UPLOAD_SLOTS_GLOBAL, NetworkTarget.Count(4)))
        val deluge = qbittorrent.copy(uploadSlotsGlobal = NativeNetwork.Limit(true, 8),
            uploadSlotsPerTorrent = NativeNetwork.Limit(false, -1))
        assertNull(ClientNetworkEditor.representable(deluge, NetworkField.UPLOAD_SLOTS_GLOBAL, NetworkTarget.Count(4)))
        assertNull(ClientNetworkEditor.representable(deluge, NetworkField.UPLOAD_SLOTS_PER_TORRENT, NetworkTarget.Unlimited))
        assertEquals("Choose between 1 and 65535 upload slots",
            ClientNetworkEditor.representable(deluge, NetworkField.UPLOAD_SLOTS_GLOBAL, NetworkTarget.Count(0)))
        assertFalse("a peer-limit change is not an upload-slot verification", ClientNetworkEditor.unchangedExcept(
            deluge, deluge.copy(uploadSlotsGlobal = NativeNetwork.Limit(true, 9)), NetworkField.PEERS_GLOBAL))
    }
}
