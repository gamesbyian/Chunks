package io.github.gamesbyian.chunks

import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.ComposeTestRule

/** The footer arrives after a short startup read, so a slow emulator may not have drawn it at the first tap. */
internal fun ComposeTestRule.awaitFooter(timeoutMs: Long = 30_000) = waitUntil(timeoutMs) {
    onAllNodes(hasTestTag(ChunksSemantics.FOOTER_CONNECTIONS)).fetchSemanticsNodes(atLeastOneRootRequired = false).size == 1
}
