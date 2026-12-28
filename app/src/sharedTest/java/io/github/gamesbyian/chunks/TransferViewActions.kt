package io.github.gamesbyian.chunks

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction

/** The Filter, sort and display window of Transfers, and the tools menu beside Find files. */
internal object TransferViewActions {
    private val inWindow = hasAnyAncestor(hasTestTag(ChunksSemantics.MODAL))
    private fun reach(rule: ComposeTestRule, tag: String) {
        val node = hasTestTag(tag)
        rule.waitUntil(20_000) {
            runCatching { rule.onNode(hasScrollToIndexAction()).performScrollToNode(node) }
            rule.onAllNodes(node).fetchSemanticsNodes().size == 1
        }
        rule.onNode(node).performSemanticsAction(SemanticsActions.OnClick)
    }

    fun open(rule: ComposeTestRule, tab: TransferViewTab = TransferViewTab.FILTER) {
        reach(rule, ChunksSemantics.TRANSFERS_FILTER_SORT)
        tab(rule, tab)
    }
    fun tab(rule: ComposeTestRule, tab: TransferViewTab) {
        rule.waitUntil(10_000) { rule.onAllNodes(hasTestTag("transfers-view-tab.${tab.name}")).fetchSemanticsNodes().isNotEmpty() }
        rule.onNode(hasTestTag("transfers-view-tab.${tab.name}")).performSemanticsAction(SemanticsActions.OnClick)
        rule.waitForIdle()
    }
    fun choose(rule: ComposeTestRule, text: String) =
        rule.onNode(hasText(text) and hasClickAction() and inWindow).performScrollTo().performClick()
    fun apply(rule: ComposeTestRule) {
        rule.onNode(hasTestTag(ChunksSemantics.MODAL_APPLY)).performClick()
        rule.waitForIdle()
    }
    fun close(rule: ComposeTestRule) {
        rule.onNode(hasTestTag(ChunksSemantics.MODAL_CLOSE)).performClick()
        rule.waitForIdle()
    }
    /** One item of the list menu, by its tag. */
    fun tool(rule: ComposeTestRule, tag: String) {
        reach(rule, "transfers-list-menu")
        rule.waitUntil(10_000) { rule.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().isNotEmpty() }
        rule.onNode(hasTestTag(tag)).performClick()
        rule.waitForIdle()
    }
}
