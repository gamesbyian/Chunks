package io.github.gamesbyian.chunks

import android.app.Application
import android.content.Intent
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.exports.OwnedDiagnosticExportProvider
import org.junit.Assert.*
import org.robolectric.Shadows.shadowOf
import java.io.File
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.engine.LocalSessionStatistics
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h640dp")
class SessionStatisticsPanelTest {
    @get:Rule val rule = createComposeRule()

    @Test fun sampleOnlyOnRequestAndDiscardOldValuesIfEngineChanges() {
        val owner = java.util.concurrent.atomic.AtomicReference(LocalSessionStatistics())
        val calls = java.util.concurrent.atomic.AtomicInteger()
        rule.setContent {
            ChunksTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    SessionStatisticsPanel(owner::get) {
                        if (calls.incrementAndGet() == 2) owner.set(LocalSessionStatistics())
                        LocalSessionStatistics.report(mapOf("net.recv_payload_bytes" to 42L))
                    }
                }
            }
        }
        val read = rule.onNodeWithText("Read engine statistics")
        read.assertHeightIsAtLeast(48.dp)
        org.junit.Assert.assertEquals(0, calls.get())
        read.performClick()
        rule.waitUntil(5_000) { rule.onAllNodesWithText("Copy engine totals").fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText("Received payload bytes · 42").performScrollTo().assertExists()
        rule.onNodeWithText("Copy current engine values").performScrollTo().assertExists()
        rule.onNodeWithText("Refresh engine statistics").performScrollTo().performClick()
        rule.waitUntil(5_000) {
            rule.onAllNodesWithText("No current sample. Check that the engine is running and refresh.")
                .fetchSemanticsNodes().isNotEmpty()
        }
        rule.onNodeWithText("Received payload bytes · 42").assertDoesNotExist()
        rule.onNodeWithText("Copy engine totals").assertDoesNotExist()
    }

    @Test fun intervalHasSeparateCopyAndDropsOnHide() {
        val source = LocalSessionStatistics()
        rule.setContent {
            ChunksTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    SessionStatisticsPanel({ source }, measure = {
                        LocalSessionStatistics.Report(listOf(LocalSessionStatistics.Group(
                            LocalSessionStatistics.Section.RATES, listOf("Received payload bytes · 17 B/s")
                        )))
                    })
                }
            }
        }
        rule.onNodeWithText("Measure rates and peer errors").performScrollTo().assertHeightIsAtLeast(48.dp).performClick()
        rule.waitUntil(5_000) { rule.onAllNodesWithText("Copy rates and peer errors").fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText("Received payload bytes · 17 B/s").performScrollTo().assertExists()
        rule.onNodeWithText("Copy engine totals").assertDoesNotExist()
        rule.onNodeWithText("Hide engine statistics").performScrollTo().performClick()
        rule.onNodeWithText("Received payload bytes · 17 B/s").assertDoesNotExist()
        rule.onNodeWithText("Copy rates and peer errors").assertDoesNotExist()
    }

    @Test fun exportRequiresLiveReviewAndContainsOnlyTheDisplayedSample() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val shadow = shadowOf(app)
        val owner = java.util.concurrent.atomic.AtomicReference(LocalSessionStatistics())
        val values = LocalSessionStatistics.report(mapOf("net.recv_bytes" to 448L, "sensitive" to 999L))
        rule.setContent {
            ChunksTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    SessionStatisticsPanel(owner::get) { values }
                }
            }
        }
        fun press(text: String) {
            rule.onNodeWithText(text).performScrollTo().assertHeightIsAtLeast(48.dp).performClick()
        }
        press("Read engine statistics")
        rule.waitUntil(5_000) { rule.onAllNodesWithText("Review sharing this sample…").fetchSemanticsNodes().isNotEmpty() }
        press("Review sharing this sample…")
        rule.onNodeWithText("Cancel sharing").performClick()
        assertNull(shadow.peekNextStartedActivity())
        press("Review sharing this sample…")
        owner.set(LocalSessionStatistics())
        rule.onNodeWithText("Choose app for statistics").performClick()
        assertNull(shadow.peekNextStartedActivity())
        rule.onNodeWithText("Choose app for statistics").assertDoesNotExist()
        press("Refresh engine statistics")
        rule.waitUntil(5_000) { rule.onAllNodesWithText("Review sharing this sample…").fetchSemanticsNodes().isNotEmpty() }
        press("Review sharing this sample…")
        rule.onNodeWithText("Choose app for statistics").performClick()
        rule.waitUntil(10_000) {
            rule.onAllNodesWithText("Opened sharing for this sample. Saving depends on the receiving app.")
                .fetchSemanticsNodes().size == 1
        }
        val chooser = requireNotNull(shadow.nextStartedActivity)
        assertEquals(Intent.ACTION_CHOOSER, chooser.action)
        val intent = requireNotNull(chooser.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java))
        assertEquals(Intent.ACTION_SEND, intent.action)
        assertEquals("text/plain", intent.type)
        assertEquals(Intent.FLAG_GRANT_READ_URI_PERMISSION, intent.flags and
            (Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION))
        val uri = requireNotNull(intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java))
        assertEquals(uri, intent.clipData?.getItemAt(0)?.uri)
        assertEquals(OwnedDiagnosticExportProvider.authority(app), uri.authority)
        val output = File(OwnedDiagnosticExportProvider.folder(app), requireNotNull(uri.lastPathSegment))
        assertEquals(values.lines().joinToString("\n", postfix = "\n"), output.readText())
        assertFalse(output.readText().contains("999"))
    }
}
