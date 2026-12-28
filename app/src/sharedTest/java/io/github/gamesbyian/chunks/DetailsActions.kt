package io.github.gamesbyian.chunks

import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction

/** Moves between the focused views of Transfer Details the way a person does, with its own buttons. */
internal object DetailsActions {
    private fun ComposeTestRule.has(tag: String): Boolean = onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().isNotEmpty()

    /** Back to the compact first view. Nothing happens if it is shown already. */
    fun dashboard(rule: ComposeTestRule) {
        rule.waitForIdle()
        if (rule.has(DETAILS_SECTION_BACK)) press(rule, DETAILS_SECTION_BACK)
    }

    fun section(rule: ComposeTestRule, section: DetailsSection) {
        dashboard(rule)
        rule.waitUntil(10_000) { rule.has(section.tag) }
        press(rule, section.tag)
    }

    /** Opens [section] and the further tools it keeps closed at first. */
    fun tools(rule: ComposeTestRule, section: DetailsSection = DetailsSection.FILES) {
        section(rule, section)
        rule.waitUntil(10_000) { rule.has(DETAILS_MORE_TOOLS) }
        press(rule, DETAILS_MORE_TOOLS)
    }

    /** The one view that shows [what], with it scrolled into sight; the dashboard is looked at first. */
    fun find(rule: ComposeTestRule, what: SemanticsMatcher): DetailsSection? {
        fun shown() = rule.onAllNodes(what).fetchSemanticsNodes().isNotEmpty()
        dashboard(rule)
        if (shown()) return null
        for (each in DetailsSection.entries) {
            if (!rule.has(each.tag)) continue
            press(rule, each.tag)
            if (shown()) { rule.onNode(what).performScrollTo(); return each }
            dashboard(rule)
        }
        throw AssertionError("No view of Details shows " + what.description)
    }

    private fun press(rule: ComposeTestRule, tag: String) {
        rule.onNode(hasTestTag(tag)).performScrollTo()
            .performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        rule.waitForIdle()
    }
}
