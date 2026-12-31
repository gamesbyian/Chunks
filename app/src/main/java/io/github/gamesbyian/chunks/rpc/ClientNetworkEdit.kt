package io.github.gamesbyian.chunks.rpc

import io.github.gamesbyian.chunks.model.TransferActionKind
import io.github.gamesbyian.chunks.l10n.tr

/**
 * Client-wide network and peer settings. Each value is null where the client has none. Listen
 * port and encryption are shown only: [PeerBindingEditor] changes them with their own review.
 */
internal data class NativeNetwork(
    val listenPort: Long?,
    val encryption: Encryption?,
    val dht: Boolean?,
    val pex: Boolean?,
    val lsd: Boolean?,
    val portForwarding: Boolean?,
    val peersGlobal: Limit?,
    val peersPerTorrent: Limit?,
    /** Whether the client encodes unlimited peers (-1 on qBittorrent and Deluge; Transmission cannot). */
    val unlimitedPeersExpressible: Boolean,
    val randomPortOnRestart: Boolean? = null,
    /** O064 upload slots; null where the client has no RPC setting. */
    val uploadSlotsGlobal: Limit? = null,
    val uploadSlotsPerTorrent: Limit? = null,
    val transferDefaults: Boolean = false,
    val downloadSlotsPerTorrent: Limit? = null,
    /** rTorrent only. -1 retains the normal per-job limit. */
    val seedPeerLimit: Long? = null,
    val seedPeerMinimum: Long? = null,
    val normalMinimum: Limit? = null,
    val seedInheritsMinimum: Boolean = false,
    val minimumUploadSlots: Limit? = null,
    val minimumDownloadSlots: Limit? = null,
    val attemptsPerSecond: Limit? = null,
    val globalUploadCeiling: Limit? = null,
    val globalDownloadCeiling: Limit? = null,
    /** rTorrent re-applies both bandwidth limits when changing either global slot ceiling. */
    val slotRatesKiB: Pair<Long, Long>? = null
) {
    /** A limit that is not limited is unlimited; [count] keeps the native value. */
    data class Limit(val limited: Boolean, val count: Long)
    enum class Encryption { PREFERRED, REQUIRED, ALLOWED, DISABLED, UNKNOWN }
}

internal enum class NetworkField { DHT, PEX, LSD, PORT_FORWARDING, PEERS_GLOBAL, PEERS_PER_TORRENT,
    UPLOAD_SLOTS_GLOBAL, UPLOAD_SLOTS_PER_TORRENT, DOWNLOAD_SLOTS_PER_TORRENT, SEED_PEERS, NORMAL_MINIMUM, SEED_MINIMUM,
    MIN_UPLOAD_SLOTS, MIN_DOWNLOAD_SLOTS, ATTEMPTS_PER_SECOND, GLOBAL_UPLOAD_CEILING, GLOBAL_DOWNLOAD_CEILING;

    val globalCeiling get() = this == GLOBAL_UPLOAD_CEILING || this == GLOBAL_DOWNLOAD_CEILING

    val slotMinimum get() = this == MIN_UPLOAD_SLOTS || this == MIN_DOWNLOAD_SLOTS

    val canInherit get() = this == SEED_PEERS || this == SEED_MINIMUM
}

internal sealed interface NetworkTarget {
    data class Switch(val on: Boolean) : NetworkTarget
    data object Inherit : NetworkTarget
    data object Unlimited : NetworkTarget
    data class Count(val count: Long) : NetworkTarget
}

