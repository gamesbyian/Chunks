package io.github.gamesbyian.chunks

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.test.performScrollToNode

/**
 * Interacts with the shared Add form through its stable semantics. Opening a disclosure is
 * safe to repeat and leaves unavailable parts alone.
 */
internal object AddFormActions {
    private fun find(rule: ComposeTestRule, tag: String) = rule.onAllNodes(hasTestTag(tag)).let { nodes ->
        if (nodes.fetchSemanticsNodes().isEmpty() &&
            rule.onAllNodes(hasScrollToIndexAction()).fetchSemanticsNodes().size == 1)
            // A lazy form composes only what is near the viewport; absence is an answer here, not a failure.
            try { rule.onNode(hasScrollToIndexAction()).performScrollToNode(hasTestTag(tag)) } catch (_: AssertionError) {}
        rule.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().singleOrNull()
    }

    private fun open(rule: ComposeTestRule, tag: String) {
        rule.waitForIdle()
        if (find(rule, tag)?.config?.getOrNull(SemanticsProperties.StateDescription) != "Collapsed") return
        LazyComposeActions.activateOnce(rule, hasTestTag(tag))
        rule.waitForIdle()
    }

    /** Everything about where the files go. */
    fun place(rule: ComposeTestRule) = open(rule, ADD_CHANGE_PLACE)

    /** Name, artwork, order, seeding, labels and technical details. */
    fun options(rule: ComposeTestRule) = open(rule, ADD_MORE_OPTIONS)

    fun awaitReviewedSource(rule: ComposeTestRule, timeoutMs: Long = 20_000) {
        rule.waitUntil(timeoutMs) {
            rule.onAllNodes(hasTestTag(ADD_CHOSEN_SOURCE)).fetchSemanticsNodes(atLeastOneRootRequired = false).size == 1
        }
    }

    fun awaitDestination(rule: ComposeTestRule, destination: String, timeoutMs: Long = 20_000) {
        val exact = hasTestTag(ChunksSemantics.ADD_REMOTE_SAVE_TO) and hasText(destination)
        rule.waitUntil(timeoutMs) {
            rule.onAllNodes(exact).fetchSemanticsNodes(atLeastOneRootRequired = false).size == 1
        }
    }

    fun source(rule: ComposeTestRule) {
        rule.waitForIdle()
        if (find(rule, ADD_CHANGE_SOURCE) != null) LazyComposeActions.activateOnce(rule, hasTestTag(ADD_CHANGE_SOURCE))
        rule.waitForIdle()
    }
}
