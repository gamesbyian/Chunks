package io.github.gamesbyian.chunks

import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LocalAddedHiddenNoticeTest {
    @get:Rule val rule = createComposeRule()

    @Test fun showAllIsTheOnlyActionAndIsExplicit() {
        var cleared = 0
        rule.setContent { ChunksTheme { LocalAddedHiddenNotice(onShowAll = { cleared++ }) } }
        rule.onNodeWithText("hidden by the current search or filter", substring = true).assertExists()
        rule.onNodeWithText("Show all local transfers").performClick()
        assertEquals(1, cleared)
    }
}
