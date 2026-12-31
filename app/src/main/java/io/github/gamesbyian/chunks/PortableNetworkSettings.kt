package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.PortableNativeSettings.Client
import io.github.gamesbyian.chunks.rpc.ClientNetworkEditor
import io.github.gamesbyian.chunks.rpc.NativeNetwork
import io.github.gamesbyian.chunks.rpc.NetworkField
import io.github.gamesbyian.chunks.rpc.NetworkTarget

/** Only explicit counts cross the clipboard. Discovery and connectivity switches stay local. */
internal object PortableNetworkSettings {
    private val peers = listOf(NetworkField.PEERS_GLOBAL, NetworkField.PEERS_PER_TORRENT)
    private val limits = peers + listOf(NetworkField.UPLOAD_SLOTS_GLOBAL, NetworkField.UPLOAD_SLOTS_PER_TORRENT,
        NetworkField.ATTEMPTS_PER_SECOND)
    private val fieldsByClient = Client.entries.associateWith { client ->
        (when (client) {
            Client.RTORRENT_NETWORK -> listOf(
                NetworkField.PEERS_PER_TORRENT, NetworkField.NORMAL_MINIMUM,
                NetworkField.UPLOAD_SLOTS_PER_TORRENT, NetworkField.DOWNLOAD_SLOTS_PER_TORRENT,
                NetworkField.SEED_PEERS, NetworkField.SEED_MINIMUM, NetworkField.MIN_UPLOAD_SLOTS,
                NetworkField.MIN_DOWNLOAD_SLOTS, NetworkField.GLOBAL_UPLOAD_CEILING,
                NetworkField.GLOBAL_DOWNLOAD_CEILING
            )
            Client.TRANSMISSION_NETWORK -> peers
            Client.QBITTORRENT_NETWORK, Client.DELUGE_NETWORK -> limits
            else -> emptyList()
        }).associateBy { it.name.lowercase() }
    }

    fun fields(client: Client) = fieldsByClient.getValue(client)

    fun capture(client: Client, network: NativeNetwork): Map<String, Long> = buildMap {
        for ((key, field) in fields(client)) {
            val value = when (field) {
                NetworkField.SEED_PEERS -> network.seedPeerLimit
                NetworkField.SEED_MINIMUM -> if (!ClientNetworkEditor.present(network, field)) null
                    else if (network.seedInheritsMinimum) -1L
                    else network.seedPeerMinimum?.takeIf { it > 0L }
                else -> ClientNetworkEditor.limitOf(network, field)?.let { if (it.limited) it.count else -1L }
            }
            if (value != null) put(key, value)
        }
    }

    fun review(client: Client, network: NativeNetwork, key: String, value: Long): Pair<NetworkField, NetworkTarget>? {
        val field = fields(client)[key] ?: return null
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
