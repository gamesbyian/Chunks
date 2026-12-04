package io.github.gamesbyian.chunks

import android.content.ClipboardManager
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.engine.LocalTransferState
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DiagnosticSummaryTest {
    @get:Rule val rule = createComposeRule()

    private val secretName = "Private.Show.S01E01.1080p"
    private val secretHash = "ab".repeat(20)
    private val secretPath = "/storage/emulated/0/Download/Chunks Downloads/Secret Folder"
    private val secretError = "Could not open $secretPath/file.mkv"

    private fun transfers() = listOf(
        LocalTransferStatus(secretHash, secretName, LocalTransferState.SEEDING, false, 1_000_000, 1, 1, 0, 0, 3, secretPath, null),
        LocalTransferStatus("cd".repeat(20), "Other", LocalTransferState.DOWNLOADING, true, 10, 9, 1, 0, 0, 0, secretPath, secretError))

    private fun facts(): DiagnosticSummary.Facts {
        val (states, stopped, errors) = DiagnosticSummary.localCounts(transfers())
        return DiagnosticSummary.Facts("1.2.3", 42, 35, listOf("arm64-v8a"), states, stopped, errors,
            dhtOn = true, discoveryOn = false, lowStorageHoldOn = true, freeBytes = 5L * 1024 * 1024 * 1024)
    }

    @Test fun theSummaryCarriesCountsAndSwitchesButNoIdentifyingText() {
        val text = DiagnosticSummary.text(facts())
        assertEquals("""Chunks diagnostic summary
App: 1.2.3 (42)
Android API: 35; ABIs: arm64-v8a
This device: 2 transfers (downloading 1, seeding 1); stopped 1; with errors 1
DHT: on
Discovery: off
Low-storage hold: on
Data limit: off
Free space in the download folder: 1 to 10 GiB
Not included: transfer names, hashes, files, folders, trackers, addresses, accounts and passwords.""", text)
        listOf(secretName, secretHash, "Secret Folder", "file.mkv", "emulated").forEach {
            assertFalse("leaked $it", text.contains(it, ignoreCase = true))
        }
        assertTrue(DiagnosticSummary.text(facts().copy(localStates = null, dhtOn = null)).contains("engine not running"))
        assertEquals("unknown", DiagnosticSummary.freeBucket(null))
        assertEquals("under 1 GiB", DiagnosticSummary.freeBucket(5))
    }

    @Test fun nothingIsCopiedUntilReviewedAndTheCopyIsExactlyThePreview() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        clipboard.clearPrimaryClip()
        rule.setContent { DiagnosticSummaryPanel(collect = { facts() }) }
        assertEquals(0, rule.onAllNodesWithTag("chunks.options.diagnostic_summary.copy").fetchSemanticsNodes().size)
        assertNull(clipboard.primaryClip)
        rule.onNodeWithTag("chunks.options.diagnostic_summary").performClick()
        rule.waitUntil(5_000) { rule.onAllNodesWithTag("chunks.options.diagnostic_summary.copy").fetchSemanticsNodes().isNotEmpty() }
        assertNull("reviewing copies nothing", clipboard.primaryClip)
        rule.onNodeWithTag("chunks.options.diagnostic_summary.copy").performClick()
        rule.waitForIdle()
        assertEquals(DiagnosticSummary.text(facts()), clipboard.primaryClip!!.getItemAt(0).text.toString())
    }
}
