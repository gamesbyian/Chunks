package io.github.gamesbyian.chunks

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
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
    fun route(activeIsVpn: Boolean, addresses: Iterable<InetAddress>): LocalRequiredRoute {
        if (!activeIsVpn) return LocalRequiredRoute.HELD
        val usable = ArrayList<String>(LocalRequiredRoute.MAX_ADDRESSES)
        for (address in addresses) {
            if (address.isLoopbackAddress || address.isLinkLocalAddress || address.isAnyLocalAddress ||
                address.isMulticastAddress) continue
            val literal = address.hostAddress ?: continue
            if (usable.size == LocalRequiredRoute.MAX_ADDRESSES) return LocalRequiredRoute.HELD
            usable += literal.substringBefore('%')
        }
        return LocalRequiredRoute.of(usable) ?: LocalRequiredRoute.HELD
    }

    /** The route for this app's active network now. Only a confirmed VPN needs a link-properties read. */
    fun read(context: Context): LocalRequiredRoute {
        try {
            val manager = context.getSystemService(ConnectivityManager::class.java) ?: return LocalRequiredRoute.HELD
            val network = manager.activeNetwork ?: return LocalRequiredRoute.HELD
            val caps = manager.getNetworkCapabilities(network) ?: return LocalRequiredRoute.HELD
            if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return LocalRequiredRoute.HELD
            val link = manager.getLinkProperties(network) ?: return LocalRequiredRoute.HELD
            return route(true, link.linkAddresses.asSequence().map { it.address }.asIterable())
        } catch (_: SecurityException) {
            return LocalRequiredRoute.HELD
        }
    }
}
