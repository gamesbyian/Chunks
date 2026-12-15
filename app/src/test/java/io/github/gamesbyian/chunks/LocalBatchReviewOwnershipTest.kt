package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.engine.LocalFolderOwner
import io.github.gamesbyian.chunks.engine.LocalTransferFile
import io.github.gamesbyian.chunks.engine.LocalTransferState
import io.github.gamesbyian.chunks.model.TorrentIdentity
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xxhdpi")
class LocalBatchReviewOwnershipTest {
    @get:Rule val rule = createComposeRule()

    @Test fun sameFileOnAnotherRegistrationRequiresNewConfirmation() {
        val hash = "a".repeat(40)
        fun file(token: String, folder: String, done: Long) = LocalTransferFile(0, "clip", 32, done, true,
            registration = LocalFolderOwner(TorrentIdentity(hash, null), token, folder))
        val row = mutableStateOf(file("first", "/place", 0))
        val sent = mutableListOf<LocalTransferFile>()
        rule.setContent {
            MaterialTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    LocalFileSelection(listOf(row.value), false, transferKey = hash,
                        onFileWanted = { _, _ -> fail() },
                        onBatchFileWanted = { selected, _ -> sent += selected })
                }
            }
        }
        fun click(label: String) { rule.onNodeWithText(label).performScrollTo().performClick() }
        click("Skip page")
        rule.runOnIdle { row.value = file("first", "/place", 1) }
        rule.onNodeWithText("Confirm skip page").assertExists()
        rule.runOnIdle { row.value = file("second", "/place", 1) }
        rule.onNodeWithText("Confirm skip page").assertDoesNotExist()
        click("Skip page")
        rule.runOnIdle { row.value = file("second", "/other", 1) }
        rule.onNodeWithText("Confirm skip page").assertDoesNotExist()
        assertTrue(sent.isEmpty())
        click("Skip page")
        click("Confirm skip page")
        assertEquals(listOf(row.value), sent)
    }

    @Test fun changesRetireConsentEvenWhenTheCountIsUnchanged() {
        fun row(name: String) = LocalTransferStatus(name.repeat(40), name, LocalTransferState.DOWNLOADING,
            true, 0, 100, 0, 0, 0, 0, "/place", null, nativeReviewToken = name)
        val a = row("a")
        val b = row("b")
        val rows = mutableStateOf(listOf(a, b))
        val sent = mutableListOf<Pair<List<String>, Boolean>>()
        val store = TransferCollectionStore(ApplicationProvider.getApplicationContext())
        rule.setContent {
            MaterialTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    LocalBatchCollectionPanel(rows.value, rows.value, false, store, {},
                        onBatchLifecycle = { ids, start -> sent += ids to start })
                }
            }
        }
        fun click(label: String) { rule.onNodeWithText(label).performScrollTo().performClick() }
        fun retired() {
            rule.onNodeWithText("Confirm Start").assertDoesNotExist()
            rule.onNodeWithText("Confirm Stop").assertDoesNotExist()
            assertTrue(sent.isEmpty())
        }
        click("Batch organize local transfers")
        click("a")
        click("Start 1")
        click("Clear")
        click("b")
        retired()
        click("Start 1")
        click("Close local batch selection")
        click("Batch organize local transfers")
        click("a")
        retired()
        click("Start 1")
        rule.runOnIdle { rows.value = listOf(a.copy(savePath = "/other"), b) }
        retired()
        rule.runOnIdle { rows.value = listOf(a, b.copy(stopped = false)) }
        click("Select shown (2)")
        click("Start 1")
        rule.runOnIdle { rows.value = listOf(a.copy(stopped = false), b) }
        retired()
        click("Stop 1")
        rule.runOnIdle { rows.value = listOf(a, b.copy(stopped = false)) }
        retired()
        click("Start 1")
        rule.runOnIdle { rows.value = listOf(a, b.copy(stopped = false, doneBytes = 42)) }
        click("Confirm Start")
        rule.runOnIdle { assertEquals(listOf(listOf(a.infoHash, b.infoHash) to true), sent) }
    }
}
