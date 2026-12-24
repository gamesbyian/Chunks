package io.github.gamesbyian.chunks

import android.content.Context
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.assertTextContains
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.model.SmartRoutingPolicyStore
import io.github.gamesbyian.chunks.model.SmartRoutingPreview
import io.github.gamesbyian.chunks.routing.RoutingCondition
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xxhdpi")
class SmartRoutingSettingsScreenTest {
    @get:Rule val compose = createComposeRule()
    private val context get() = ApplicationProvider.getApplicationContext<Context>()
    private val wood = "b".repeat(64)

    @Before fun clearIsolatedRoutingPolicy() {
        assertTrue(context.getSharedPreferences("chunks-smart-routing-policy", Context.MODE_PRIVATE)
            .edit().clear().commit())
    }

    @Test fun editRulePersistsSameIdentityPriorityAndConfidence() {
        val store = SmartRoutingPolicyStore(context)
        val initial = SmartRoutingPreview.Rule("tv-rule", 11, SmartRoutingPreview.Kind.TV, 92, "local")
        assertEquals(SmartRoutingPolicyStore.Save.SAVED, store.save(0L,
            SmartRoutingPolicyStore.Policy(enabled = true, rules = listOf(initial))))
        compose.setContent {
            ChunksTheme {
                SmartRoutingSettingsScreen(
                    targets = listOf(SmartRoutingTargetChoice("local", "Local"),
                        SmartRoutingTargetChoice(wood, "Wood")),
                    onBack = {}
                )
            }
        }
        compose.waitUntil(5_000) {
            compose.onAllNodesWithText("1. TV episode → Local").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("Edit").performScrollTo().performClick()
        compose.onNodeWithText("Audiobook").performScrollTo().performClick()
        compose.onNodeWithText("Wood").performScrollTo().performClick()
        compose.onNodeWithText("Save changes").performScrollTo().performClick()
        compose.waitUntil(5_000) {
            (SmartRoutingPolicyStore(context).read() as? SmartRoutingPolicyStore.Read.Ready)
                ?.revision == 2L
        }
        val persisted = (SmartRoutingPolicyStore(context).read() as SmartRoutingPolicyStore.Read.Ready)
            .policy.rules.single()
        assertEquals(initial.id, persisted.id)
        assertEquals(initial.priority, persisted.priority)
        assertEquals(initial.minimumConfidence, persisted.minimumConfidence)
        assertEquals(SmartRoutingPreview.Kind.AUDIOBOOK, persisted.kind)
        assertEquals(wood, persisted.targetEnvironmentId)
        compose.waitUntil(5_000) {
            compose.onAllNodesWithText("1. Audiobook → Wood").fetchSemanticsNodes().isNotEmpty()
        }
        // Removing a rule while editing it must not leave a stale Save action.
        compose.onNodeWithText("Edit").performScrollTo().performClick()
        compose.onNodeWithText("Remove").performScrollTo().performClick()
        compose.waitUntil(5_000) {
            compose.onAllNodesWithText("New rule").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("Save changes").assertDoesNotExist()
        compose.onNodeWithText("New rule").assertExists()
        assertTrue((SmartRoutingPolicyStore(context).read() as SmartRoutingPolicyStore.Read.Ready)
            .policy.rules.isEmpty())
    }

    @Test fun tryANameExplainsTheRuleWithoutSavingAnything() {
        val store = SmartRoutingPolicyStore(context)
        assertEquals(SmartRoutingPolicyStore.Save.SAVED, store.save(0L, SmartRoutingPolicyStore.Policy(
            enabled = true, rules = listOf(SmartRoutingPreview.Rule("books", 1, SmartRoutingPreview.Kind.BOOK, 60, wood)))))
        compose.setContent {
            ChunksTheme {
                SmartRoutingSettingsScreen(
                    targets = listOf(SmartRoutingTargetChoice("local", "Local"), SmartRoutingTargetChoice(wood, "Wood")),
                    onBack = {})
            }
        }
        compose.waitUntil(5_000) { compose.onAllNodesWithText("Try a name").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("chunks.smart_routing.try").performScrollTo()
            .performTextReplacement("Collection\nCollection/One.epub\nCollection/Two.epub")
        compose.onNodeWithTag("chunks.smart_routing.try_result").performScrollTo()
            .assertTextContains("Rule 1 suggests Wood", substring = true)
        compose.onNodeWithTag("chunks.smart_routing.try").performTextReplacement("Show.S01E02.mkv")
        compose.onNodeWithTag("chunks.smart_routing.try_result")
            .assertTextContains("No rule is sure enough, so Add asks", substring = true)
        assertEquals("explaining never saves", 1L,
            (SmartRoutingPolicyStore(context).read() as SmartRoutingPolicyStore.Read.Ready).revision)
    }

    @Test fun fileConditionCanDriveTheSavedRuleAndTheSameOfflinePreview() {
        val store = SmartRoutingPolicyStore(context)
        assertEquals(SmartRoutingPolicyStore.Save.SAVED, store.save(0L, SmartRoutingPolicyStore.Policy(enabled = true)))
        compose.setContent {
            ChunksTheme {
                SmartRoutingSettingsScreen(listOf(SmartRoutingTargetChoice("local", "Local"),
                    SmartRoutingTargetChoice(wood, "Wood")), onBack = {})
            }
        }
        compose.waitUntil(5_000) { compose.onAllNodesWithText("New rule").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("File extension").performScrollTo().performClick()
        compose.onNodeWithTag("chunks.smart_routing.condition_value").performScrollTo().performTextReplacement("iso")
        compose.onNodeWithText("Add condition").performScrollTo().performClick()
        compose.onNodeWithText("Wood").performScrollTo().performClick()
        val savedRuleLabel = "1. Matching conditions → Wood"
        compose.onNodeWithText(savedRuleLabel).assertDoesNotExist()
        compose.onNodeWithText("Add rule").performScrollTo().performClick()
        compose.waitUntil(5_000) { (store.read() as? SmartRoutingPolicyStore.Read.Ready)?.revision == 2L }
        val rule = (store.read() as SmartRoutingPolicyStore.Read.Ready).policy.rules.single()
        assertEquals(listOf(RoutingCondition.Extension("iso")), rule.conditions)
        assertEquals(wood, rule.targetEnvironmentId)
        // The store commit and the screen's subsequent IO reload are separate.
        // Observe the newly saved row and completed draft reset before entering
        // the preview. Never repeat Save or wait for the expected preview text.
        fun savedRuleRendered(): Boolean =
            compose.onAllNodesWithText(savedRuleLabel).fetchSemanticsNodes().size == 1 &&
                compose.onAllNodesWithText("File extension · iso").fetchSemanticsNodes().size == 1 &&
                compose.onAllNodesWithText("Remove condition").fetchSemanticsNodes().isEmpty()
        val alreadyRendered = savedRuleRendered()
        println("CHUNKS_SMART_ROUTING_READY: rendered_after_commit=$alreadyRendered")
        compose.waitUntil(5_000) { savedRuleRendered() }
        compose.onNodeWithTag("chunks.smart_routing.try").performScrollTo().performTextReplacement("Sample\nImages/sample.iso")
        compose.onNodeWithTag("chunks.smart_routing.try_result").performScrollTo()
            .assertTextContains("Rule 1 suggests Wood", substring = true)
        assertEquals(2L, (store.read() as SmartRoutingPolicyStore.Read.Ready).revision)
    }

    @Test fun aPrivateTorrentRuleIsChosenWithButtonsAndTriedBothWays() {
        val store = SmartRoutingPolicyStore(context)
        assertEquals(SmartRoutingPolicyStore.Save.SAVED, store.save(0L, SmartRoutingPolicyStore.Policy(enabled = true)))
        compose.setContent {
            ChunksTheme { SmartRoutingSettingsScreen(listOf(SmartRoutingTargetChoice(wood, "Wood")), onBack = {}) }
        }
        compose.waitUntil(5_000) { compose.onAllNodesWithText("New rule").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Private torrent").performScrollTo().performClick()
        compose.onNodeWithTag("chunks.smart_routing.condition_value").assertDoesNotExist()
        compose.onNodeWithText("Private").performScrollTo().performClick()
        compose.onNodeWithText("Add condition").performScrollTo().performClick()
        compose.onNodeWithText("Wood").performScrollTo().performClick()
        compose.onNodeWithText("Add rule").performScrollTo().performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithText("1. Matching conditions → Wood").fetchSemanticsNodes().isNotEmpty() }
        assertEquals(listOf(RoutingCondition.PrivateTorrent(true)),
            (store.read() as SmartRoutingPolicyStore.Read.Ready).policy.rules.single().conditions)
        compose.onNodeWithTag("chunks.smart_routing.try").performScrollTo().performTextReplacement("Album")
        fun says(text: String) = compose.onNodeWithTag("chunks.smart_routing.try_result").performScrollTo().assertTextContains(text, substring = true)
        says("Missing evidence: privacy")
        compose.onNodeWithText("Try as private").performScrollTo().performClick()
        says("Rule 1 suggests Wood")
        compose.onNodeWithText("Try as public").performScrollTo().performClick()
        says("No rule is sure enough")
    }
}
