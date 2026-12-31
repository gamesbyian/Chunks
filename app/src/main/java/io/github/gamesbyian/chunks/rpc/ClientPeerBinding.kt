package io.github.gamesbyian.chunks.rpc

import io.github.gamesbyian.chunks.model.TransferActionKind
import io.github.gamesbyian.chunks.l10n.tr

/**
 * O041: where a client listens for peers, which network its peer traffic uses, and its encryption rule. None of these
 * is the address Chunks itself uses to reach the client. A null value is one the client does not have.
 */
internal data class ClientPeerBinding(
    /** First and last port the client listens on. Most clients have one port. */
    val ports: LongRange,
    /** Deluge: a random port replaces [ports] now. Transmission: at its next start. */
    val random: Boolean?, val randomIsNow: Boolean,
    val encryption: NativeNetwork.Encryption,
    /** The encryption rules this client can be given. */
    val encryptions: List<NativeNetwork.Encryption>,
    /** Interface name or address used for incoming peers. Empty means every one. */
    val listenOn: String? = null,
    /** Interface name or address used for connections the client makes. Empty means the system decides. */
    val connectFrom: String? = null,
    /** qBittorrent: one interface for all peer traffic, and optionally one of its addresses. Empty means every one. */
    val network: String? = null,
    val address: String? = null,
    /** rTorrent: one IPv4 address for all peer traffic, in and out, kept only until it restarts. Empty means every one. */
    val everyPeerOn: String? = null
) {
    /** What the server has now. This changes by itself, so it is not part of a review. */
    var networks: List<Choice> = emptyList()
        private set
    var addresses: List<String> = emptyList()
        private set
    /** The port that is really open for peers, 0 when none is, or null when the client does not say. */
    var openPort: Long? = null
        private set
    fun now(networks: List<Choice> = emptyList(), addresses: List<String> = emptyList(), openPort: Long? = null) =
        also { it.networks = networks; it.addresses = addresses; it.openPort = openPort }

    data class Choice(val name: String, val value: String)
}

internal enum class PeerBindingField { PORT, RANDOM, ENCRYPTION, LISTEN_ON, CONNECT_FROM, NETWORK, ADDRESS, EVERY_PEER }

internal sealed interface PeerBindingTarget {
    data class Port(val port: Long) : PeerBindingTarget
    data class Switch(val on: Boolean) : PeerBindingTarget
    data class Rule(val encryption: NativeNetwork.Encryption) : PeerBindingTarget
    /** An interface name or address; empty removes the restriction. */
    data class Place(val value: String) : PeerBindingTarget
}

internal interface PeerBindingClient : TorrentClient {
    /** Null when the client does not report these settings. */
    suspend fun peerBinding(): ClientPeerBinding?
    suspend fun setPeerBinding(field: PeerBindingField, target: PeerBindingTarget)
}

/** One reviewed change at a time through the shared [ClientSettingEdit] workflow. */
internal class PeerBindingEditor(private val client: PeerBindingClient, readbackAttempts: Int = 6, readbackDelayMillis: Long = 500) {
    suspend fun read() = client.peerBinding()

    private val edit = ClientSettingEdit(object : ClientSettingFamily<ClientPeerBinding, PeerBindingField, PeerBindingTarget> {
        override suspend fun read() = client.peerBinding()
        override suspend fun write(reviewed: ClientPeerBinding, field: PeerBindingField, target: PeerBindingTarget) =
            client.setPeerBinding(field, target)
        override fun representable(reviewed: ClientPeerBinding, field: PeerBindingField, target: PeerBindingTarget) =
            Companion.representable(reviewed, field, target)
        override fun satisfies(observed: ClientPeerBinding, field: PeerBindingField, target: PeerBindingTarget): Boolean = when (field) {
            PeerBindingField.PORT -> (target as? PeerBindingTarget.Port)?.port.let { it != null && observed.ports == it..it }
            PeerBindingField.RANDOM -> observed.random != null && observed.random == (target as? PeerBindingTarget.Switch)?.on
            PeerBindingField.ENCRYPTION -> observed.encryption == (target as? PeerBindingTarget.Rule)?.encryption
            else -> place(observed, field).let { it != null && it == (target as? PeerBindingTarget.Place)?.value }
        }
        override fun unchangedExcept(reviewed: ClientPeerBinding, observed: ClientPeerBinding, field: PeerBindingField) = observed == when (field) {
            PeerBindingField.PORT -> reviewed.copy(ports = observed.ports)
            PeerBindingField.RANDOM -> reviewed.copy(random = observed.random)
            PeerBindingField.ENCRYPTION -> reviewed.copy(encryption = observed.encryption)
            PeerBindingField.LISTEN_ON -> reviewed.copy(listenOn = observed.listenOn)
            PeerBindingField.CONNECT_FROM -> reviewed.copy(connectFrom = observed.connectFrom)
            PeerBindingField.NETWORK -> reviewed.copy(network = observed.network)
            PeerBindingField.ADDRESS -> reviewed.copy(address = observed.address)
            PeerBindingField.EVERY_PEER -> reviewed.copy(everyPeerOn = observed.everyPeerOn)
        }
    }, readbackAttempts, readbackDelayMillis, ClientSettingRecord(TransferActionKind.CLIENT_CONNECTION) { client.actionEnvironment })

