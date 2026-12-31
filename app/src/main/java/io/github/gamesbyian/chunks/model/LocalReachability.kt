package io.github.gamesbyian.chunks.model

import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import io.github.gamesbyian.chunks.l10n.tr

/**
 * F08.07 for Local Device: what this device's own engine can show about reachability for one exact transfer, read
 * once on the user's request. Peers that connected IN to this device are TESTED evidence that this device accepted a
 * connection on its listen port, and their address says from where: a public address shows reachability from the
 * internet; a private, loopback, link-local or carrier-shared address shows reachability from that network only.
 * No incoming connection is UNKNOWN, never "blocked": no peer may have tried. This read runs no external port test.
 */
data class LocalReachability(
    /** The bound TCP listen port, or null when the engine is not listening. */
    val listenPort: Int?,
    val portMappingEnabled: Boolean,
    val connectedPeers: Int,
    val incomingFromPublic: Int,
    val incomingFromPrivate: Int,
    /** Incoming peers whose address could not be read. */
    val incomingUnclassified: Int,
    /** libtorrent's has_incoming: this transfer has accepted at least one incoming connection while running. */
    val acceptedIncomingBefore: Boolean,
    val incomingAllowed: Boolean = true,
    val traffic: List<Traffic> = emptyList(),
    /** Where peers and trackers last said they see this device, at most one IPv4 and one IPv6 address. */
    val externalAddresses: List<String> = emptyList(),
    /** What the engine last said about opening its listen sockets, by transport and address family. */
    val listeners: List<Listener> = emptyList(),
    /** What the router last answered to automatic port mapping in this engine run. */
    val mappings: List<Mapping> = emptyList()
) {
    /** [error] is null when the socket opened. */
    data class Listener(val transport: String, val family: String, val error: String? = null)

    /** Either [externalPort] the router granted, or its [error]. */
    data class Mapping(val method: String, val protocol: String?, val externalPort: Int?, val error: String? = null)

    init {
        require(listenPort == null || listenPort in 1..65535)
        listOf(connectedPeers, incomingFromPublic, incomingFromPrivate, incomingUnclassified).forEach { require(it >= 0) }
        require(incomingFromPublic.toLong() + incomingFromPrivate + incomingUnclassified <= connectedPeers)
    }

    data class Traffic(val transport: String, val incoming: Int, val outgoing: Int,
                       val downBytesPerSecond: Long, val upBytesPerSecond: Long)

    val incomingNow: Int get() = incomingFromPublic + incomingFromPrivate + incomingUnclassified

    enum class AddressKind { PUBLIC, PRIVATE, UNKNOWN }

    companion object {
        /**
         * Classifies a peer endpoint as libtorrent4j prints it ("tcp://1.2.3.4:6881", "tcp://[2001:db8::1]:6881"; the
         * scheme is optional). Only IP literals are parsed, so no name is ever looked up.
         */
        fun addressKind(raw: String): AddressKind {
            val endpoint = raw.substringAfter("://")
            val host = when {
                endpoint.startsWith("[") -> endpoint.substringAfter('[').substringBefore(']', "")
                endpoint.count { it == ':' } == 1 -> endpoint.substringBefore(':')
                else -> endpoint
            }
            val address = NumericAddress.parse(host) ?: return AddressKind.UNKNOWN
            return addressKind(address)
        }

        /** An already parsed peer address needs the same classification, without a text round trip. */
        fun addressKind(address: InetAddress): AddressKind =
            if (isPrivate(address)) AddressKind.PRIVATE else AddressKind.PUBLIC

        private fun isPrivate(address: InetAddress): Boolean {
            if (address.isLoopbackAddress || address.isSiteLocalAddress || address.isLinkLocalAddress ||
                address.isAnyLocalAddress || address.isMulticastAddress) return true
            val bytes = address.address
            return when (address) {
                // Carrier-grade NAT 100.64.0.0/10 is shared by an ISP's customers, not the internet at large.
                is Inet4Address -> bytes[0].toInt() and 0xff == 100 && bytes[1].toInt() and 0xc0 == 64
                // Unique local fc00::/7.
                is Inet6Address -> bytes[0].toInt() and 0xfe == 0xfc
                else -> true
            }
        }
    }
}

