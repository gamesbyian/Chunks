package io.github.gamesbyian.chunks

import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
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

    @Test fun providerSwitchReviewsItsOwnRouteWithoutALogin() {
        WebTraffic.initialize(RuntimeEnvironment.getApplication())
        val config = "127.0.0.1:8081\nmonitor.example=93.184.216.34"
        assertTrue(WebTraffic.LINKS.save("", config))
        try {
            rule.setContent { ChunksTheme { ServerToolsEntry("fixture", "Fixture") } }
            rule.onNodeWithText("Server tools").performClick()
            fun await(text: String) = rule.waitUntil(10_000) {
                runCatching { rule.onNodeWithText(text).assertExists() }.isSuccess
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
