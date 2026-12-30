package io.github.gamesbyian.chunks

import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SelectScreenTextTest {
    @get:Rule val rule = createComposeRule()

    private fun clip() = ApplicationProvider.getApplicationContext<Context>()
        .getSystemService(ClipboardManager::class.java).primaryClip?.getItemAt(0)?.text?.toString()

    private fun inReview(text: String) = hasText(text) and hasAnyAncestor(isDialog())

    @Test fun listsShownInformationWithoutLabelsEditorsOrSecretsAndCopiesWithoutActing() {
        var opened = 0
        var pressed = 0
        rule.setContent {
            Column {
                SelectTextAction()
                Column(Modifier.semantics { selectTextRegion = true }) {
                    Column(Modifier.clickable { opened++ }) {
                        Text("Ubuntu 24.04 — désktop.iso")
                        Text("/srv/downloads/a very long folder name that a row would cut short")
                    }
                    Button(onClick = { pressed++ }) { Text("Remove") }
                    androidx.compose.material3.OutlinedTextField("typed-value", {})
                    androidx.compose.material3.OutlinedTextField("secret-value", {},
                        visualTransformation = PasswordVisualTransformation())
                }
                Text("Outside the region")
            }
        }
        rule.onNodeWithTag(SELECT_TEXT_ACTION).performClick()
        rule.onNode(inReview("Ubuntu 24.04 — désktop.iso")).assertExists()
        for (absent in listOf("Remove", "typed-value", "secret-value", "Outside the region"))
            rule.onAllNodes(inReview(absent)).assertCountEquals(0)

        rule.onNode(hasContentDescription("Copy Ubuntu 24.04 — désktop.iso")).performClick()
        rule.runOnIdle { assertEquals("Ubuntu 24.04 — désktop.iso", clip()) }
        rule.onNode(inReview("Copy all")).performClick()
        rule.runOnIdle {
            assertEquals("Ubuntu 24.04 — désktop.iso\n/srv/downloads/a very long folder name that a row would cut short",
                clip())
            assertEquals(0, opened)
            assertEquals(0, pressed)
        }
    }

    /** O195: rounded text offers the exact numbers behind it; text that is already exact adds nothing. */
    @Test fun roundedValuesOfferTheirExactForm() {
        rule.setContent {
            Column {
                SelectTextAction()
                Column(Modifier.semantics { selectTextRegion = true }) {
                    Text("1.5 GiB · 12.3 KiB/s · 42%", modifier = Modifier.exactValues {
                        bytes("Size", 1_610_612_800); rate("Download", 12_595); rate("Upload", 12); percent("Progress", 425_000)
                        ratio("Ratio", 1_234); time("Added", 1_700_000_000_000); bytes("Missing", null)
                    })
                }
            }
        }
        rule.onNodeWithTag(SELECT_TEXT_ACTION).performClick()
        for ((label, value) in listOf("Size: 1610612800 bytes" to "1610612800", "Download: 12595 bytes per second" to "12595",
            "Progress: 42.5%" to "42.5%", "Ratio: 1.234" to "1.234", "Added: 2023-11-14T22:13:20Z" to "2023-11-14T22:13:20Z")) {
            rule.onNode(hasContentDescription("Copy Exact · $label")).performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
            rule.runOnIdle { assertEquals(value, clip()) }
        }
        rule.onAllNodes(hasContentDescription("Upload", substring = true)).assertCountEquals(0)
        rule.onAllNodes(hasContentDescription("Missing", substring = true)).assertCountEquals(0)
    }

    @Test fun aChangedScreenRefusesTheCopy() {
        var locked by mutableStateOf(false)
        rule.setContent {
            Column {
                SelectTextAction()
                Column(Modifier.semantics { selectTextRegion = true }) {
                    Text(if (locked) "Locked" else "private name")
                }
            }
        }
        rule.onNodeWithTag(SELECT_TEXT_ACTION).performClick()
        rule.runOnIdle { locked = true }
        rule.onNode(hasContentDescription("Copy private name")).performClick()
        rule.onNodeWithText("This screen has changed. Close and choose Select text again.").assertExists()
        rule.runOnIdle { assertEquals(null, clip()) }
    }

    @Test fun selectedTextCannotBeCopiedAfterItsSourceChanges() {
        var name by mutableStateOf("private name")
        rule.setContent {
            Column {
                SelectTextAction()
                Column(Modifier.semantics { selectTextRegion = true }) { Text(name) }
            }
        }
        rule.onNodeWithTag(SELECT_TEXT_ACTION).performClick()
        val canSelectAll = SemanticsMatcher("has Select all text action") { node ->
            node.config.getOrNull(SemanticsActions.CustomActions)?.any { it.label == "Select all text" } == true
        }
        val selectAll = rule.onNode(canSelectAll, useUnmergedTree = true).fetchSemanticsNode()
            .config[SemanticsActions.CustomActions].single { it.label == "Select all text" }
        rule.runOnIdle { selectAll.action() }
        rule.runOnIdle { name = "Locked" }
        rule.onNode(inReview("Copy selected text")).performClick()
        rule.onNodeWithText("This screen has changed. Close and choose Select text again.").assertExists()
        rule.runOnIdle { assertEquals(null, clip()) }
    }

    @Test fun aDialogOffersItsOwnTextWithoutPressingAButton() {
        var confirmed = 0
        rule.setContent {
            ReviewableAlertDialog(
                onDismissRequest = {},
                confirmButton = { Button(onClick = { confirmed++ }) { Text("Delete") } },
                title = { Text("Delete this?") },
                text = { Text("Info hash 0123456789abcdef0123456789abcdef01234567") }
            )
        }
        rule.onNodeWithTag(SELECT_TEXT_ACTION).performClick()
        rule.onNode(hasContentDescription("Copy Info hash 0123456789abcdef0123456789abcdef01234567")).performClick()
        rule.runOnIdle {
            assertEquals("Info hash 0123456789abcdef0123456789abcdef01234567", clip())
            assertEquals(0, confirmed)
        }
    }
}
