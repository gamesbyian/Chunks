package io.github.gamesbyian.chunks

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import io.github.gamesbyian.chunks.engine.LocalTransferState
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CompletionAndroidAppInstrumentedTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    @Test fun reviewedVerifiedSummaryArrivesInTheChosenExternalAppExactlyOnce() {
        val instrument = InstrumentationRegistry.getInstrumentation()
        val context = instrument.targetContext.applicationContext
        val device = UiDevice.getInstance(instrument)
        assertTrue(LocalCompletionNotices.clearHistory(context))
        val running = LocalTransferStatus(
            infoHash = "b".repeat(40), name = "private fixture name", state = LocalTransferState.DOWNLOADING,
            stopped = false, progressPpm = 100_000, wantedBytes = 100, doneBytes = 10,
            payloadDownloadedBytes = 10, payloadUploadedBytes = 0, peers = 1, savePath = "/fixture/private-path",
            error = null, nativeReviewToken = "android-handoff-test"
        )
        val complete = running.copy(state = LocalTransferState.SEEDING, doneBytes = 100, progressPpm = 1_000_000)
        val selectedFiles = listOf(0)
        try {
            assertTrue(LocalCompletionNotices.watches.watch(running, selectedFiles,
                LocalCompletionWatches.Rule.DEFAULT.copy(offerAndroidApp = true)))
            LocalCompletionNotices.observe(context, listOf(complete)) {
                LocalCompletionObservation(complete, selectedFiles, verifiedFilesComplete = false)
            }
            assertTrue(LocalCompletionNotices.pendingHandoffs.value.isEmpty())
            LocalCompletionNotices.observe(context, listOf(complete)) {
                LocalCompletionObservation(complete, selectedFiles, verifiedFilesComplete = true)
            }
            val offered = LocalCompletionNotices.pendingHandoffs.value.single()
            assertEquals(CompletionHandoffKind.ANDROID_APP, offered.kind)
            val exactRecipient = CompletionAndroidApp.recipients(context).single {
                it.component.packageName == instrument.context.packageName
            }
            assertTrue(CompletionAndroidApp.stillInstalled(context, exactRecipient))
            assertFalse(CompletionAndroidApp.stillInstalled(context, exactRecipient.copy(version = exactRecipient.version + 1)))
            rule.setContent {
                ChunksTheme {
                    Column(Modifier.verticalScroll(rememberScrollState())) { LocalCompletionAutomationOptions(null) }
                }
            }
            rule.onNodeWithText("Review Android app handoff for rule ${offered.ruleId}").performScrollTo().performClick()
            rule.onNodeWithText("Chunks completion fixture · ${instrument.context.packageName}").performScrollTo().performClick()
            rule.onNodeWithText(offered.payload()).assertExists()
            assertTrue(LocalCompletionNotices.pendingHandoffs.value.contains(offered))
            rule.onNodeWithText("Send summary to this app").performClick()
            rule.waitUntil(10_000) { LocalCompletionNotices.readHistory(context).orEmpty().any {
                it.key == "${offered.id}.1" && it.outcome != LocalCompletionWatches.Outcome.ANDROID_APP_SUBMISSION_UNVERIFIED
            } }
            assertEquals(LocalCompletionWatches.Outcome.ANDROID_APP_SUBMITTED,
                LocalCompletionNotices.readHistory(context)?.single { it.key == "${offered.id}.1" }?.outcome)
            assertTrue("The external app must independently present the exact reviewed text",
                device.wait(Until.hasObject(By.pkg(instrument.context.packageName).text(offered.payload())), 10_000))
            device.pressBack()
            assertFalse(LocalCompletionNotices.claimHandoff(context, offered))
            assertTrue(LocalCompletionNotices.clearHistory(context))
            assertFalse(LocalCompletionNotices.recordHandoff(context, offered, LocalCompletionWatches.Outcome.ANDROID_APP_SUBMITTED))
        } finally {
            LocalCompletionNotices.observe(context, emptyList()) { null }
            LocalCompletionNotices.clearHistory(context)
        }
    }
}