/** Plain-language lines: what was tested, from where, and what stays unknown. */
fun localReachabilityLines(facts: LocalReachability): List<String> = buildList {
    val port = facts.listenPort
    add(when {
        port == null -> tr("model.local_reachability.this_device_is_not_listening_for_incoming",
            "This device is not listening for incoming peer connections right now.")
        !facts.incomingAllowed -> tr("model.local_reachability.port_is_bound_incoming_tcp_and_utp",
            "Port {port} is bound. Incoming TCP and uTP peers are disabled.",
            port)
        else -> tr("model.local_reachability.this_device_is_listening_for_peers_on",
            "This device is listening for peers on port {port}.",
            port)
    })
    val opened = facts.listeners.filter { it.error == null }.map { "${it.transport} ${it.family}" }.sorted()
    if (opened.isNotEmpty()) add(tr("model.local_reachability.listening_sockets_the_engine_opened",
        "Listening sockets the engine opened: {opened}.",
        opened.joinToString(", ")))
    facts.listeners.filter { it.error != null }.sortedBy { it.transport + it.family }.forEach {
        add(tr("model.local_reachability.the_engine_could_not_open_a_socket",
            "The engine could not open a {transport} {family} socket: {error}",
            it.transport, it.family, it.error))
    }
    if (!facts.portMappingEnabled) add(tr("model.local_reachability.automatic_port_mapping_upnp_nat_pmp_is",
        "Automatic port mapping (UPnP/NAT-PMP) is off."))
    else if (facts.mappings.isEmpty()) add(tr("model.local_reachability.automatic_port_mapping_upnp_nat_pmp_is_2",
        "Automatic port mapping (UPnP/NAT-PMP) is on. No router answer has been reported."))
    else {
        facts.mappings.sortedBy { it.method + it.protocol }.forEach {
            add(if (it.error != null) tr("model.local_reachability.port_mapping_failed",
                "{method} port mapping failed: {error}",
                it.method, it.error)
                else tr("model.local_reachability.the_router_reported_mapping_of_port",
                    "The router reported {method} mapping of {protocol} port {externalPort}.",
                    it.method, it.protocol ?: tr("model.local_reachability.a", "a"), it.externalPort))
        }
        if (facts.mappings.any { it.error == null }) add(tr("model.local_reachability.a_router_mapping_does_not_prove_that",
            "A router mapping does not prove that the internet can reach this device."))
    }
    add(tr("model.local_reachability.connected_now_peers_of_which_connected_in",
        "Connected now: {connectedPeers} peers, of which {incomingNow} connected in to this device.",
        facts.connectedPeers, facts.incomingNow))
    if (facts.traffic.isNotEmpty()) {
        add(tr("model.local_reachability.current_peer_rates_include_protocol_messages_web",
            "Current peer rates include protocol messages. Web seeds and pending connections are excluded."))
        facts.traffic.forEach {
            add(tr("model.local_reachability.incoming_outgoing_b_s_down_b_s",
                "{transport} · {incoming} incoming · {outgoing} outgoing · {downBytesPerSecond} B/s down · {upBytesPerSecond} B/s up",
                it.transport, it.incoming, it.outgoing, it.downBytesPerSecond, it.upBytesPerSecond))
        }
    }
    when {
        facts.incomingFromPublic > 0 -> add(tr("model.local_reachability.tested_of_them_connected_from_a_public",
            "Tested: {incomingFromPublic} of them connected from a public address, so this device accepted a connection from the " +
            "internet for this transfer.",
            facts.incomingFromPublic))
        facts.incomingFromPrivate > 0 -> add(tr("model.local_reachability.tested_of_them_connected_from_a_private",
            "Tested: {incomingFromPrivate} of them connected from a private or local address (this network, a VPN or a carrier " +
            "network). That shows reachability from there only, not from the internet.",
            facts.incomingFromPrivate))
        facts.incomingUnclassified > 0 -> add(tr("model.local_reachability.incoming_connections_are_present_their_network_origin",
            "Incoming connections are present. Their network origin is unknown."))
        facts.acceptedIncomingBefore -> add(tr("model.local_reachability.tested_earlier_this_transfer_accepted_an_incoming",
            "Tested earlier: this transfer accepted an incoming connection while it ran; none is connected now, so where it came from " +
            "is not known."))
        else -> add(tr("model.local_reachability.unknown_no_incoming_connection_has_been_seen",
            "Unknown: no incoming connection has been seen. This device may be unreachable (behind NAT or a firewall), or no peer has " +
            "tried yet. Outgoing connections depend on your peer and network settings."))
    }
    if (facts.incomingUnclassified > 0) add(tr("common.incoming_peers_had_an_address_that_could",
        "{incomingUnclassified} incoming peers had an address that could not be read.",
        facts.incomingUnclassified))
    add(tr("model.local_reachability.this_check_sends_nothing_reachability_from_inside",
        "This check sends nothing. Reachability from inside the same network does not prove reachability from the internet."))
}
