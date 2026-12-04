package io.github.gamesbyian.chunks

import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * F13.09: allow overrides are exact, saved durably, never lift an exact block, and the panel offers Allow only for
 * an address the chosen list covers; every answer comes from the port, never an optimistic guess.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w320dp-h1600dp-xxhdpi")
class LocalPeerOverridesTest {
    @get:Rule val rule = createComposeRule()
    private val context = ApplicationProvider.getApplicationContext<android.content.Context>()

    private class Allows(var saved: Set<String> = emptySet(), val writable: Boolean = true) : LocalPeerAllowJournal {
        override fun read() = saved
        override fun write(addresses: Set<String>): Boolean { if (writable) saved = addresses; return writable }
    }

    private class Blocks(val saved: Map<String, Long> = emptyMap()) : LocalPeerBlockJournal {
        override fun read() = saved
        override fun write(blocks: Map<String, Long>) = true
    }

    @Test fun anOverrideIsExactAndNeverLiftsAnExactBlock() {
        val allows = Allows()
        assertTrue(LocalPeerOverrides.allow(null, allows, Blocks(), "10.0.0.0/8", 0) is LocalPeerBlocks.Result.Refused)
        assertTrue(LocalPeerOverrides.allow(null, allows, Blocks(), "peer.example", 0) is LocalPeerBlocks.Result.Refused)
        val blocked = LocalPeerOverrides.allow(null, allows, Blocks(mapOf("203.0.113.9" to LocalPeerBlockStore.FOREVER)),
            "203.0.113.9", 0)
        assertTrue("an exact block is the person's own choice: $blocked", blocked is LocalPeerBlocks.Result.Refused)
        // An exact block that has expired no longer stands in the way.
        assertEquals(LocalPeerBlocks.Result.SavedNotConfirmed,
            LocalPeerOverrides.allow(null, allows, Blocks(mapOf("203.0.113.9" to 5L)), " 203.0.113.9 ", 10))
        assertEquals(setOf("203.0.113.9"), allows.saved)
        assertEquals(LocalPeerBlocks.Result.SavedNotConfirmed, LocalPeerOverrides.allow(null, allows, Blocks(), "2001:DB8::1", 0))
        assertEquals("IPv6 is kept in its canonical form", setOf("203.0.113.9", "2001:db8:0:0:0:0:0:1"), allows.saved)
        val unwritable = Allows(writable = false)
        assertTrue(LocalPeerOverrides.allow(null, unwritable, Blocks(), "198.51.100.1", 0) is LocalPeerBlocks.Result.Refused)
        assertEquals(LocalPeerBlocks.Result.SavedNotConfirmed, LocalPeerOverrides.remove(null, allows, "203.0.113.9"))
        assertEquals(setOf("2001:db8:0:0:0:0:0:1"), allows.saved)
    }

    @Test fun theStoreSurvivesAndDropsAnythingNotAnExactAddress() {
        val store = LocalPeerAllowStore(context)
        assertTrue(store.write(setOf("198.51.100.7")))
        assertEquals(setOf("198.51.100.7"), LocalPeerAllowStore(context).read())
        context.getSharedPreferences(LocalPeerAllowStore.PREFS, 0).edit()
            .putString("allowed", "[\"198.51.100.7\",\"10.0.0.0/8\",\"name\"]").commit()
        assertEquals(setOf("198.51.100.7"), store.read())
    }

    @Test fun aCheckExplainsWhyAndNeverClaimsAnUnreadFilter() {
        assertTrue(LocalPeerOverrides.describe(LocalPeerOverrides.Check("1.2.3.4", null, false, false, true))
            .startsWith("The local engine is not running"))
        assertTrue(LocalPeerOverrides.describe(LocalPeerOverrides.Check("1.2.3.4", true, true, true, true))
            .contains("You blocked this exact address"))
        assertTrue(LocalPeerOverrides.describe(LocalPeerOverrides.Check("1.2.3.4", false, false, true, true))
            .contains("allowed it anyway"))
    }

    private class Port : LocalPeerOverridePort {
        val allowed = linkedSetOf<String>()
        var allows = 0
        override fun allowed() = allowed.toSet()
        override fun allow(address: String, now: Long): LocalPeerBlocks.Result { allows++; allowed += address; return LocalPeerBlocks.Result.Applied }
        override fun remove(address: String): LocalPeerBlocks.Result { allowed -= address; return LocalPeerBlocks.Result.Applied }
        override fun check(address: String, now: Long): LocalPeerOverrides.CheckResult {
            val exact = io.github.gamesbyian.chunks.engine.LocalPeerAddress.canonical(address)
                ?: return LocalPeerOverrides.CheckResult.Refused("Enter one exact IPv4 or IPv6 address, not a range or a name.")
            val listed = exact.startsWith("10.")
            return LocalPeerOverrides.CheckResult.Read(LocalPeerOverrides.Check(exact, listed && exact !in allowed, false, exact in allowed, listed))
        }
    }

    private fun waitText(text: String) = rule.waitUntil(5_000) {
        rule.onAllNodesWithText(text, substring = true, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
    }

    @Test fun allowIsOfferedOnlyForAListedAddressAndReportsTheReadback() {
        val port = Port()
        rule.setContent { LocalPeerFilterOverrides(portFactory = { port }) }
        rule.onNodeWithTag("$OVERRIDE_TAG.input").performTextInput("192.0.2.4")
        rule.onNodeWithTag("$OVERRIDE_TAG.check").assertHeightIsAtLeast(48.dp).performClick()
        waitText("No block and no blocklist entry covers it")
        assertEquals("nothing to allow for an address the list does not cover", 0,
            rule.onAllNodesWithTag("$OVERRIDE_TAG.allow").fetchSemanticsNodes().size)

        rule.onNodeWithTag("$OVERRIDE_TAG.input").performTextClearance()
        rule.onNodeWithTag("$OVERRIDE_TAG.input").performTextInput("10.0.0.0/8")
        rule.onNodeWithTag("$OVERRIDE_TAG.check").performClick()
        waitText("Enter one exact")
        rule.onNodeWithTag("$OVERRIDE_TAG.input").performTextClearance()
        rule.onNodeWithTag("$OVERRIDE_TAG.input").performTextInput("10.1.2.3")
        rule.onNodeWithTag("$OVERRIDE_TAG.check").performClick()
        waitText("Your blocklist covers it.")
        rule.onNodeWithTag("$OVERRIDE_TAG.allow").assertHeightIsAtLeast(48.dp).performClick()
        waitText("10.1.2.3 is allowed although your blocklist covers it")
        assertEquals(1, port.allows)
        rule.waitUntil(5_000) { rule.onAllNodesWithTag("$OVERRIDE_TAG.remove").fetchSemanticsNodes().size == 1 }
        rule.onNodeWithTag("$OVERRIDE_TAG.remove").assertHeightIsAtLeast(48.dp).performClick()
        waitText("no longer allowed")
        assertEquals(emptySet<String>(), port.allowed)
    }
}
