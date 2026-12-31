package io.github.gamesbyian.chunks.model

import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress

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
            if (host.isEmpty() || !host.all { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' || it == '.' || it == ':' })
                return AddressKind.UNKNOWN
            val address = runCatching {
                if (':' in host) {
                    // Require valid bracketed IPv6 grammar before parsing the numeric address.
                    java.net.URI("http://[$host]/")
                    InetAddress.getByName(host)
                } else {
                    val octets = host.split('.')
                    require(octets.size == 4)
                    InetAddress.getByAddress(ByteArray(4) { i ->
                        val value = octets[i].toInt()
                        require(value in 0..255 && value.toString() == octets[i])
                        value.toByte()
                    })
                }
            }.getOrNull() ?: return AddressKind.UNKNOWN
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
        port == null -> "This device is not listening for incoming peer connections right now."
        !facts.incomingAllowed -> "Port $port is bound. Incoming TCP and uTP peers are disabled."
        else -> "This device is listening for peers on port $port."
    })
    val opened = facts.listeners.filter { it.error == null }.map { "${it.transport} ${it.family}" }.sorted()
    if (opened.isNotEmpty()) add("Listening sockets the engine opened: ${opened.joinToString(", ")}.")
    facts.listeners.filter { it.error != null }.sortedBy { it.transport + it.family }.forEach {
        add("The engine could not open a ${it.transport} ${it.family} socket: ${it.error}")
    }
    if (!facts.portMappingEnabled) add("Automatic port mapping (UPnP/NAT-PMP) is off.")
    else if (facts.mappings.isEmpty()) add("Automatic port mapping (UPnP/NAT-PMP) is on. No router answer has been reported.")
    else {
        facts.mappings.sortedBy { it.method + it.protocol }.forEach {
            add(if (it.error != null) "${it.method} port mapping failed: ${it.error}"
                else "The router reported ${it.method} mapping of ${it.protocol ?: "a"} port ${it.externalPort}.")
        }
        if (facts.mappings.any { it.error == null }) add("A router mapping does not prove that the internet can reach this device.")
    }
    add("Connected now: ${facts.connectedPeers} peers, of which ${facts.incomingNow} connected in to this device.")
    if (facts.traffic.isNotEmpty()) {
        add("Current peer rates include protocol messages. Web seeds and pending connections are excluded.")
        facts.traffic.forEach {
            add("${it.transport} · ${it.incoming} incoming · ${it.outgoing} outgoing · " +
                "${it.downBytesPerSecond} B/s down · ${it.upBytesPerSecond} B/s up")
        }
    }
    when {
        facts.incomingFromPublic > 0 -> add("Tested: ${facts.incomingFromPublic} of them connected from a public address, " +
            "so this device accepted a connection from the internet for this transfer.")
        facts.incomingFromPrivate > 0 -> add("Tested: ${facts.incomingFromPrivate} of them connected from a private or local " +
            "address (this network, a VPN or a carrier network). That shows reachability from there only, not from the internet.")
        facts.incomingUnclassified > 0 -> add("Incoming connections are present. Their network origin is unknown.")
        facts.acceptedIncomingBefore -> add("Tested earlier: this transfer accepted an incoming connection while it ran; " +
            "none is connected now, so where it came from is not known.")
        else -> add("Unknown: no incoming connection has been seen. This device may be unreachable (behind NAT or a " +
            "firewall), or no peer has tried yet. Outgoing connections depend on your peer and network settings.")
    }
    if (facts.incomingUnclassified > 0) add("${facts.incomingUnclassified} incoming peers had an address that could not be read.")
    add("This check sends nothing. Reachability from inside the same network does not prove reachability from the internet.")
}
