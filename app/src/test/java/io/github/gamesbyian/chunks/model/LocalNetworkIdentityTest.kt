package io.github.gamesbyian.chunks.model

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.model.LocalNetworkIdentity.Transport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetworkCapabilities

/** F08.07 network identity: from Android's own capabilities; a VPN, mobile data and Wi-Fi are worded differently. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LocalNetworkIdentityTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    private fun activeCaps(vararg transports: Int, notMetered: Boolean) {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val caps = ShadowNetworkCapabilities.newInstance()
        transports.forEach { shadowOf(caps).addTransportType(it) }
        if (notMetered) shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        shadowOf(cm).setNetworkCapabilities(cm.activeNetwork, caps)
    }

    @Test fun readsAVpnOverWifiFromTheActiveNetwork() {
        activeCaps(NetworkCapabilities.TRANSPORT_WIFI, NetworkCapabilities.TRANSPORT_VPN, notMetered = true)
        val network = requireNotNull(LocalNetworkIdentity.read(context))
        assertEquals(setOf(Transport.WIFI, Transport.VPN), network.transports)
        assertTrue(network.viaVpn)
        assertEquals(Transport.WIFI, network.underlying)
        assertEquals(false, network.metered)
        val lines = localNetworkLines(network, 51413)
        assertEquals("Android reports a VPN as this device's active network (over Wi-Fi).", lines[0])
        assertTrue("OS observation is not claimed as torrent routing (O074)",
            lines[1].contains("does not bind its peer, tracker or web seed connections to the VPN") &&
                lines[1].contains("may use Wi-Fi") && lines[1].contains("Block connections without VPN"))
        assertFalse("no line certifies that traffic goes through the VPN",
            lines.any { it.contains("traffic goes through") || it.contains("protected") })
        assertTrue(lines[2].contains("only if the VPN forwards a port"))
        assertFalse("a VPN is never worded as router forwarding", lines.any { it.contains("router") })
    }

    @Test fun mobileDataIsALabelledInferenceAndWifiNamesTheRouterPort() {
        activeCaps(NetworkCapabilities.TRANSPORT_CELLULAR, notMetered = false)
        val mobile = localNetworkLines(requireNotNull(LocalNetworkIdentity.read(context)), 51413)
        assertEquals("This device is on mobile data, which Android marks as metered.", mobile[0])
        assertTrue(mobile[1].startsWith("Likely: "))
        val wifi = localNetworkLines(LocalNetworkIdentity(setOf(Transport.WIFI), false), 51413)
        assertEquals("This device is on Wi-Fi.", wifi[0])
        assertTrue(wifi[1].contains("forwards port 51413 to it"))
        assertEquals(Transport.ETHERNET, LocalNetworkIdentity(setOf(Transport.WIFI, Transport.ETHERNET), null).underlying)
        assertEquals(listOf("Android did not report an active network for this device, so the network type is unknown."),
            localNetworkLines(null, 51413))
        assertEquals(setOf(Transport.OTHER), LocalNetworkIdentity.of({ false }, null).transports)
        assertNull("an unknown metered state stays unknown", LocalNetworkIdentity.of({ false }, null).metered)
    }
}
