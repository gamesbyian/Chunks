package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.engine.LocalRequiredRoute
import java.net.InetAddress
import org.junit.Assert.assertEquals
import org.junit.Test

class LocalVpnRouteSourceTest {
    private fun ip(text: String) = InetAddress.getByName(text)

    @Test fun onlyTheActiveVpnsOwnRoutableAddressesFormARoute() {
        val route = LocalVpnRouteSource.route(true, listOf(ip("10.8.0.2"), ip("fe80::1"), ip("fd00::2"), ip("127.0.0.1")))
        assertEquals(LocalRequiredRoute.of(listOf("10.8.0.2", "fd00::2")), route)
    }

    @Test fun aNonVpnActiveNetworkIsHeldWhateverItsAddresses() {
        // A split-tunnel VPN that excludes this app leaves the physical network active for it: held, never bound.
        assertEquals(LocalRequiredRoute.HELD, LocalVpnRouteSource.route(false, listOf(ip("192.168.1.20"))))
    }

    @Test fun aVpnWithNoRoutableAddressIsHeld() {
        assertEquals(LocalRequiredRoute.HELD, LocalVpnRouteSource.route(true, emptyList()))
        assertEquals(LocalRequiredRoute.HELD, LocalVpnRouteSource.route(true, listOf(ip("fe80::1"), ip("::"))))
        assertEquals("more addresses than a route holds", LocalRequiredRoute.HELD,
            LocalVpnRouteSource.route(true, (1..9).map { ip("10.8.0.$it") }))
    }
}
