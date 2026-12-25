package io.github.gamesbyian.chunks

import android.content.Context
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.model.SmartRoutingPolicyStore
import io.github.gamesbyian.chunks.model.SmartRoutingPreview
import io.github.gamesbyian.chunks.routing.RoutingCondition
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xxhdpi")
class SmartRoutingTemplateTest {
    @get:Rule val compose = createComposeRule()
    private val original = SmartRoutingPreview.Rule("private-id", 99, SmartRoutingPreview.Kind.TV, 92,
        "a".repeat(64), listOf(RoutingCondition.Extension("mkv"), RoutingCondition.MinimumBytes(123)))

    @Test fun conditionsAndConfidenceRoundTripWithoutClientOrActivation() {
        val text = requireNotNull(SmartRoutingTemplate.encode(original))
        assertFalse(text.contains(original.id))
        assertFalse(text.contains(original.targetEnvironmentId))
        assertFalse(text.contains("priority"))
        val result = requireNotNull(SmartRoutingTemplate.decode(text))
        assertEquals(original.kind, result.kind)
        assertEquals(original.minimumConfidence, result.minimumConfidence)
        assertEquals(original.conditions, result.conditions)
        val several = original.copy(conditions = listOf(RoutingCondition.AnyOf(listOf(RoutingCondition.NameContains("2160p"),
            RoutingCondition.NameContains("1080p"))), RoutingCondition.MaximumFiles(40)))
        assertEquals(several.conditions, SmartRoutingTemplate.decode(requireNotNull(SmartRoutingTemplate.encode(several)))?.conditions)
        assertNull(SmartRoutingTemplate.decode(text.replaceFirst("{", "{\"target\":\"local\",")))
        assertNull(SmartRoutingTemplate.decode(text.replace("92", "101")))
    }

    @Test fun importingRequiresExplicitNewDestinationAndPreservesConfidence() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        assertTrue(context.getSharedPreferences("chunks-smart-routing-policy", Context.MODE_PRIVATE).edit().clear().commit())
        val store = SmartRoutingPolicyStore(context)
        assertEquals(SmartRoutingPolicyStore.Save.SAVED, store.save(0L, SmartRoutingPolicyStore.Policy(enabled = false)))
        val destination = "b".repeat(64)
        compose.setContent {
            ChunksTheme { SmartRoutingSettingsScreen(listOf(SmartRoutingTargetChoice("local", "Local"),
                SmartRoutingTargetChoice(destination, "Wood")), onBack = {}) }
        }
        compose.waitUntil(5_000) { compose.onAllNodesWithText("Import routing template").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Import routing template").performScrollTo().performClick()
        compose.onNode(hasSetTextAction() and hasText("Routing template text")).performScrollTo()
            .performTextReplacement(requireNotNull(SmartRoutingTemplate.encode(original)))
        compose.onNodeWithText("Review imported routing template").performScrollTo().performClick()
        compose.onNodeWithTag("chunks.smart_routing.confidence").assertTextContains("92")
        compose.onNodeWithText("Add rule").performScrollTo().assertIsNotEnabled()
        assertEquals(1L, (store.read() as SmartRoutingPolicyStore.Read.Ready).revision)
        compose.onNodeWithText("Wood").performScrollTo().performClick()
        compose.onNodeWithText("Add rule").performScrollTo().assertIsEnabled().performClick()
        compose.waitUntil(5_000) { (store.read() as? SmartRoutingPolicyStore.Read.Ready)?.revision == 2L }
        val policy = (store.read() as SmartRoutingPolicyStore.Read.Ready).policy
        val rule = policy.rules.single()
        assertFalse(policy.enabled)
        assertNotEquals(original.id, rule.id)
        assertEquals(destination, rule.targetEnvironmentId)
        assertEquals(original.minimumConfidence, rule.minimumConfidence)
        assertEquals(original.conditions, rule.conditions)
    }
}
