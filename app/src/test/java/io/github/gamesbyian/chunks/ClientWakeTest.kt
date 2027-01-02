package io.github.gamesbyian.chunks

import android.net.IpPrefix
import java.net.InetAddress
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ClientWakeTest {
    @Test fun packetHasTheExactMacAndNeverUsesAMulticastOrPartialAddress() {
        val mac = ClientWake.mac("02:11:22:33:44:55")!!
        val payload = ClientWake.packet(mac)
        assertEquals(102, payload.size)
        assertArrayEquals(ByteArray(6) { -1 }, payload.copyOfRange(0, 6))
        for (i in 1..16) assertArrayEquals(mac, payload.copyOfRange(i * 6, i * 6 + 6))
        for (wrong in listOf("01:11:22:33:44:55", "ff:ff:ff:ff:ff:ff", "00:00:00:00:00:00", "02:11", "02-11:22-33:44-55"))
            assertNull(ClientWake.mac(wrong))
    }

    @Test fun onlyPrivateDirectedBroadcastsAndPrivateLiteralEndpointsAreAvailable() {
        fun address(vararg parts: Int) = InetAddress.getByAddress(parts.map(Int::toByte).toByteArray())
        val host = address(192, 168, 30, 5)
        assertEquals("192.168.30.15", ClientWake.broadcast(IpPrefix(host, 28))?.hostAddress)
        assertNull(ClientWake.broadcast(IpPrefix(host, 31)))
        assertNull(ClientWake.broadcast(IpPrefix(host, 8)))
        assertNull(ClientWake.broadcast(IpPrefix(address(203, 0, 113, 5), 24)))
        assertEquals(host, ClientWake.localHost("https://192.168.30.5/transmission/rpc"))
        assertNull(ClientWake.localHost("https://client.example/transmission/rpc"))
        assertNull(ClientWake.localHost("https://user@192.168.30.5/transmission/rpc"))
    }
}
