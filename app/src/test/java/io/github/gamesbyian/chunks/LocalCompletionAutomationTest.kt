package io.github.gamesbyian.chunks

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.engine.LocalTransferState
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LocalCompletionAutomationTest {
    @get:Rule val compose = createComposeRule()

    @Test fun previewIsReadOnlyAndEnableRejectsAnEqualSizeSelectionChange() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(LocalEngineService.CHANNEL_ID,
            "Device transfers", NotificationManager.IMPORTANCE_LOW))
        assertTrue(LocalCompletionNotices.allowed(context))
        val status = row("preview")
        val key = LocalCompletionWatches.key(status)
        val selection = AtomicReference(listOf(0))
        try {
            compose.setContent {
                Column {
                    LocalCompletionNoticePanel(status, current = true) {
                        LocalCompletionObservation(status, selection.get(), verifiedFilesComplete = false)
                    }
                }
            }
            compose.onNodeWithText("Notify when selected files finish").performClick()
            awaitText("Preview only. No notice was scheduled.")
            assertEquals(null, LocalCompletionNotices.watches.outcomes.value[key])
            assertEquals(0, manager.activeNotifications.size)

            selection.set(listOf(1))
            compose.onNodeWithText("Enable completion rule").performClick()
            awaitText("The selected files changed. Review the download again.")
            assertEquals(null, LocalCompletionNotices.watches.outcomes.value[key])

            compose.onNodeWithText("Notify when selected files finish").performClick()
            awaitText("Preview only. No notice was scheduled.")
            compose.onNodeWithText("Enable completion rule").performClick()
            awaitText("Watching this download while its current engine session runs.")
            assertEquals(LocalCompletionWatches.Outcome.WATCHING, LocalCompletionNotices.watches.outcomes.value[key])
            assertEquals(0, manager.activeNotifications.size)
        } finally {
            LocalCompletionNotices.watches.cancel(key)
            LocalCompletionNotices.watches.clearHistory()
        }
    }

    @Test fun anonymousRulesAndTerminalHistoryStayBoundedAndCancelTheExactGeneration() {
        val watches = LocalCompletionWatches(capacity = 2)
        val first = row("first")
        val next = row("next")
        assertTrue(watches.watch(first, listOf(0)))
        val firstId = watches.centre.value.single().id
        assertTrue(watches.watch(next, listOf(0)))
        val nextId = watches.centre.value.last().id
        watches.cancelRule(firstId)
        val replacement = row("replacement")
        assertTrue(watches.watch(replacement, listOf(0)))
        val replacementId = watches.centre.value.first { it.id !in setOf(firstId, nextId) }.id
        val complete = replacement.copy(state = LocalTransferState.FINISHED, progressPpm = 1_000_000, doneBytes = 32)
        repeat(2) {
            watches.observe(listOf(next, complete),
                readCompletion = { LocalCompletionObservation(complete, listOf(0), verifiedFilesComplete = true) },
                deliver = { false })
        }
        assertEquals(listOf(nextId, replacementId, firstId), watches.centre.value.map { it.id })
        assertEquals(listOf(LocalCompletionWatches.Outcome.WATCHING, LocalCompletionWatches.Outcome.DELIVERY_BLOCKED,
            LocalCompletionWatches.Outcome.CANCELLED), watches.centre.value.map { it.outcome })
        watches.observe(emptyList(), readCompletion = { error("A missing job cannot be read") },
            deliver = { error("A missing job cannot deliver") })
        assertEquals(listOf(nextId, replacementId), watches.centre.value.map { it.id })
        assertEquals(LocalCompletionWatches.Outcome.TARGET_LOST, watches.centre.value.first().outcome)
        watches.clearHistory()
        assertTrue(watches.centre.value.isEmpty())
    }

    private fun awaitText(text: String) {
        compose.waitUntil(timeoutMillis = 5_000) {
            try {
                compose.onNodeWithText(text).assertExists()
                true
            } catch (_: AssertionError) {
                false
            }
        }
    }

    private fun row(generation: String) = LocalTransferStatus(
        infoHash = "a".repeat(40), name = "private fixture", state = LocalTransferState.DOWNLOADING,
        stopped = false, progressPpm = 250_000, wantedBytes = 32, doneBytes = 8,
        payloadDownloadedBytes = 8, payloadUploadedBytes = 0, peers = 1, savePath = "/private-fixture",
        error = null, nativeReviewToken = generation
    )
}
