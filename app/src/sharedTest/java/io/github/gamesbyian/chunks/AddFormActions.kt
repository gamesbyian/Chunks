package io.github.gamesbyian.chunks

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.ComposeTestRule

/**
 * Interacts with the shared Add form through its stable semantics. Opening a disclosure is
 * safe to repeat and leaves unavailable parts alone.
 */
internal object AddFormActions {
    private fun find(rule: ComposeTestRule, tag: String) = hasTestTag(tag).let { target ->
        fun matches() = rule.onAllNodes(target).fetchSemanticsNodes()
        val visible = matches()
        if (visible.isNotEmpty()) visible.singleOrNull()
        else {
            // Optional controls may be beyond the composed part of a lazy form.
            LazyComposeActions.reveal(rule, target)
            matches().singleOrNull()
        }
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