    suspend fun apply(reviewed: ClientPeerBinding, field: PeerBindingField, target: PeerBindingTarget): SettingEditOutcome<ClientPeerBinding> =
        edit.apply(reviewed, field, target)

    companion object {
        val PORTS = 1024L..65_535L

        private fun ipv4(value: String) = value != "0.0.0.0" && value.split('.').let { parts ->
            parts.size == 4 && parts.all { part -> part.toIntOrNull()?.let { it in 0..255 && it.toString() == part } == true }
        }

        fun place(binding: ClientPeerBinding, field: PeerBindingField): String? = when (field) {
            PeerBindingField.LISTEN_ON -> binding.listenOn
            PeerBindingField.CONNECT_FROM -> binding.connectFrom
            PeerBindingField.NETWORK -> binding.network
            PeerBindingField.ADDRESS -> binding.address
            PeerBindingField.EVERY_PEER -> binding.everyPeerOn
            else -> null
        }

        fun representable(reviewed: ClientPeerBinding, field: PeerBindingField, target: PeerBindingTarget): String? = when (field) {
            PeerBindingField.PORT -> when {
                (target as? PeerBindingTarget.Port)?.port !in PORTS -> tr("rpc.client_peer_binding.enter_a_port_from_to",
                    "Enter a port from {portsFirst} to {portsLast}",
                    PORTS.first, PORTS.last)
                reviewed.random == true && reviewed.randomIsNow -> tr("rpc.client_peer_binding.turn_the_random_port_off_first",
                    "Turn the random port off first")
                else -> null
            }
            PeerBindingField.RANDOM -> if (target is PeerBindingTarget.Switch && reviewed.random != null) null else tr("common.this_client_has_no_such_switch",
                "This client has no such switch")
            PeerBindingField.ENCRYPTION ->
                if ((target as? PeerBindingTarget.Rule)?.encryption in reviewed.encryptions) null else tr("rpc.client_peer_binding.this_client_has_no_such_rule",
                    "This client has no such rule")
            else -> (target as? PeerBindingTarget.Place)?.value.let { value -> when {
                value == null || place(reviewed, field) == null -> tr("rpc.client_peer_binding.this_client_cannot_be_told_which_network",
                    "This client cannot be told which network to use")
                value.isEmpty() -> null
                field == PeerBindingField.NETWORK && reviewed.networks.none { it.value == value } -> tr("rpc.client_peer_binding.choose_a_network_that_the_clients_device",
                    "Choose a network that the client's device has now")
                field == PeerBindingField.NETWORK && !reviewed.address.isNullOrEmpty() -> tr("rpc.client_peer_binding.set_the_address_back_to_every_address",
                    "Set the address back to every address first")
                field == PeerBindingField.ADDRESS && value !in reviewed.addresses -> tr("rpc.client_peer_binding.choose_an_address_that_the_clients_device",
                    "Choose an address that the client's device has now")
                field == PeerBindingField.EVERY_PEER && !ipv4(value) -> tr("rpc.client_peer_binding.enter_one_ipv4_address_of_the_clients",
                    "Enter one IPv4 address of the client's device, such as 10.8.0.2")
                value.length > 64 || value.any { it.isISOControl() || it.isWhitespace() || it == ',' || it == '/' } ->
                    tr("rpc.client_peer_binding.enter_one_interface_name_or_address", "Enter one interface name or address")
                // Deluge adds ":port" itself, so an unbracketed IPv6 address would be read as something else.
                field == PeerBindingField.LISTEN_ON && ':' in value && !(value.startsWith("[") && value.endsWith("]")) ->
                    tr("rpc.client_peer_binding.put_an_ipv6_address_in_square_brackets", "Put an IPv6 address in square brackets")
                else -> null
            } }
        }
    }
}
