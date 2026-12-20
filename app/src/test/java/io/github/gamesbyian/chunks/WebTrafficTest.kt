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
}
