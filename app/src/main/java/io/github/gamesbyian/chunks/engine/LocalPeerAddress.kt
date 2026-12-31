package io.github.gamesbyian.chunks.engine

import io.github.gamesbyian.chunks.model.NumericAddress
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress

/** One peer connected to a Local transfer, read on request (F04.11). */
data class LocalConnectedPeer(
    val address: String,
    val port: Int?,
    /** The client name the peer reports about itself; unverified. */
    val client: String,
    val downBytesPerSecond: Int,
    val upBytesPerSecond: Int,
    val outgoing: Boolean,
    val socket: LocalPeerSocket = LocalPeerSocket.UNKNOWN,
    val protection: LocalPeerProtection = LocalPeerProtection.UNKNOWN
)

/** Exact literal peer addresses only: never a hostname, a range or a wildcard. */
object LocalPeerAddress {
    /**
     * The canonical literal for one exact IPv4 or IPv6 address, or null when [text] is a hostname, empty,
     * unspecified (0.0.0.0, ::), multicast or the IPv4 broadcast address, any of which would block more than
     * one peer. Parsing never resolves a name.
     */
    fun canonical(text: String): String? = literalPeer(text)?.hostAddress?.lowercase()

    private fun literalPeer(text: String): InetAddress? {
        val address = NumericAddress.parse(text.trim(), allowPaddedIpv4 = true) ?: return null
        if (address.isAnyLocalAddress || address.isMulticastAddress) return null
        if (address is Inet4Address && address.address.all { it == 0xff.toByte() }) return null
        return address
    }

    /**
     * libtorrent4j's endpoint text ("tcp://1.2.3.4:5678", "tcp://[2001:db8::1]:5678"; the scheme is optional)
     * to canonical host and port.
     */
    fun split(endpoint: String): Pair<String, Int?>? =
        splitAddress(endpoint)?.let { (address, port) -> address.hostAddress?.lowercase()?.let { it to port } }

    private fun splitAddress(endpoint: String): Pair<InetAddress, Int?>? {
        val e = endpoint.trim().substringAfter("://")
        val (host, port) = when {
            e.startsWith("[") -> e.substringAfter('[').substringBefore(']', "") to e.substringAfter("]:", "").toIntOrNull()
            e.count { it == ':' } == 1 -> e.substringBefore(':') to e.substringAfter(':').toIntOrNull()
            else -> e to null
        }
        return literalPeer(host)?.let { it to port?.takeIf { p -> p in 1..65535 } }
    }

    /** One IP literal and port, exactly as a magnet's `x.pe` gives it. A host name is never looked up. */
    fun endpoint(value: String): InetSocketAddress? {
        if ("://" in value) return null
        val (address, port) = splitAddress(value) ?: return null
        return InetSocketAddress(address, port ?: return null)
    }
}
