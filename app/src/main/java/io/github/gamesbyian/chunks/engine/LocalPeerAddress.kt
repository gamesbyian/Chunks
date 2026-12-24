package io.github.gamesbyian.chunks.engine

import java.net.Inet4Address
import java.net.InetAddress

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
    fun canonical(text: String): String? {
        val t = text.trim()
        if (t.isEmpty() || t.length > 45 || !t.all { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' || it == '.' || it == ':' })
            return null
        if (!t.contains(':') && !Regex("\\d{1,3}(\\.\\d{1,3}){3}").matches(t)) return null
        val a = try { InetAddress.getByName(t) } catch (_: Exception) { return null }
        if (a.isAnyLocalAddress || a.isMulticastAddress) return null
        if (a is Inet4Address && a.address.all { it == 0xff.toByte() }) return null
        return a.hostAddress?.lowercase()
    }

    /**
     * libtorrent4j's endpoint text ("tcp://1.2.3.4:5678", "tcp://[2001:db8::1]:5678"; the scheme is optional)
     * to canonical host and port.
     */
    fun split(endpoint: String): Pair<String, Int?>? {
        val e = endpoint.trim().substringAfter("://")
        val (host, port) = when {
            e.startsWith("[") -> e.substringAfter('[').substringBefore(']', "") to e.substringAfter("]:", "").toIntOrNull()
            e.count { it == ':' } == 1 -> e.substringBefore(':') to e.substringAfter(':').toIntOrNull()
            else -> e to null
        }
        return canonical(host)?.let { it to port?.takeIf { p -> p in 1..65535 } }
    }

    /** One IP literal and port, exactly as a magnet's `x.pe` gives it. A host name is never looked up. */
    fun endpoint(value: String): java.net.InetSocketAddress? {
        if ("://" in value) return null
        val (host, port) = split(value) ?: return null
        return java.net.InetSocketAddress(InetAddress.getByName(host), port ?: return null)
    }
}
