package io.github.gamesbyian.chunks

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.seeding.RateLimit
import io.github.gamesbyian.chunks.seeding.SeedingPolicy
import io.github.gamesbyian.chunks.seeding.SeedingRule
import io.github.gamesbyian.chunks.seeding.SeedingRuleStore
import java.math.BigDecimal
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PortableSeedingTemplateTest {
    @get:Rule val rule = createComposeRule()
    private val original = SeedingRule("old-identity", "private custom label", true, setOf("tracker.example.org"),
        true, SeedingPolicy(BigDecimal("1.5"), 3600, 172800, RateLimit(3000, RateLimit.Unit.KBIT),
            SeedingPolicy.Combine.ALL), setOf("other-private-account"), true, setOf("old-account"))

    @Test fun onlyConditionsAndPolicyRoundTripAndNewDraftNeverInheritsScope() {
        val text = requireNotNull(PortableSeedingTemplate.encode(original))
        listOf("old-identity", "private custom label", "other-private-account", "old-account",
            "includeFuture", "environments").forEach { assertFalse(text.contains(it)) }
        val template = requireNotNull(PortableSeedingTemplate.decode(text))
        assertEquals(original.trackerDomains, template.domains)
        assertEquals(original.policy, template.policy)
        assertEquals(original.privateOnly, template.privateOnly)
        val draft = template.draft(setOf("local", "new-profile"))
        assertNotEquals(original.id, draft.id)
        assertTrue(draft.environments.isEmpty())
        assertFalse(draft.includeFutureEnvironments)
        assertFalse(draft.appliesTo("local"))
        assertFalse(draft.appliesTo("new-profile"))
        assertEquals(setOf("local", "new-profile"), draft.knownEnvironments)
    }

    @Test fun refusesInjectedScopesUnsafeHostsAndUnrepresentableDurations() {
        val text = requireNotNull(PortableSeedingTemplate.encode(original))
        assertNull(PortableSeedingTemplate.decode(text.replaceFirst("{", "{\"includeFuture\":true,")))
        assertNull(PortableSeedingTemplate.decode(text.replace("tracker.example.org", "tracker.example.org/announce?passkey=secret")))
        assertNull(PortableSeedingTemplate.decode(text.replace("172800", "172801")))
        assertNull(PortableSeedingTemplate.decode(text.replace("1.5", "1e99999999")))
        assertNull(PortableSeedingTemplate.decode("x".repeat(PortableSeedingTemplate.MAX_CHARS + 1)))
        assertNull(PortableSeedingTemplate.encode(original.copy(trackerDomains = setOf("https://tracker.example.org/key"))))
    }

    @Test fun actualImportOpensUnassignedEditorAndSavingRequiresClientChoice() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val store = SeedingRuleStore(context)
        val local = SeedingEnvironment.local()
        val remote = SeedingEnvironment.server("https://box.example/RPC2", "user")
        assertTrue(store.load().rules.isEmpty())
        rule.setContent { ChunksTheme { SeedingRulesScreen(listOf(local, remote)) {} } }
        rule.onNodeWithText("Import seeding template").performScrollTo().performClick()
        rule.onNode(hasSetTextAction() and hasText("Seeding template text")).performScrollTo()
            .performTextReplacement(requireNotNull(PortableSeedingTemplate.encode(original)))
        rule.onNodeWithText("Review imported seeding template").performScrollTo().performClick()
        rule.onNodeWithText("Choose at least one client.").assertExists()
        rule.onNodeWithText("Save rule").performScrollTo().assertIsNotEnabled()
        assertTrue(store.load().rules.isEmpty())
        rule.onNodeWithText(remote.label).performScrollTo().performClick()
        rule.onNodeWithText("Save rule").performScrollTo().assertIsEnabled().performClick()
        rule.waitUntil(5_000) { store.load().rules.isNotEmpty() }
        val stored = store.load().rules.single()
        assertEquals(setOf(remote.id), stored.environments)
        assertFalse(stored.includeFutureEnvironments)
        assertEquals(original.policy, stored.policy)
        assertFalse(io.github.gamesbyian.chunks.seeding.RemoteSeeding.EnforcementSwitch(context).enabled(remote.id))
    }
}
