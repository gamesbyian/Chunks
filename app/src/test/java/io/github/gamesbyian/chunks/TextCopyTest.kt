package io.github.gamesbyian.chunks

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.engine.LocalTransferFile
import io.github.gamesbyian.chunks.model.EnvironmentAvailability
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.EnvironmentTransferSnapshot
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class TextCopyTest {
    @get:Rule val rule = createComposeRule()

    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val clipboard get() = context.getSystemService(ClipboardManager::class.java)!!
    private val path = "Folder/  Café/雪🐈\n" + "Long-name-".repeat(25) + "E\u0301 .mkv "

    @Test fun fileSelectionSuspendsFileAndBatchActionsAndCopiesTheExactPath() {
        var fileChanges = 0
        var batchChanges = 0
        val current = mutableStateOf(true)
        val file = LocalTransferFile(index = 0, path = path, sizeBytes = 123_457, doneBytes = 0, wanted = true)
        rule.setContent {
            ChunksTheme {
                TextCopyScope(enabled = current.value, generation = "exact-job", sensitive = true) {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        LocalFileSelection(listOf(file), busy = false, transferKey = "exact-job",
                            onBatchFileWanted = { _, _ -> batchChanges++ },
                            onFileWanted = { _, _ -> fileChanges++ })
                    }
                }
            }
        }
        rule.onNodeWithTag("local-file-toggle-0").assertExists()
        rule.onNodeWithText("Select page").assertExists()
        rule.onNodeWithText("Select text").performScrollTo().performClick()
        rule.onNodeWithTag("local-file-toggle-0").assertDoesNotExist()
        rule.onNodeWithText("Select page").assertDoesNotExist()
        rule.onNodeWithText("Copy file details").performScrollTo().performClick()
        rule.onNodeWithText("Copy full file path").performClick()

        val clip = clipboard.primaryClip!!
        assertEquals(path, clip.getItemAt(0).text.toString())
        assertEquals(true, clip.description.extras?.getBoolean("android.content.extra.IS_SENSITIVE"))
        assertEquals(0, fileChanges)
        assertEquals(0, batchChanges)

        rule.onNodeWithText("Done selecting file text").performScrollTo().performClick()
        rule.onNodeWithTag("local-file-toggle-0").assertExists()
        rule.onNodeWithText("Select text").performScrollTo().performClick()
        rule.runOnIdle { current.value = false }
        rule.onNodeWithText("Done selecting file text").assertDoesNotExist()
        rule.onNodeWithText("Copy file details").assertDoesNotExist()
        rule.runOnIdle { current.value = true }
        rule.onNodeWithText("Select text").assertExists()
        rule.onNodeWithTag("local-file-toggle-0").assertExists()
    }

    @Test fun aRevokedClipboardActionLeavesAnUnrelatedClipUntouched() {
        clipboard.setPrimaryClip(ClipData.newPlainText("Unrelated", "retain this text"))
        var authorized = true
        val lease = TextCopyLease(context, sensitive = true) { authorized }
        authorized = false
        assertFalse(lease.copy(path))
        authorized = true
        lease.revoke()
        assertFalse(lease.copy(path))
        assertEquals("retain this text", clipboard.primaryClip!!.getItemAt(0).text.toString())
    }

    @Test fun rowCopyRequiresTheSameCurrentObservationOnTheSameClient() {
        val client = EnvironmentId("copy-client")
        val hash = "ad".repeat(20)
        val row = UnifiedTransferObservation(UnifiedTransferKey.of(client, hash), "Alias", "Name",
            sizeBytes = 32, progressPpm = 0, started = false, downloadBytesPerSecond = null,
            uploadBytesPerSecond = null, peers = null)
        val source = EnvironmentTransferSnapshot(client, EnvironmentAvailability.LIVE, true, 1000L, listOf(row))

        assertTrue(source.allowsRowCopy(row, 1001L))
        assertFalse(source.allowsRowCopy(row.copy(displayName = "Changed"), 1001L))
        assertFalse(source.allowsRowCopy(row.copy(key = UnifiedTransferKey.of(EnvironmentId("another"), hash)), 1001L))
        assertFalse(source.allowsRowCopy(row, 122_000L))
        assertFalse(source.copy(availability = EnvironmentAvailability.LOCKED).allowsRowCopy(row, 1001L))
    }
}
