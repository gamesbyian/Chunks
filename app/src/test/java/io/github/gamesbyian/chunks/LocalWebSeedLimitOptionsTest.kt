package io.github.gamesbyian.chunks

import android.content.Context
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LocalWebSeedLimitOptionsTest {
    @get:Rule val rule = createComposeRule()

    private fun waitText(text: String) = rule.waitUntil(5_000) {
        rule.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()
    }

    @Test fun coldReviewRejectsUnlimitedStaleAndCancelledDrafts() {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val before = LocalEngineHolder.webSeedReview(app)
        assertEquals(WebSeedLimitReview(3, null, null), before)
        assertFalse(LocalEngineHolder.changeWebSeedLimit(app, before, 0))
        assertFalse(LocalEngineHolder.changeWebSeedLimit(app, before, 21))
        try {
            rule.setContent { LocalWebSeedLimitOptions(Modifier.verticalScroll(rememberScrollState())) }
            waitText("Saved · 3 per transfer")
            val input = rule.onNodeWithTag("local.webSeedLimit.value")
            fun click(label: String) = rule.onNodeWithText(label).performScrollTo().performClick()
            input.performTextReplacement("0")
            rule.onNodeWithText("Review web seed limit").assertDoesNotExist()
            input.performTextReplacement("2")
            click("Review web seed limit")
            click("Cancel")
            assertEquals(before, LocalEngineHolder.webSeedReview(app))
            click("Review web seed limit")
            click("Apply web seed limit")
            waitText("Web seed limit saved.")
            assertFalse(LocalEngineHolder.changeWebSeedLimit(app, before, 1))
            assertEquals(WebSeedLimitReview(2, null, null), LocalEngineHolder.webSeedReview(app))
            click("Use web seed default")
            click("Review web seed limit")
            click("Apply web seed limit")
            waitText("Saved · 3 per transfer")
            assertEquals(before, LocalEngineHolder.webSeedReview(app))
        } finally {
            LocalEngineHolder.changeWebSeedLimit(app, LocalEngineHolder.webSeedReview(app), before.saved)
        }
    }
}
