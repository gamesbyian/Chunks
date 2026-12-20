package io.github.gamesbyian.chunks

import java.io.File
import java.net.UnknownHostException
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class WebTrafficTest {
    @Test fun noDirectDnsAfterEnrollmentRevocationOrTruncation() {
        val app = RuntimeEnvironment.getApplication()
        WebTraffic.initialize(app)
        val feeds = WebTraffic.DISCOVERY
        val old = feeds.lease()
        val config = "127.0.0.1:1081\nfeeds.example=93.184.216.34"
        assertTrue(feeds.save("", config))
        try {
            val scoped = feeds.lease()
            val resolve = scoped.resolver { error("Direct DNS") }
            assertThrows(UnknownHostException::class.java) { old.resolver { error("Direct DNS") }("feeds.example") }
            assertEquals("93.184.216.34", resolve("feeds.example").single().hostAddress)
            assertThrows(UnknownHostException::class.java) { resolve("other.example") }
            assertNull(WebTraffic.LINKS.lease().route())
            assertNull(WebTraffic.MEDIA.lease().route())
            assertTrue(feeds.save(config, ""))
            assertThrows(UnknownHostException::class.java) { resolve("feeds.example") }
            File(app.noBackupFilesDir, "web-route-DISCOVERY").writeText("")
            assertThrows(UnknownHostException::class.java) { feeds.lease().resolver { error("Direct DNS") }("feeds.example") }
        } finally {
            File(app.noBackupFilesDir, "web-route-DISCOVERY").delete()
        }
    }

    @Test fun oldRequirementsSurviveUpgradeOverrideAndRemovalWithoutDirectDns() {
        val app = RuntimeEnvironment.getApplication()
        WebTraffic.initialize(app)
        val parent = "127.0.0.1:1081\nfirst.example=93.184.216.34"
        val own = "127.0.0.1:1082\nsecond.example=93.184.216.35"
        for (group in listOf(WebTraffic.PROWLARR, WebTraffic.PUBLISHING, WebTraffic.WEBHOOKS, WebTraffic.PLEX)) {
            val base = requireNotNull(group.parent)
            val before = group.lease()
            assertTrue(base.save("", parent))
            try {
                assertThrows(UnknownHostException::class.java) { before.route() }
                val existing = group.lease()
                assertEquals(1081, existing.route()!!.endpoint.port)
                assertThrows(UnknownHostException::class.java) { existing.resolver { error("DNS leak") }("second.example") }
                assertTrue(group.save("", own))
                assertThrows(UnknownHostException::class.java) { existing.route() }
                assertEquals(1082, group.lease().route()!!.endpoint.port)
                assertEquals(1081, base.lease().route()!!.endpoint.port)
                assertThrows(UnknownHostException::class.java) { group.lease().resolver { error("DNS leak") }("first.example") }
                assertTrue(group.save(own, ""))
                assertEquals(1081, group.lease().route()!!.endpoint.port)
                File(app.noBackupFilesDir, "web-route-${group.name}").writeText("bad")
                assertThrows(UnknownHostException::class.java) { group.lease().resolver { error("DNS leak") }("first.example") }
            } finally {
                File(app.noBackupFilesDir, "web-route-${group.name}").delete()
                assertTrue(base.save(parent, ""))
            }
        }
    }
}
