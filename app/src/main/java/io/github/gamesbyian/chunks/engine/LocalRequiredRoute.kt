package io.github.gamesbyian.chunks.engine

/**
 * O074 / F13.03: the exact local addresses every peer socket of this device's engine must use while a VPN is
 * required, or a hold when there are none.
 *
 * The addresses are the VPN network's own interface addresses, read from Android's link properties. libtorrent
 * listens only on them and binds every outgoing peer, tracker and web-seed socket to them
 * (`outgoing_interfaces`), so traffic can leave only from the VPN's address. When that address disappears, as it
 * does when the VPN disconnects, a bind fails instead of falling back to another network. Addresses are used
 * rather than an interface name because binding to a device name needs a privilege an app does not have.
 *
 * A route with no addresses is a hold: the session is paused, nothing listens, and outgoing sockets are bound to
 * an address no device owns, so no peer traffic leaves at all.
 */
class LocalRequiredRoute private constructor(val addresses: List<String>) {
    val held: Boolean get() = addresses.isEmpty()

    /** libtorrent `listen_interfaces` for this route on [port]; empty (nothing listens) when held. */
    fun listenInterfaces(port: Int): String {
        require(port in 0..65_535)
        return addresses.joinToString(",") { (if (':' in it) "[$it]" else it) + ":" + port }
    }

    /** libtorrent `outgoing_interfaces`: the route's addresses, or an address nothing owns when held. */
    val outgoingInterfaces: String get() = if (held) UNOWNED else addresses.joinToString(",")

    override fun equals(other: Any?) = other is LocalRequiredRoute && other.addresses == addresses
    override fun hashCode() = addresses.hashCode()
    override fun toString() = if (held) "LocalRequiredRoute(held)" else "LocalRequiredRoute($addresses)"

    companion object {
        /** RFC 5737 TEST-NET-1: never assigned to an interface, so a socket bound to it cannot be created. */
        const val UNOWNED = "192.0.2.1"
        val HELD = LocalRequiredRoute(emptyList())
        internal const val MAX_ADDRESSES = 8

        /**
         * The route for these exact literal addresses, in a stable order, or null when any is a name, an
         * unspecified, multicast, broadcast or scoped address, or when there are more than eight.
         */
        fun of(addresses: Collection<String>): LocalRequiredRoute? {
            if (addresses.size > MAX_ADDRESSES) return null
            val exact = addresses.map { LocalPeerAddress.canonical(it) ?: return null }
            if (exact.any { it == UNOWNED }) return null
            return LocalRequiredRoute(exact.distinct().sorted())
        }

        /** The listening port in a libtorrent `listen_interfaces` value such as "0.0.0.0:6881,[::]:6881". */
        fun portOf(listenInterfaces: String): Int =
            listenInterfaces.split(',').firstOrNull()?.substringAfterLast(':')?.trim()?.toIntOrNull()
                ?.takeIf { it in 0..65_535 } ?: 0
    }
}
