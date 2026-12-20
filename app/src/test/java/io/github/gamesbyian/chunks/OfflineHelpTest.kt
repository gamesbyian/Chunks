package io.github.gamesbyian.chunks

import android.content.Intent
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class OfflineHelpTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    @Test fun topicsOpenOneAtATimeAndUseClientNotServerTerminology() {
        rule.setContent { ChunksTheme { Column(Modifier.verticalScroll(rememberScrollState())) { OfflineHelpPanel() } } }
        assertEquals(0, rule.onAllNodesWithTag("chunks.options.offline_help.topic").fetchSemanticsNodes().size)
        rule.onNodeWithTag("chunks.options.offline_help").assertHeightIsAtLeast(48.dp).performClick()
        assertEquals(OfflineHelp.topics.size, rule.onAllNodesWithTag("chunks.options.offline_help.topic").fetchSemanticsNodes().size)
        rule.onNodeWithText("Checking and repairing a stopped transfer").performScrollTo().performClick()
        rule.onNodeWithText("Find moved files", substring = true).assertExists()
        rule.onNodeWithText("Discover").performScrollTo().performClick()
        assertEquals(1, rule.onAllNodesWithTag("chunks.options.offline_help.body").fetchSemanticsNodes().size)
        rule.onNodeWithText("Discovery is off until you enable it", substring = true).assertExists()
        // AGENTS terminology: a remote BitTorrent program is a remote client, never a "server".
        OfflineHelp.topics.forEach { assertFalse(it.title, (it.title + it.body).contains("server", ignoreCase = true)) }
    }

    @Test fun offlineSearchFindsBodyTermsAndClearsThePreviousSelection() {
        rule.setContent { ChunksTheme { Column(Modifier.verticalScroll(rememberScrollState())) { OfflineHelpPanel() } } }
        rule.onNodeWithTag("chunks.options.offline_help").performClick()
        rule.onNodeWithTag("chunks.options.offline_help.search").performTextInput("fingerprnt SFTP")
        assertEquals(1, rule.onAllNodesWithTag("chunks.options.offline_help.topic").fetchSemanticsNodes().size)
        rule.onNodeWithText("Resume an interrupted SFTP delivery").performClick()
        rule.onNodeWithText("Copy this help topic").assertExists()
        rule.onNodeWithText("Clear help search").performClick()
        rule.onNodeWithText("Copy this help topic").assertDoesNotExist()
        assertEquals(OfflineHelp.topics.size, rule.onAllNodesWithTag("chunks.options.offline_help.topic").fetchSemanticsNodes().size)
        rule.runOnIdle { assertNull(shadowOf(rule.activity).nextStartedActivity) }
    }

    @Test fun officialReleasesOpenExternallyOnlyAfterAnExplicitTap() {
        rule.setContent { ChunksTheme { ProjectReleaseNotes() } }
        rule.runOnIdle { assertNull(shadowOf(rule.activity).nextStartedActivity) }
        rule.onNodeWithText("Open published releases in browser").assertHeightIsAtLeast(48.dp).performClick()
        rule.runOnIdle {
            val handoff = shadowOf(rule.activity).nextStartedActivity
            assertEquals(Intent.ACTION_VIEW, handoff.action)
            assertEquals("https://github.com/gamesbyian/Chunks/releases", handoff.dataString)
            assertEquals(setOf(Intent.CATEGORY_BROWSABLE), handoff.categories)
            assertNull(handoff.extras)
            assertNull(handoff.type)
        }
    }

    @Test fun whatsNewIsNewestFirstDatedAndCollapsedUntilOpened() {
        rule.setContent { ChunksTheme { WhatsNewPanel() } }
        rule.onNodeWithText(OfflineHelp.whatsNew.first().date).assertDoesNotExist()
        rule.onNodeWithTag("chunks.options.whats_new").assertHeightIsAtLeast(48.dp).performClick()
        rule.onNodeWithText(OfflineHelp.whatsNew.first().date).assertExists()
        val dates = OfflineHelp.whatsNew.map { it.date }
        assertEquals("newest first, no repeats", dates.distinct().sortedDescending(), dates)
        OfflineHelp.whatsNew.forEach { r ->
            assertTrue(r.date, Regex("\\d{4}-\\d{2}-\\d{2}").matches(r.date) && r.changes.isNotEmpty())
            r.changes.forEach { assertFalse(it, it.contains("server", ignoreCase = true)) }
        }
    }
}
