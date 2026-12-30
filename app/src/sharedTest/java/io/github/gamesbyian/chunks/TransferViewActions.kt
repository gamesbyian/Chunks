package io.github.gamesbyian.chunks

import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo

/** The Filter, sort and display window of Transfers, and the tools menu beside Find files. */
internal object TransferViewActions {
    private val inWindow = hasAnyAncestor(hasTestTag(ChunksSemantics.MODAL))
    fun open(rule: ComposeTestRule, tab: TransferViewTab = TransferViewTab.FILTER) {
        LazyComposeActions.activateOnce(rule, hasTestTag(ChunksSemantics.TRANSFERS_FILTER_SORT), timeoutMillis = 20_000)
        tab(rule, tab)
    }
    fun tab(rule: ComposeTestRule, tab: TransferViewTab) {
        LazyComposeActions.activateOnce(rule, hasTestTag("transfers-view-tab.${tab.name}"), timeoutMillis = 10_000,
            scrollToTarget = false)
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
        LazyComposeActions.activateOnce(rule, hasTestTag("transfers-list-menu"), timeoutMillis = 20_000)
        rule.waitUntil(10_000) { rule.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().isNotEmpty() }
        rule.onNode(hasTestTag(tag)).performClick()
        rule.waitForIdle()
    }
}
