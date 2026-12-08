package io.github.gamesbyian.chunks

import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** F12.11 Details: off until chosen, says what it will and will not do, and reports an ended watch truthfully. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w320dp-h1600dp-xxhdpi")
class LocalDetailsWatchdogTest {
    @get:Rule val rule = createComposeRule()
    private val hash = "b".repeat(40)

    private class Port(var current: LocalWatchdogPolicy.Watch? = null) : LocalWatchdogPort {
        var native = "fixture-registration"
        override fun watch(infoHash: String) = current
        override fun currentRegistration(infoHash: String) = native
        override fun setWatched(infoHash: String, registration: String, watched: Boolean): Boolean {
            if (registration != native) return false
            current = if (watched) LocalWatchdogPolicy.Watch(nativeRegistration = registration) else null
            return true
        }
        override fun setUnmeteredOnly(infoHash: String, registration: String, checked: Boolean): Boolean {
            current = current?.copy(unmeteredOnly = checked) ?: return false
            return true
        }
        override fun setNotifyWhenEnded(infoHash: String, registration: String, checked: Boolean): Boolean {
            current = current?.copy(notifyWhenEnded = checked) ?: return false
            return true
        }
    }

    private fun waitText(text: String) = rule.waitUntil(5_000) {
        rule.onAllNodesWithText(text, substring = true, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
    }

    @Test fun watchingIsOptInAndEndedWatchesSayWhy() {
        val port = Port()
        rule.setContent { LocalDetailsWatchdog(hash, portFactory = { port }) }
        waitText("Watch this transfer for errors")
        waitText("Never used after you or a rule paused it")
        rule.onNodeWithTag(WATCHDOG_TAG).assertHeightIsAtLeast(48.dp).performClick()
        waitText("Chunks watches this transfer for errors.")
        waitText("Watching starts the next time this transfer is running.")
        assertEquals(LocalWatchdogPolicy.Watch(nativeRegistration = port.native), port.current)
        rule.onNodeWithText("Retry only on unmetered networks").performClick()
        waitText("Retries wait for an unmetered connection.")
        assertEquals(true, port.current?.unmeteredOnly)
        assertEquals(false, port.current?.notifyWhenEnded)
        rule.onNodeWithText("Notify when retries end after a failure").assertHeightIsAtLeast(48.dp).performClick()
        waitText("Watch end notice enabled.")
        assertEquals(true, port.current?.notifyWhenEnded)
        rule.onNodeWithText("Notify when retries end after a failure").performClick()
        waitText("Watch end notice disabled.")
        assertEquals(false, port.current?.notifyWhenEnded)
        rule.onNodeWithTag(WATCHDOG_TAG).performClick()
        waitText("Chunks no longer watches this transfer.")
        assertNull(port.current)
    }

    @Test fun anUnconfirmedRetryEndsTheWatchVisibly() {
        val port = Port().apply {
            current = LocalWatchdogPolicy.Watch(armed = true, attempts = 1, lastAttemptAt = 0,
                ended = LocalWatchdogPolicy.Ended.UNCERTAIN, nativeRegistration = native)
        }
        rule.setContent { LocalDetailsWatchdog(hash, portFactory = { port }) }
        waitText("could not confirm its last retry")
        waitText("Watch again")
        rule.onNodeWithTag(WATCHDOG_TAG).performClick()
        waitText("Chunks watches this transfer for errors.")
        assertEquals("watching again starts a fresh count", 0, port.current?.attempts)
    }

    @Test fun theSameHashWithANewNativeRegistrationRequiresAnExplicitWatchAgain() {
        val old = LocalWatchdogPolicy.Watch(armed = true, attempts = 1, nativeRegistration = "retired")
        val port = Port(old)
        rule.setContent { LocalDetailsWatchdog(hash, portFactory = { port }) }
        waitText("Review the current native transfer before watching it again.")
        assertEquals(old, port.current)
        rule.onNodeWithTag(WATCHDOG_TAG).performClick()
        waitText("Chunks watches this transfer for errors.")
        assertEquals(LocalWatchdogPolicy.Watch(nativeRegistration = port.native), port.current)
    }
}
