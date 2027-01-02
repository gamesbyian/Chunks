package io.github.gamesbyian.chunks

import android.net.IpPrefix
import io.github.gamesbyian.chunks.model.RemoteBackendKind
import java.net.InetAddress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LanClientDiscoveryTest {
    private fun address(vararg octets: Int) = InetAddress.getByAddress(octets.map(Int::toByte).toByteArray())
    private val local = address(192, 168, 2, 31)
    private val networks = listOf(IpPrefix(address(192, 168, 2, 60), 24))

    @Test fun picksOnlyTheAdvertisedHttpsMountOnTheSameLink() {
        val a = lanClientCandidate("Studio A", "transmission", null, local, 9443, networks)!!
        val b = lanClientCandidate("Studio B", "transmission", "/other/rpc", local, 9443, networks)!!
        val q = lanClientCandidate("Studio C", "qbittorrent", null, local, 8443, networks)!!
        assertEquals("https://192.168.2.31:9443/transmission/rpc", a.endpoint.toString())
        assertEquals("https://192.168.2.31:9443/other/rpc", b.endpoint.toString())
        assertEquals("https://192.168.2.31:8443/", q.endpoint.toString())
        assertEquals(RemoteBackendKind.QBITTORRENT, q.kind)
    }

    @Test fun refusesUnrelatedServicesRoutesOutsideTheLinkAndAmbiguousMounts() {
        assertNull(lanClientCandidate("Studio", null, null, local, 443, networks))
        assertNull(lanClientCandidate("Studio", "transmission", null, address(192, 168, 3, 31), 443, networks))
        assertNull(lanClientCandidate("Studio", "transmission", null, address(203, 0, 113, 31), 443, networks))
        assertNull(lanClientCandidate("Studio", "transmission", null, local, 0, networks))
        for (path in listOf("//other/rpc", "/../rpc", "http://elsewhere/rpc", "/rpc?password=abc", "/a/%2e/rpc")) {
            assertNull(lanClientCandidate("Studio", "transmission", path, local, 443, networks))
        }
    }
}
