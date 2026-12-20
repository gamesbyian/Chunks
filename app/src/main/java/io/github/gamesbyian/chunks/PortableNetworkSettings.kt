package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.PortableNativeSettings.Client
import io.github.gamesbyian.chunks.rpc.ClientNetworkEditor
import io.github.gamesbyian.chunks.rpc.NativeNetwork
import io.github.gamesbyian.chunks.rpc.NetworkField
import io.github.gamesbyian.chunks.rpc.NetworkTarget

/** Only explicit counts cross the clipboard. Discovery and connectivity switches stay local. */
internal object PortableNetworkSettings {
    fun client(kind: String) = when (kind) {
        "Transmission" -> Client.TRANSMISSION_NETWORK
        "qBittorrent" -> Client.QBITTORRENT_NETWORK
        "Deluge" -> Client.DELUGE_NETWORK
        "rTorrent" -> Client.RTORRENT_NETWORK
        else -> null
    }

    private val peers = listOf(NetworkField.PEERS_GLOBAL, NetworkField.PEERS_PER_TORRENT)
    private val limits = peers + listOf(NetworkField.UPLOAD_SLOTS_GLOBAL, NetworkField.UPLOAD_SLOTS_PER_TORRENT)
    fun fields(client: Client) = when (client) {
        Client.RTORRENT_NETWORK -> listOf(NetworkField.PEERS_PER_TORRENT, NetworkField.NORMAL_MINIMUM,
            NetworkField.UPLOAD_SLOTS_PER_TORRENT, NetworkField.DOWNLOAD_SLOTS_PER_TORRENT, NetworkField.SEED_PEERS)
        Client.TRANSMISSION_NETWORK -> peers
        Client.QBITTORRENT_NETWORK, Client.DELUGE_NETWORK -> limits
        else -> emptyList()
    }

    fun capture(client: Client, network: NativeNetwork): Map<String, Long> = buildMap {
        if (client == Client.RTORRENT_NETWORK) network.seedPeerLimit?.let { put("seed_peers", it) }
        for (field in fields(client)) {
            val limit = ClientNetworkEditor.limitOf(network, field) ?: continue
            put(field.name.lowercase(), if (limit.limited) limit.count else -1L)
        }
    }

    fun review(network: NativeNetwork, key: String, value: Long): Pair<NetworkField, NetworkTarget>? {
        val field = (limits + NetworkField.NORMAL_MINIMUM + NetworkField.DOWNLOAD_SLOTS_PER_TORRENT + NetworkField.SEED_PEERS).singleOrNull { it.name.lowercase() == key } ?: return null
        val target = when {
            value != -1L -> NetworkTarget.Count(value)
            field == NetworkField.SEED_PEERS -> NetworkTarget.Inherit
            else -> NetworkTarget.Unlimited
        }
        if (ClientNetworkEditor.representable(network, field, target) != null ||
            ClientNetworkEditor.satisfies(network, field, target)) return null
        return field to target
    }
}
