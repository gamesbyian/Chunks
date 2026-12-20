package io.github.gamesbyian.chunks

import android.content.Context
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.engine.LocalPeerTransports
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LocalPeerTransportOptionsTest {
    @get:Rule val rule = createComposeRule()

    private fun waitText(text: String) = rule.waitUntil(5_000) {
        rule.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()
    }

    @Test fun coldReviewRejectsStalePolicyAndPreservesAllCombinations() {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val before = LocalEngineHolder.transportReview(app)
        assertNull(before.engine)
        assertEquals(LocalPeerTransports(), before.saved)
        for (bits in 0..3) assertTrue(runCatching { LocalPeerTransports.saved(bits) }.isFailure)
        try {
            for (mode in io.github.gamesbyian.chunks.engine.LocalHandshake.entries.reversed()) {
                val current = LocalEngineHolder.transportReview(app)
                val target = current.saved.copy(handshake = mode)
                assertTrue(LocalEngineHolder.saveTransports(app, current, target))
                assertEquals(target, LocalEngineHolder.transportReview(app).saved)
                assertFalse(LocalEngineHolder.saveTransports(app, current, target))
            }
            for (bits in 4..15) {
                val current = LocalEngineHolder.transportReview(app)
                assertTrue(LocalEngineHolder.saveTransports(app, current, LocalPeerTransports.saved(bits)))
                assertEquals(bits, LocalEngineHolder.transportReview(app).saved.bits)
                assertFalse(LocalEngineHolder.saveTransports(app, current, current.saved))
            }
        } finally {
            val latest = LocalEngineHolder.transportReview(app)
            if (latest != before) assertTrue(LocalEngineHolder.saveTransports(app, latest, before.saved))
        }
    }

    @Test fun outgoingRequiredAndCancelDoesNotSave() {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val before = LocalEngineHolder.transportReview(app)
        rule.setContent { LocalPeerTransportOptions(Modifier.verticalScroll(rememberScrollState())) }
        waitText("Local engine stopped")
        fun click(text: String) = rule.onNodeWithText(text).performScrollTo().performClick()
        rule.onNodeWithText("Allow outgoing TCP").assertHeightIsAtLeast(48.dp).assertIsOn()
        click("Allow outgoing TCP")
        click("Allow outgoing uTP")
        rule.onNodeWithText("Keep at least one outgoing protocol.").assertExists()
        rule.onNodeWithText("Review peer transports").assertDoesNotExist()
        click("Allow outgoing uTP")
        click("Require MSE with RC4 payloads")
        click("Review peer transports")
        rule.onNodeWithText("Require MSE with RC4 payloads", substring = true).assertExists()
        rule.onNodeWithText("With a peer proxy this leaves no way to connect to peers.").assertExists()
        click("Cancel")
        rule.onNodeWithText("Allow outgoing TCP").assertIsOn()
        assertEquals(before, LocalEngineHolder.transportReview(app))
    }
}
