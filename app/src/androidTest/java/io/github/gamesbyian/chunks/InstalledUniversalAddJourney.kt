package io.github.gamesbyian.chunks

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.isSelected
import androidx.compose.ui.test.hasStateDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode

/** Shared installed acceptance for review, a single dispatch, receipt and continuation. */
internal class InstalledUniversalAddJourney(private val rule: ComposeTestRule) {
    private fun reveal(matcher: SemanticsMatcher) {
        val matches = rule.onAllNodes(matcher).fetchSemanticsNodes()
        if (matches.isEmpty()) rule.onNode(hasScrollToIndexAction()).performScrollToNode(matcher)
        LazyComposeActions.reveal(rule, matcher)
    }

    fun activate(tag: String, timeoutMillis: Long = 45_000) =
        LazyComposeActions.activateOnce(rule, hasTestTag(tag), timeoutMillis)

    fun submit() = activate(ChunksSemantics.ADD_SUBMIT)

    fun chooseStopped() = chooseStartPreference(ToggleableState.Off)

    fun chooseStartPreference(expected: ToggleableState) {
        val tag = ChunksSemantics.ADD_START_PREFERENCE
        val start = hasTestTag(tag)
        var state: ToggleableState? = null
        rule.waitUntil(30_000) {
            runCatching {
                reveal(start)
                state = rule.onNode(start).fetchSemanticsNode().config[SemanticsProperties.ToggleableState]
                state != null
            }.getOrDefault(false)
        }
        if (state != expected) activate(tag)
        rule.waitUntil(10_000) {
            runCatching {
                reveal(start)
                rule.onNode(start).fetchSemanticsNode().config[SemanticsProperties.ToggleableState] == expected
            }.getOrDefault(false)
        }
    }

    fun requireSubmitBlocked() {
        val submit = hasTestTag(ChunksSemantics.ADD_SUBMIT)
        rule.onAllNodes(submit).assertCountEquals(1)
        rule.onNode(submit).assertIsNotEnabled()
    }

    fun hasReceiptState(state: String): Boolean = listOf(false, true).any { unmerged ->
        rule.onAllNodes(hasStateDescription(state), useUnmergedTree = unmerged)
            .fetchSemanticsNodes().isNotEmpty()
    }

    /** The person's own verified Add leaves for Transfers by itself. Its receipt stays in Add. */
    fun backToAdd() {
        rule.waitForIdle()
        if (rule.onAllNodes(hasTestTag(ChunksSemantics.TRANSFERS_SCREEN)).fetchSemanticsNodes().isNotEmpty())
            activate(ChunksSemantics.FOOTER_ADD)
    }

    fun awaitAddReceipt(vararg permittedStates: String) {
        val status = hasTestTag(ChunksSemantics.ADD_REMOTE_OPERATION_STATUS)
        rule.waitUntil(45_000) {
            runCatching {
                backToAdd()
                reveal(status)
                permittedStates.any(::hasReceiptState)
            }.getOrDefault(false)
        }
        backToAdd()
    }

    /** Active and uncertain Add summaries appear in the strip. Verified receipts are in Add. */
    fun awaitTransferReceipt(vararg permittedStates: String) {
        val receipt = hasTestTag(ChunksSemantics.TRANSFERS_ADD_RECEIPT)
        val catalog = hasTestTag(ChunksSemantics.TRANSFERS_SCREEN)
        val phrases = mapOf("Adding" to "Adding to", "Added, checking" to "Added to",
            "Present, origin unverified" to "Found on", "Start unverified" to "Start not confirmed",
            "Add unverified" to "Couldn't confirm Add", "Not added" to "Nothing added to")
        rule.waitUntil(45_000) {
            runCatching {
                val notices = rule.onAllNodes(receipt, useUnmergedTree = true).fetchSemanticsNodes()
                if ("Verified" in permittedStates && notices.isEmpty() &&
                    rule.onAllNodes(catalog).fetchSemanticsNodes().isNotEmpty()) return@runCatching true
                permittedStates.mapNotNull(phrases::get).any { prefix ->
                    rule.onAllNodes(receipt and hasText(prefix, substring = true), useUnmergedTree = true)
                        .fetchSemanticsNodes().isNotEmpty()
                }
            }.getOrDefault(false)
        }
    }

    fun viewExactTransfer(environment: String, hash: String) {
        // A finished Add opens Transfers by itself, possibly after this began on Add; follow it there and back.
        rule.waitUntil(45_000) {
            runCatching { backToAdd(); reveal(hasTestTag(ChunksSemantics.ADD_VIEW_TRANSFER)); true }.getOrDefault(false)
        }
        activate(ChunksSemantics.ADD_VIEW_TRANSFER)
        val search = hasTestTag(ChunksSemantics.TRANSFERS_SEARCH)
        val toggles = hasTestTag(ChunksSemantics.TRANSFERS_ENVIRONMENT_TOGGLES)
        val destination = hasTestTag(ChunksSemantics.TRANSFERS_ENVIRONMENT_TOGGLES + "." + environment)
        val selectedClient = hasAnyAncestor(toggles) and isSelected()
        rule.waitUntil(45_000) {
            runCatching {
                reveal(search)
                rule.onNode(search).fetchSemanticsNode().config[SemanticsProperties.EditableText]
                    .text.equals(hash, ignoreCase = true) &&
                    rule.onAllNodes(destination and selectedClient).fetchSemanticsNodes().size == 1 &&
                    rule.onAllNodes(selectedClient).fetchSemanticsNodes().size == 1
            }.getOrDefault(false)
        }
    }
}
