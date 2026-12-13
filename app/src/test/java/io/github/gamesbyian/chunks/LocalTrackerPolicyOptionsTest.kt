package io.github.gamesbyian.chunks

import android.content.Context
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.engine.LocalAnnouncePolicy
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LocalTrackerPolicyOptionsTest {
    @get:Rule val rule = createComposeRule()

    private fun waitText(text: String) = rule.waitUntil(5_000) {
        rule.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()
    }

    @Test fun olderSavedPoliciesNeverOptInAndAllChoicesRoundTrip() {
        for (bits in 0..63) {
            val policy = LocalAnnouncePolicy.decode(bits)
            assertEquals(bits, policy.bits)
            if (bits < 16) {
                assertFalse(policy.dhtReadOnly)
                assertFalse(policy.dhtPrivacyLookups)
            }
        }
        assertTrue(runCatching { LocalAnnouncePolicy.decode(64) }.isFailure)
    }

    @Test fun inspectCancelThenCommitBothFlagsTogether() {
        val defaults = LocalAnnouncePolicy()
        val state = AtomicReference(LocalTrackerReview(defaults, true, defaults))
        val writes = java.util.concurrent.CopyOnWriteArrayList<LocalAnnouncePolicy>()
        rule.setContent {
            TrackerPolicyEditor(Modifier.verticalScroll(rememberScrollState()), state::get) { before, value ->
                writes.add(value)
                state.compareAndSet(before, LocalTrackerReview(value, true, value))
            }
        }
        waitText("Running · One working tracker with fallback")
        fun click(label: String) = rule.onNodeWithText(label).performScrollTo().performClick()
        rule.onNodeWithText("Announce to every tier").assertHeightIsAtLeast(48.dp).assertIsOff()
        click("Announce to every tier")
        click("Review tracker policy")
        rule.onNodeWithText("including private torrents", substring = true).assertExists()
        click("Cancel")
        assertTrue(writes.isEmpty())
        rule.onNodeWithText("Announce to every tier").assertIsOff()
        click("Announce to every tier")
        click("Use all trackers in each selected tier")
        click("Only use DHT as a fallback for announces")
        click("Use read-only DHT")
        click("Obscure initial DHT peer lookups")
        click("Review tracker policy")
        click("Apply tracker policy")
        waitText("Tracker policy saved.")
        rule.onNodeWithText("Running · All trackers in every tier · prefer UDP · DHT fallback only · read-only DHT · obscured initial lookups").assertExists()
        assertEquals(listOf(LocalAnnouncePolicy(true, true, true, true, true, true)), writes.toList())
    }

    @Test fun bootstrapReviewDistinguishesNextStartAndRunningNodes() {
        val original = LocalAnnouncePolicy()
        val state = AtomicReference(LocalTrackerReview(original, true, original))
        rule.setContent {
            TrackerPolicyEditor(Modifier.verticalScroll(rememberScrollState()), state::get) { before, target ->
                state.compareAndSet(before, LocalTrackerReview(target, true, original))
            }
        }
        waitText("Running · One working tracker")
        fun click(label: String) = rule.onNodeWithText(label).performScrollTo().performClick()
        click("DHT bootstrap nodes…")
        val input = rule.onNodeWithText("IPv4:port, one per line")
        input.performScrollTo().performTextReplacement("127.0.0.1:6881")
        rule.onNodeWithText("Check the bootstrap addresses, ports and duplicates.").assertExists()
        rule.onNodeWithText("Review tracker policy").assertDoesNotExist()
        val endpoint = "93.184.216.34:6881"
        input.performTextReplacement(endpoint)
        click("Review tracker policy")
        rule.onNodeWithText("Next start · $endpoint").assertExists()
        assertEquals(original, state.get().saved)
        click("Apply tracker policy")
        waitText("Bootstrap changes are pending")
        assertEquals(endpoint, state.get().saved.bootstrap)
        rule.onNodeWithText("Running bootstrap · Library defaults").assertExists()
        click("Use tracker defaults")
        click("Review tracker policy")
        click("Apply tracker policy")
        waitText("Saved bootstrap · Library defaults")
        assertEquals(original, state.get().saved)
    }

    @Test fun coldPreferenceRoundTripsAndStaleReviewCannotReplaceIt() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val before = LocalEngineHolder.trackerPolicy(context)
        assertFalse(before.running)
        assertEquals(LocalAnnouncePolicy(), before.saved)
        val target = LocalAnnouncePolicy(true, false, false, dhtReadOnly = true, dhtPrivacyLookups = true,
            bootstrap = "93.184.216.34:6881")
        try {
            assertTrue(LocalEngineHolder.changeTrackerPolicy(context, before, target))
            assertFalse(LocalEngineHolder.changeTrackerPolicy(context, before, target.copy(allTrackers = true)))
            assertEquals(LocalTrackerReview(target, false, null), LocalEngineHolder.trackerPolicy(context))
            assertNull(LocalEngineHolder.current())
        } finally {
            LocalEngineHolder.changeTrackerPolicy(context, LocalEngineHolder.trackerPolicy(context), before.saved)
        }
    }
}
