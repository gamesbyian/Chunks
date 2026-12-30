package io.github.gamesbyian.chunks

import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import java.io.File
import java.net.UnknownHostException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ServerToolsRouteTest {
    @get:Rule val rule = createComposeRule()

    @Test fun theSameRouteReusesParsingButALeaseStillReopensTheStoredRecord() {
        val context = RuntimeEnvironment.getApplication()
        WebTraffic.initialize(context)
        val route = WebTraffic.LINKS
        val before = route.raw()
        val setting = "127.0.0.1:8081\nmonitor.example=93.184.216.34"
        val changed = setting.replace("8081", "8082")
        assertTrue(route.save(before, setting))
        val record = File(context.noBackupFilesDir, "web-route-LINKS")
        try {
            val direct = route.lease()
            val inherited = WebTraffic.MONIT.lease()
            val parsed = requireNotNull(direct.route())
            assertSame(parsed, direct.route())
            assertSame(parsed, inherited.route())
            assertSame(parsed, parsed.forHost("monitor.example"))

            record.writeBytes(ByteArray(8192 * 4 + 1))
            assertThrows(UnknownHostException::class.java) { inherited.route() }
            record.writeText(setting)
            assertTrue(route.save(setting, changed))
            assertFalse(inherited.current())
            assertThrows(UnknownHostException::class.java) { inherited.route() }
            assertEquals(8082, WebTraffic.MONIT.lease().route()?.endpoint?.port)
        } finally {
            record.writeText(changed)
            assertTrue(route.save(changed, before))
        }
    }

    @Test fun providerSwitchReviewsItsOwnRouteWithoutALogin() {
        WebTraffic.initialize(RuntimeEnvironment.getApplication())
        val config = "127.0.0.1:8081\nmonitor.example=93.184.216.34"
        assertTrue(WebTraffic.LINKS.save("", config))
        try {
            rule.setContent { ChunksTheme { ServerToolsEntry("fixture", "Fixture") } }
            rule.onNodeWithText("Server tools").performClick()
            fun await(text: String) = rule.waitUntil(10_000) {
                rule.onAllNodesWithText(text).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
            }
            await("Direct HTTPS")
            rule.onNodeWithText("Switch to Monit service status").performScrollTo().performClick()
            await("Required HTTP CONNECT proxy · 127.0.0.1:8081")
            rule.onNodeWithText("Direct HTTPS").assertDoesNotExist()
            rule.onNodeWithText("Switch to WebDAV quota").performScrollTo().performClick()
            await("Direct HTTPS")
        } finally {
            assertTrue(WebTraffic.LINKS.save(config, ""))
        }
    }
}
