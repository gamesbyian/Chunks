package io.github.gamesbyian.chunks

import android.content.ClipboardManager
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.engine.LocalTransferState
import io.github.gamesbyian.chunks.engine.LocalDiagnosticCounts
import org.junit.Assert.assertEquals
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

    private fun facts(): DiagnosticSummary.Facts {
        val local = LocalDiagnosticCounts(mapOf(LocalTransferState.SEEDING to 1, LocalTransferState.DOWNLOADING to 1), 1, 1)
        return DiagnosticSummary.Facts("1.2.3", 42, 35, listOf("arm64-v8a"), local,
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
Background problems in the last 7 days: none recorded
Not included: transfer names, hashes, files, folders, trackers, addresses, accounts and passwords.""", text)
        val fault = BackgroundFaults.Entry(BackgroundFaults.Step.CLIENT_FEEDS, BackgroundFaults.Kind.TIMEOUT, 3, 1_798_790_400_000)
        assertTrue(DiagnosticSummary.text(facts().copy(backgroundFaults = listOf(fault))).contains(
            "Background problems in the last 7 days:\n- client.feeds: timeout x3, last 2027-01-01 08:00 UTC\nNot included"))
        assertTrue(DiagnosticSummary.text(facts().copy(local = null, dhtOn = null)).contains("engine not running"))
        assertEquals("unknown", DiagnosticSummary.freeBucket(null))
        assertEquals("under 1 GiB", DiagnosticSummary.freeBucket(5))
    }

    @Test fun aRecordedFailureReachesTheReviewedSummary() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        BackgroundFaults.log(context).record(BackgroundFaults.Step.LOCAL_DELIVERY, BackgroundFaults.Kind.PERMISSION)
        val text = DiagnosticSummary.text(DiagnosticSummary.collect(context))
        assertTrue(text, text.contains("- device.folder-delivery: permission x1, last "))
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
