package io.github.gamesbyian.chunks

import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithText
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
            LazyComposeActions.activateOnce(rule, hasText("Server tools"))
            fun await(text: String) = rule.waitUntil(10_000) {
                rule.onAllNodes(hasText(text)).fetchSemanticsNodes(atLeastOneRootRequired = false).size == 1
            }
            await("Direct HTTPS")
            LazyComposeActions.activateOnce(rule, hasText("Switch to Monit service status"))
            await("Required HTTP CONNECT proxy · 127.0.0.1:8081")
            rule.onNodeWithText("Direct HTTPS").assertDoesNotExist()
            LazyComposeActions.activateOnce(rule, hasText("Switch to WebDAV quota"))
            await("Direct HTTPS")
        } catch (failure: NullPointerException) {
            val frames = failure.stackTrace.filter {
                it.className.startsWith("androidx.") || it.className.startsWith("android.") ||
                    it.className.startsWith("io.github.gamesbyian.chunks.")
            }.take(10).joinToString(" ") { "${it.className}.${it.methodName}:${it.lineNumber}" }
            println("CHUNKS_DIAGNOSTIC: Server Tools provider switch ${failure.javaClass.simpleName} $frames")
            throw failure
        } finally {
            assertTrue(WebTraffic.LINKS.save(config, ""))
        }
    }
}
