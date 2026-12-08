package io.github.gamesbyian.chunks.media.ui

import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.DetailCopyOwner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PlexNameCheckTest {
    @get:Rule val rule = createComposeRule()

    @Test fun nothingIsShownUntilAskedThenBucketsAndSuggestionsArePreviewOnly() {
        val paths = listOf(
            "Show/Staffel 01/Show.S01E01.1080p.mkv",
            "Show/Season 01/Show.1x02.mkv",
            "Show/Season 01/Show.S01E03.en.srt",
            "Show/Season 01/Show.S01E04.mkv")
        rule.setContent { PlexNameCheck("a".repeat(40), paths) }
        assertEquals(0, rule.onAllNodesWithTag("chunks.details.plex_check.result").fetchSemanticsNodes().size)
        rule.onNodeWithTag("chunks.details.plex_check").performClick()
        rule.waitUntil(5_000) { rule.onAllNodesWithTag("chunks.details.plex_check.summary").fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithTag("chunks.details.plex_check.summary")
            .assertTextEquals("Safe minimal fix: 1 · Needs review: 1 · Already compatible: 1 · Unsupported: 1")
        rule.onNodeWithText("Nothing was renamed", substring = true).assertExists()
        assertEquals(2, rule.onAllNodesWithTag("chunks.details.plex_check.row").fetchSemanticsNodes().size)
        rule.onNodeWithText("Suggested: Show/Season 01/Show.S01E01.1080p.mkv").assertExists()
        rule.onNodeWithText("Suggested: Show/Season 01/Show.s01e02.mkv").assertExists()
    }

    @Test fun suggestionCopiesItsExactPrivatePathWhileTheReviewedSourceIsCurrent() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        var current = true
        val source = listOf("Café/Staffel 01/Show.S01E01.1080p.mkv")
        rule.setContent { PlexNameCheck("torrent", source, DetailCopyOwner("verified file list") { current }) }
        rule.onNodeWithTag("chunks.details.plex_check").performClick()
        val copy = rule.onNodeWithText("Copy suggested path")
        rule.waitUntil(5_000) {
            runCatching { copy.fetchSemanticsNode() }.isSuccess
        }
        val cached = requireNotNull(copy.fetchSemanticsNode().config[SemanticsActions.OnClick].action)
        copy.performClick()
        rule.runOnIdle {
            val expected = "Café/Season 01/Show.S01E01.1080p.mkv"
            assertEquals(expected, clipboard.primaryClip?.getItemAt(0)?.text?.toString())
            assertTrue(clipboard.primaryClipDescription?.extras?.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE) == true)
            current = false
            clipboard.setPrimaryClip(android.content.ClipData.newPlainText("test", "unchanged clipboard"))
            cached()
            assertEquals("unchanged clipboard", clipboard.primaryClip?.getItemAt(0)?.text?.toString())
        }
    }

    @Test fun anEmptyFileListCannotBeChecked() {
        rule.setContent { PlexNameCheck("b".repeat(40), emptyList()) }
        rule.onNodeWithTag("chunks.details.plex_check").assertIsNotEnabled()
    }
}