/** Client-wide network edits through the shared [ClientSettingEdit] workflow. */
internal class ClientNetworkEditor(
    private val client: TorrentClient,
    readbackAttempts: Int = 6,
    readbackDelayMillis: Long = 500
) {
    private val edit = ClientSettingEdit(object : ClientSettingFamily<NativeNetwork, NetworkField, NetworkTarget> {
        override suspend fun read() = client.nativeNetwork()
        override suspend fun write(reviewed: NativeNetwork, field: NetworkField, target: NetworkTarget) =
            client.setNativeNetwork(reviewed, field, target)
        override fun representable(reviewed: NativeNetwork, field: NetworkField, target: NetworkTarget) =
            Companion.representable(reviewed, field, target)
        override fun satisfies(observed: NativeNetwork, field: NetworkField, target: NetworkTarget) =
            Companion.satisfies(observed, field, target)
        override fun unchangedExcept(reviewed: NativeNetwork, observed: NativeNetwork, field: NetworkField) =
            Companion.unchangedExcept(reviewed, observed, field)
    }, readbackAttempts, readbackDelayMillis, ClientSettingRecord(TransferActionKind.CLIENT_CONNECTION) { client.actionEnvironment })

    suspend fun apply(reviewed: NativeNetwork, field: NetworkField, target: NetworkTarget): SettingEditOutcome<NativeNetwork> =
        edit.apply(reviewed, field, target)

    companion object {
        const val MAX_PEERS = 65_535L

        fun switchOf(network: NativeNetwork, field: NetworkField): Boolean? = when (field) {
            NetworkField.DHT -> network.dht
            NetworkField.PEX -> network.pex
            NetworkField.LSD -> network.lsd
            NetworkField.PORT_FORWARDING -> network.portForwarding
            else -> null
        }

        fun limitOf(network: NativeNetwork, field: NetworkField): NativeNetwork.Limit? = when (field) {
            NetworkField.ATTEMPTS_PER_SECOND -> network.attemptsPerSecond
            NetworkField.GLOBAL_UPLOAD_CEILING -> network.globalUploadCeiling
            NetworkField.GLOBAL_DOWNLOAD_CEILING -> network.globalDownloadCeiling
            NetworkField.MIN_UPLOAD_SLOTS -> network.minimumUploadSlots
            NetworkField.MIN_DOWNLOAD_SLOTS -> network.minimumDownloadSlots
            NetworkField.NORMAL_MINIMUM -> network.normalMinimum
            NetworkField.PEERS_GLOBAL -> network.peersGlobal
            NetworkField.PEERS_PER_TORRENT -> network.peersPerTorrent
            NetworkField.UPLOAD_SLOTS_GLOBAL -> network.uploadSlotsGlobal
            NetworkField.UPLOAD_SLOTS_PER_TORRENT -> network.uploadSlotsPerTorrent
            NetworkField.DOWNLOAD_SLOTS_PER_TORRENT -> network.downloadSlotsPerTorrent
            else -> null
        }

        fun countUnit(field: NetworkField) = when (field) {
            NetworkField.GLOBAL_UPLOAD_CEILING, NetworkField.MIN_UPLOAD_SLOTS, NetworkField.UPLOAD_SLOTS_GLOBAL, NetworkField.UPLOAD_SLOTS_PER_TORRENT -> tr("rpc.client_network_edit.upload_slots",
                "upload slots")
            NetworkField.GLOBAL_DOWNLOAD_CEILING, NetworkField.MIN_DOWNLOAD_SLOTS, NetworkField.DOWNLOAD_SLOTS_PER_TORRENT -> tr("rpc.client_network_edit.download_slots",
                "download slots")
            NetworkField.ATTEMPTS_PER_SECOND -> tr("rpc.client_network_edit.attempts_s", "attempts/s")
            else -> tr("common.peers", "peers")
        }

        fun seedMaximum(network: NativeNetwork): Long? = when (network.seedPeerLimit) {
            -1L -> network.peersPerTorrent?.count
            else -> network.seedPeerLimit
        }

        fun present(network: NativeNetwork, field: NetworkField) =
            when (field) {
                NetworkField.MIN_UPLOAD_SLOTS -> network.transferDefaults && network.minimumUploadSlots != null &&
                    network.uploadSlotsPerTorrent != null
                NetworkField.MIN_DOWNLOAD_SLOTS -> network.transferDefaults && network.minimumDownloadSlots != null &&
                    network.downloadSlotsPerTorrent != null
                NetworkField.SEED_PEERS -> network.transferDefaults && network.seedPeerMinimum != null && network.seedPeerLimit != null
                NetworkField.SEED_MINIMUM -> network.transferDefaults && network.normalMinimum != null &&
                    (network.seedPeerMinimum ?: 0) > 0 && seedMaximum(network) != null
                NetworkField.NORMAL_MINIMUM -> network.transferDefaults && network.normalMinimum != null &&
                    network.seedPeerMinimum != null && network.seedPeerLimit != null
                else -> switchOf(network, field) != null || limitOf(network, field) != null
            }

        /** The lowest number [field] can take while the client's own minimums stay as they are. */
        fun lowest(network: NativeNetwork, field: NetworkField): Long = when {
            !network.transferDefaults -> 1L
            field == NetworkField.PEERS_PER_TORRENT -> maxOf(network.normalMinimum?.count ?: 0L,
                if (network.seedPeerLimit == -1L) network.seedPeerMinimum ?: 0L else 0L)
            field == NetworkField.UPLOAD_SLOTS_PER_TORRENT -> network.minimumUploadSlots?.count ?: 0L
            field == NetworkField.DOWNLOAD_SLOTS_PER_TORRENT -> network.minimumDownloadSlots?.count ?: 0L
            else -> 1L
        }.coerceAtLeast(1L)

        fun representable(reviewed: NativeNetwork, field: NetworkField, target: NetworkTarget): String? {
            if (!present(reviewed, field)) return tr("rpc.client_network_edit.this_client_has_no_such_network_setting",
                "This client has no such network setting")
            if (field.globalCeiling)
                return if (reviewed.transferDefaults && reviewed.slotRatesKiB != null &&
                    target is NetworkTarget.Count && target.count in 0..MAX_PEERS) null
                    else tr("rpc.client_network_edit.choose_0_to_slots_after_checking_both",
                        "Choose 0 to {maxPEERS} slots after checking both bandwidth limits",
                        MAX_PEERS)
            if (field == NetworkField.ATTEMPTS_PER_SECOND)
                return if (target is NetworkTarget.Count && target.count in 1L..100L) null
                    else tr("rpc.client_network_edit.choose_1_to_100_outgoing_attempts_per", "Choose 1 to 100 outgoing attempts per second")
            val isSwitch = switchOf(reviewed, field) != null
            return when (target) {
                NetworkTarget.Inherit -> when {
                    !field.canInherit -> tr("rpc.client_network_edit.only_seed_peers_can_inherit", "Only seed peers can inherit")
                    field == NetworkField.SEED_MINIMUM ->
                        if (requireNotNull(reviewed.normalMinimum).count > requireNotNull(seedMaximum(reviewed)))
                            tr("rpc.client_network_edit.lower_the_normal_minimum_or_raise_the",
                                "Lower the normal minimum or raise the seed limit first") else null
                    (reviewed.peersPerTorrent?.count ?: 0) < requireNotNull(reviewed.seedPeerMinimum) ->
                        tr("rpc.client_network_edit.raise_the_normal_limit_to_cover_the",
                            "Raise the normal limit to cover the seed minimum first")
                    else -> null
                }
                is NetworkTarget.Switch -> if (isSwitch) null else tr("rpc.client_network_edit.choose_a_number_for_a_peer_limit",
                    "Choose a number for a peer limit")
                NetworkTarget.Unlimited -> if (isSwitch) tr("common.choose_on_or_off", "Choose on or off")
                    else if (reviewed.unlimitedPeersExpressible) null else tr("rpc.client_network_edit.this_client_needs_a_peer_limit",
                        "This client needs a peer limit")
                is NetworkTarget.Count -> if (isSwitch) tr("common.choose_on_or_off", "Choose on or off")
                    else if (field.slotMinimum) {
                        val maximum = if (field == NetworkField.MIN_UPLOAD_SLOTS) reviewed.uploadSlotsPerTorrent
                            else reviewed.downloadSlotsPerTorrent
                        val cap = requireNotNull(maximum).count.coerceAtMost(MAX_PEERS)
                        if (target.count in 0..cap) null else tr("rpc.client_network_edit.choose_between_0_and",
                            "Choose between 0 and {cap} {countUnit}",
                            cap, countUnit(field))
                    }
                    else if ((field == NetworkField.UPLOAD_SLOTS_PER_TORRENT || field == NetworkField.DOWNLOAD_SLOTS_PER_TORRENT) &&
                        target.count in 1 until lowest(reviewed, field))
                        tr("rpc.client_network_edit.lower_the_matching_slot_minimum_first", "Lower the matching slot minimum first")
                    else if (field == NetworkField.SEED_MINIMUM && target.count > requireNotNull(seedMaximum(reviewed)))
                        tr("rpc.client_network_edit.choose_a_minimum_within_the_seed_limit", "Choose a minimum within the seed limit")
                    else if (field == NetworkField.NORMAL_MINIMUM &&
                        (target.count > (reviewed.peersPerTorrent?.count ?: 0L) ||
                            reviewed.seedInheritsMinimum && reviewed.seedPeerLimit != -1L &&
                            target.count > (reviewed.seedPeerLimit ?: 0L))) tr("rpc.client_network_edit.choose_a_minimum_within_both_applicable_limits",
                                "Choose a minimum within both applicable limits")
                    else if (field == NetworkField.PEERS_PER_TORRENT && target.count in 1 until lowest(reviewed, field))
                        tr("rpc.client_network_edit.lower_the_applicable_minimum_first", "Lower the applicable minimum first")
                    else if (field == NetworkField.SEED_PEERS && target.count < requireNotNull(reviewed.seedPeerMinimum))
                        tr("rpc.client_network_edit.choose_at_least_the_configured_minimum", "Choose at least the configured minimum")
                    else if (target.count !in 1..MAX_PEERS) tr("rpc.client_network_edit.choose_between_1_and",
                        "Choose between 1 and {maxPEERS} {countUnit}",
                        MAX_PEERS, countUnit(field)) else null
            }
        }

        fun satisfies(observed: NativeNetwork, field: NetworkField, target: NetworkTarget): Boolean = when (target) {
            is NetworkTarget.Switch -> switchOf(observed, field) == target.on
            NetworkTarget.Inherit -> when (field) {
                NetworkField.SEED_PEERS -> observed.seedPeerLimit == -1L
                NetworkField.SEED_MINIMUM -> observed.seedInheritsMinimum && observed.normalMinimum != null &&
                    observed.seedPeerMinimum == observed.normalMinimum.count
                else -> false
            }
            NetworkTarget.Unlimited -> limitOf(observed, field)?.limited == false
            is NetworkTarget.Count -> if (field == NetworkField.SEED_PEERS) observed.seedPeerLimit == target.count
                else if (field == NetworkField.SEED_MINIMUM) !observed.seedInheritsMinimum && observed.seedPeerMinimum == target.count
                else limitOf(observed, field)?.let { it.limited && it.count == target.count } == true
        }

        fun unchangedExcept(reviewed: NativeNetwork, observed: NativeNetwork, field: NetworkField): Boolean =
            observed.transferDefaults == reviewed.transferDefaults && observed.slotRatesKiB == reviewed.slotRatesKiB &&
                (field == NetworkField.SEED_MINIMUM ||
                    observed.seedInheritsMinimum == reviewed.seedInheritsMinimum &&
                    observed.seedPeerMinimum == (if (field == NetworkField.NORMAL_MINIMUM && reviewed.seedInheritsMinimum)
                        observed.normalMinimum?.count else reviewed.seedPeerMinimum)) &&
                (field == NetworkField.SEED_PEERS || observed.seedPeerLimit == reviewed.seedPeerLimit) &&
                observed.listenPort == reviewed.listenPort && observed.randomPortOnRestart == reviewed.randomPortOnRestart &&
                observed.encryption == reviewed.encryption &&
                NetworkField.entries.filter { it != field }.all {
                    switchOf(observed, it) == switchOf(reviewed, it) && limitOf(observed, it) == limitOf(reviewed, it)
                } &&
                (present(observed, field) == present(reviewed, field))
    }
}
