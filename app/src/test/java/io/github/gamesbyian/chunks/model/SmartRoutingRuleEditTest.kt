package io.github.gamesbyian.chunks.model

import org.junit.Assert.*
import org.junit.Test

class SmartRoutingRuleEditTest {
    private val original = SmartRoutingPreview.Rule(
        id = "existing-tv-rule", priority = 9, kind = SmartRoutingPreview.Kind.TV,
        minimumConfidence = 92, targetEnvironmentId = "local"
    )
    private val sibling = SmartRoutingPreview.Rule(
        id = "keep-movies", priority = 2, kind = SmartRoutingPreview.Kind.MOVIE,
        minimumConfidence = 65, targetEnvironmentId = "local"
    )

    @Test fun thresholdEditsUseTheSameDecisionForPreviewAndAddWithoutChangingPriority() {
        val before = listOf(original, sibling)
        fun draft(value: Int) = SmartRoutingRuleEdit.draft(before, original.id, "ignored", original.kind,
            original.targetEnvironmentId, emptyList(), value)
        assertNull(draft(-1))
        assertNull(draft(101))
        for (value in listOf(0, 96, 97, 100)) {
            val rules = requireNotNull(draft(value))
            assertEquals(listOf(original.copy(minimumConfidence = value), sibling), rules)
            val policy = SmartRoutingPolicyStore.Policy(enabled = true, rules = rules)
            val result = SmartRoutingAddSuggestion.explain(policy, "Show.S01E01.mkv", listOf("local" to "Phone"))
            assertEquals(value <= 96, requireNotNull(result).contains("suggests Phone"))
        }
    }

    @Test fun previewUsesFinalPriorityWithoutChangingTheSavedRules() {
        val before = listOf(original, sibling)
        val next = requireNotNull(SmartRoutingRuleEdit.draft(before, null, "new", SmartRoutingPreview.Kind.BOOK, "local", emptyList()))
        assertEquals(listOf(3, 2, 1), next.map { it.priority })
        assertEquals(listOf(9, 2), before.map { it.priority })
        assertEquals(60, next.last().minimumConfidence)
        assertNull(SmartRoutingRuleEdit.draft(before, "stale", "new", SmartRoutingPreview.Kind.BOOK, "local", emptyList()))
        assertNull(SmartRoutingRuleEdit.draft(before, null, "new", null, "local", emptyList()))
        val targets = listOf("local" to "This device")
        val policy = SmartRoutingPolicyStore.Policy(enabled = true, rules = next)
        assertTrue(SmartRoutingAddSuggestion.explain(policy, "Novel\nNovel.epub", targets)!!.contains("Rule 3 suggests This device"))
    }

    @Test fun editKeepsStableIdentityPrecedenceAndThreshold() {
        val updated = requireNotNull(SmartRoutingRuleEdit.replace(
            listOf(original, sibling), original.id,
            SmartRoutingPreview.Kind.AUDIOBOOK, "a".repeat(64)))
        assertEquals(original.id, updated[0].id)
        assertEquals(original.priority, updated[0].priority)
        assertEquals(original.minimumConfidence, updated[0].minimumConfidence)
        assertEquals(SmartRoutingPreview.Kind.AUDIOBOOK, updated[0].kind)
        assertEquals("a".repeat(64), updated[0].targetEnvironmentId)
        assertEquals(sibling, updated[1])
    }

    @Test fun editingMissingRuleCannotAccidentallyAppendOrOverwriteAnother() {
        val existing = listOf(original, sibling)
        assertNull(SmartRoutingRuleEdit.replace(
            existing, "removed-rule", SmartRoutingPreview.Kind.GAME, "local"))
        assertEquals(listOf(original, sibling), existing)
    }
}
