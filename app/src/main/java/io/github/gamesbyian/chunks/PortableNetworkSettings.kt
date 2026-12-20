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
    private val limits = peers + listOf(NetworkField.UPLOAD_SLOTS_GLOBAL, NetworkField.UPLOAD_SLOTS_PER_TORRENT,
        NetworkField.ATTEMPTS_PER_SECOND)
    fun fields(client: Client) = when (client) {
        Client.RTORRENT_NETWORK -> listOf(NetworkField.PEERS_PER_TORRENT, NetworkField.NORMAL_MINIMUM,
            NetworkField.UPLOAD_SLOTS_PER_TORRENT, NetworkField.DOWNLOAD_SLOTS_PER_TORRENT, NetworkField.SEED_PEERS, NetworkField.SEED_MINIMUM,
            NetworkField.MIN_UPLOAD_SLOTS, NetworkField.MIN_DOWNLOAD_SLOTS,
            NetworkField.GLOBAL_UPLOAD_CEILING, NetworkField.GLOBAL_DOWNLOAD_CEILING)
        Client.TRANSMISSION_NETWORK -> peers
        Client.QBITTORRENT_NETWORK, Client.DELUGE_NETWORK -> limits
        else -> emptyList()
    }

    fun capture(client: Client, network: NativeNetwork): Map<String, Long> = buildMap {
        if (client == Client.RTORRENT_NETWORK) {
            network.seedPeerLimit?.let { put("seed_peers", it) }
            if (ClientNetworkEditor.present(network, NetworkField.SEED_MINIMUM)) {
                val value = requireNotNull(network.seedPeerMinimum)
                if (network.seedInheritsMinimum) put("seed_minimum", -1L)
                else if (value > 0L) put("seed_minimum", value)
            }
        }
        for (field in fields(client)) {
            val limit = ClientNetworkEditor.limitOf(network, field) ?: continue
            put(field.name.lowercase(), if (limit.limited) limit.count else -1L)
        }
    }

    fun review(network: NativeNetwork, key: String, value: Long): Pair<NetworkField, NetworkTarget>? {
        val field = (limits + fields(Client.RTORRENT_NETWORK)).distinct().singleOrNull { it.name.lowercase() == key } ?: return null
        val target = when {
            value != -1L -> NetworkTarget.Count(value)
            field.canInherit -> NetworkTarget.Inherit
            else -> NetworkTarget.Unlimited
        }
        if (ClientNetworkEditor.representable(network, field, target) != null ||
            ClientNetworkEditor.satisfies(network, field, target)) return null
        return field to target
    }
}
