package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import io.github.gamesbyian.chunks.engine.LocalTransferFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class FinishOrderReviewTest {
    @get:Rule val rule = createComposeRule()

    @Test fun chooseOnlyWantedMembersWithoutChangingTheTorrentSelection() {
        val files = listOf(LocalTransferFile(6, "song.flac", 100L, 0L, true),
            LocalTransferFile(7, "second.flac", 100L, 0L, true),
            LocalTransferFile(8, "notes.pdf", 100L, 0L, true),
            LocalTransferFile(9, "skip.pdf", 100L, 0L, false))
        var confirmed: List<Int>? = null
        rule.setContent {
            ChunksTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    FinishInOrderReview(files, listOf(6, 7), null, false,
                        onConfirm = { _, order -> confirmed = order }, onCancel = {}, twoBands = true)
                }
            }
        }
        fun click(label: String) = rule.onNodeWithText(label).performScrollTo().performClick()
        click("Choose files for this order")
        rule.onNodeWithText("Append file 9 to the order").assertDoesNotExist()
        click("Leave file 6 out of the order")
        click("Append file 8 to the order")
        click("Close file choices")
        rule.onNodeWithText("1. second.flac").assertExists()
        rule.onNodeWithText("2. notes.pdf").assertExists()
        rule.runOnIdle { assertNull(confirmed) }
        click("Start Finish in Order")
        rule.runOnIdle {
            assertEquals(listOf(7, 8), confirmed)
            assertEquals(listOf(true, true, true, false), files.map { it.wanted })
        }
    }

    @Test fun moveAcrossPagesIsDraftOnlyAndUsesExactPath() {
        val files = (0..12).map { LocalTransferFile(it, "Disc $it/song.flac", 100L, 0L, true) }
        var confirmed: List<Int>? = null
        rule.setContent {
            ChunksTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    FinishInOrderReview(files, files.indices.toList(), null, false,
                        onConfirm = { _, order -> confirmed = order }, onCancel = {}, twoBands = true)
                }
            }
        }
        fun click(label: String) = rule.onNodeWithText(label).performScrollTo().performClick()
        click("Next files")
        rule.onNodeWithContentDescription("Choose position for Disc 12/song.flac").performScrollTo().performClick()
        rule.onNodeWithText("Position (1–13)").performScrollTo().performTextInput("1")
        click("Move in draft")
        rule.onNodeWithText("1. Disc 12/song.flac").assertExists()
        rule.onNodeWithText("2. Disc 0/song.flac").assertExists()
        rule.runOnIdle { assertNull(confirmed) }
        click("Start Finish in Order")
        rule.runOnIdle { assertEquals(listOf(12) + (0..11), confirmed) }
        click("Reset order edits")
        rule.onNodeWithText("1. Disc 0/song.flac").assertExists()
    }
}
