package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.engine.LocalRequiredRoute
import java.net.InetAddress

/**
 * O074 / F13.03: the route a VPN-required Local engine may use now, from Android's view of THIS app's active
 * network. Only when that network is a VPN (TRANSPORT_VPN) are its own interface addresses a route; otherwise the
 * route is held. Because the active network is per app, an app excluded from a split-tunnel VPN sees its physical
 * network here and is held rather than bound to an address its traffic would not use.
 *
 * This decides which addresses the engine binds to. It is not proof of the packets' actual path: that needs
 * separate device evidence.
 */
internal object LocalVpnRouteSource {
    /** [addresses] are the VPN network's link addresses; loopback, link-local and unspecified ones are skipped. */
    fun route(activeIsVpn: Boolean, addresses: List<InetAddress>): LocalRequiredRoute {
        if (!activeIsVpn) return LocalRequiredRoute.HELD
        val usable = addresses.filter {
            !it.isLoopbackAddress && !it.isLinkLocalAddress && !it.isAnyLocalAddress && !it.isMulticastAddress
        }.mapNotNull { it.hostAddress?.substringBefore('%') }
        if (usable.isEmpty() || usable.size > 8) return LocalRequiredRoute.HELD
        return LocalRequiredRoute.of(usable) ?: LocalRequiredRoute.HELD
    }

    /** The route for this app's active network now; held when it is not a VPN or cannot be read. Off main thread. */
    fun read(context: android.content.Context): LocalRequiredRoute = try {
        val cm = context.getSystemService(android.net.ConnectivityManager::class.java)
        val network = cm?.activeNetwork
        val caps = network?.let { cm.getNetworkCapabilities(it) }
        val link = network?.let { cm.getLinkProperties(it) }
        if (caps == null || link == null) LocalRequiredRoute.HELD
        else route(caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN), link.linkAddresses.map { it.address })
    } catch (_: SecurityException) {
        LocalRequiredRoute.HELD
    }
}
