package io.github.gamesbyian.chunks

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import io.github.gamesbyian.chunks.model.AliasReviewProposal
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class NameProposalSelectionTest {
    @get:Rule val ui = createComposeRule()

    @Test fun editingOrRevokingDismissesTheFullValueReview() {
        val item = AliasReviewProposal("a".repeat(40), "Original.雪.mkv", "Original", "Cleaned", emptyList())
        val allowed = mutableStateOf(true)
        val proposal = mutableStateOf("Edited 雪")
        val generation = mutableStateOf(0L)
        ui.setContent { NameProposalSelection(item, proposal.value, generation.value) { allowed.value } }
        ui.onNodeWithText("Select name text").performClick()
        ui.onNodeWithText(item.originalName).assertExists()
        ui.onNodeWithText("Edited 雪").assertExists()
        ui.runOnIdle { proposal.value = "Second" }
        ui.onNodeWithText("Copy proposed name").assertDoesNotExist()
        ui.onNodeWithText("Select name text").performClick()
        ui.onNodeWithText("Second").assertExists()
        ui.runOnIdle { generation.value++ }
        ui.onNodeWithText("Copy original name").assertDoesNotExist()
        ui.onNodeWithText("Select name text").performClick()
        ui.onNodeWithText("Copy original name").assertExists()
        ui.runOnIdle { allowed.value = false }
        ui.onNodeWithText("Copy original name").assertDoesNotExist()
        ui.onNodeWithText("Select name text").assertIsNotEnabled()
        ui.runOnIdle { allowed.value = true }
        ui.onNodeWithText("Copy original name").assertDoesNotExist()
    }
}
