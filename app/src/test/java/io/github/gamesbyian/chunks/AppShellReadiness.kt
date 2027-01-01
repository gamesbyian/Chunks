package io.github.gamesbyian.chunks

import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.ComposeTestRule

/**
 * The shell opens saved connections on an IO thread that Compose's idling does not see, so
 * waitForIdle() can return while "Loading saved connections…" is still shown. Call this after
 * the app is first shown and after each recreation, before touching it.
 */
internal fun ComposeTestRule.awaitAppShell() {
    waitUntil(30_000) {
        onAllNodes(hasTestTag(ChunksSemantics.FOOTER_CONNECTIONS), useUnmergedTree = true)
            .fetchSemanticsNodes().isNotEmpty()
    }
    waitForIdle()
}
