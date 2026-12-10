package io.github.gamesbyian.chunks

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.engine.LocalTransferState
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    LocalCompletionNoticePanel(status, current = true,
                        readDeviceConditions = { DeviceTransferConditions(null, null, true, null) }) {
                        LocalCompletionObservation(status, selection.get(), verifiedFilesComplete = false)
                    }
                }
            }
            compose.onNodeWithText("Review a download notification rule").performClick()
            awaitText("Preview only. No notice was scheduled.")
            assertEquals(null, LocalCompletionNotices.watches.outcomes.value[key])
            assertEquals(0, manager.activeNotifications.size)

            selection.set(listOf(1))
            compose.onNodeWithText("Enable completion rule").performScrollTo().performClick()
            awaitText("The selected files changed. Review the download again.")
            assertEquals(null, LocalCompletionNotices.watches.outcomes.value[key])

            compose.onNodeWithText("Review a download notification rule").performClick()
            awaitText("Preview only. No notice was scheduled.")
            compose.onNode(hasText("Rule name") and hasSetTextAction())
                .performScrollTo().performTextReplacement("Evening completion")
            compose.onNodeWithText("Only while charging").performScrollTo().performClick()
            compose.onNodeWithText("Only on an unmetered connection").performScrollTo().performClick()
            compose.onNodeWithText("Android must confirm every selected condition when the files finish.").assertExists()
            compose.onNodeWithText("Check current rule conditions").performScrollTo().performClick()
            awaitText("Charging · confirmed now", substring = true)
            compose.onNodeWithText("Unmetered connection · Android status unknown", substring = true).assertExists()
            assertEquals(0, manager.activeNotifications.size)
            assertEquals(null, LocalCompletionNotices.watches.outcomes.value[key])
            compose.onNodeWithText("Any condition").performScrollTo().performClick()
            compose.onNodeWithText("Current check", substring = true).assertDoesNotExist()
            compose.onNodeWithText("Check current rule conditions").performScrollTo().performClick()
            awaitText("Selected condition group confirmed now", substring = true)
            assertEquals(0, manager.activeNotifications.size)
            compose.onNodeWithText("All conditions").performScrollTo().performClick()
            compose.onNodeWithText("Only on an unmetered connection").performScrollTo().performClick()
            compose.onNodeWithText("Current check", substring = true).assertDoesNotExist()
            compose.onNodeWithText("Only on an unmetered connection").performScrollTo().performClick()
            compose.onNodeWithText("Save rule template").performScrollTo().performClick()
            awaitText("Rule template saved for future reviews.")
            assertEquals(null, LocalCompletionNotices.watches.outcomes.value[key])
            assertEquals(0, manager.activeNotifications.size)
            compose.onNodeWithText("Close rule preview").performScrollTo().performClick()
            compose.onNodeWithText("Review a download notification rule").performScrollTo().performClick()
            awaitText("Use a saved rule template")
            compose.onNodeWithText("Evening completion").performScrollTo().performClick()
            awaitText("Template loaded. Review the current download before enabling the rule.")
            assertEquals(null, LocalCompletionNotices.watches.outcomes.value[key])
            compose.onNodeWithText("Enable completion rule").performScrollTo().performClick()
            awaitText("Watching this download while its current engine session runs.")
            assertEquals(LocalCompletionWatches.Outcome.WATCHING, LocalCompletionNotices.watches.outcomes.value[key])
            assertEquals("Evening completion", LocalCompletionNotices.watches.centre.value.single().activeName)
            assertEquals(0, manager.activeNotifications.size)
        } finally {
            LocalCompletionNotices.watches.cancel(key)
            LocalCompletionNotices.watches.clearHistory()
            LocalCompletionNotices.readTemplates(context).orEmpty().filter { it.rule.name == "Evening completion" }
                .forEach { LocalCompletionNotices.deleteTemplate(context, it) }
        }
    }

    @Test fun conditionGroupsDistinguishKnownMismatchesFromMissingAndroidState() {
        val all = LocalCompletionWatches.Rule("Group", requireCharging = true, requireWifi = true)
        val any = all.copy(match = LocalCompletionWatches.Rule.Match.ANY)
        val none = all.copy(match = LocalCompletionWatches.Rule.Match.NONE)
        val chargingPossible = DeviceTransferConditions(null, null, true, null)
        assertEquals(null, all.evaluate(all.checks(chargingPossible)))
        assertTrue(any.permits { chargingPossible })
        assertFalse(none.permits { chargingPossible })
        val routeUnknown = DeviceTransferConditions(null, null, false, null)
        assertEquals(null, none.evaluate(none.checks(routeUnknown)))
        assertFalse(none.permits { routeUnknown })
        val bothFalse = DeviceTransferConditions(false, null, false, null)
        assertTrue(none.permits { bothFalse })
        assertFalse(any.permits { bothFalse })
        assertFalse(all.permits { bothFalse })
    }

    @Test fun blockingCompletionDeliveryLeavesFailureDeliveryAndOtherDownloadsIndependent() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val manager = context.getSystemService(NotificationManager::class.java)
        val completion = LocalCompletionWatches.Event.COMPLETION
        val failure = LocalCompletionWatches.Event.NATIVE_FAILURE
        manager.createNotificationChannel(NotificationChannel(LocalEngineService.CHANNEL_ID,
            "Device transfers", NotificationManager.IMPORTANCE_LOW))
        manager.createNotificationChannel(NotificationChannel(completion.channelId, completion.channelName,
            NotificationManager.IMPORTANCE_NONE))
        assertTrue(LocalCompletionNotices.ensureNotificationChannel(context, failure))
        assertTrue(LocalCompletionNotices.ensureNotificationChannel(context, completion))
        assertFalse(LocalCompletionNotices.allowed(context, completion))
        assertTrue(LocalCompletionNotices.allowed(context, failure))
        val completing = row("completion-channel")
        val failing = row("failure-channel").copy(infoHash = "b".repeat(40))
        val done = completing.copy(state = LocalTransferState.SEEDING, doneBytes = completing.wantedBytes,
            progressPpm = 1_000_000)
        val failed = failing.copy(stopped = true, error = "Private native fixture error", retryableError = true)
        val completionKey = LocalCompletionWatches.key(completing)
        val failureKey = LocalCompletionWatches.key(failing)
        val files = listOf(0)
        assertTrue(LocalCompletionNotices.clearHistory(context))
        try {
            assertTrue(LocalCompletionNotices.watches.watch(completing, files))
            assertTrue(LocalCompletionNotices.watches.watch(failing, files, LocalCompletionWatches.Rule.DEFAULT.copy(event = failure)))
            repeat(2) {
                LocalCompletionNotices.observe(context, listOf(done, failed), readFailure = { key ->
                    assertEquals(failureKey, key)
                    LocalCompletionObservation(failed, files, false)
                }) { key ->
                    assertEquals(completionKey, key)
                    LocalCompletionObservation(done, files, true)
                }
            }
            val notification = manager.activeNotifications.single().notification
            assertEquals(failure.channelId, notification.channelId)
            assertEquals(Notification.VISIBILITY_SECRET, notification.visibility)
            assertEquals(NotificationManager.IMPORTANCE_LOW,
                manager.getNotificationChannel(LocalEngineService.CHANNEL_ID).importance)
            val outcomes = LocalCompletionHistoryStore(context).read().map { it.outcome }.toSet()
            assertEquals(setOf(LocalCompletionWatches.Outcome.DELIVERY_BLOCKED,
                LocalCompletionWatches.Outcome.FAILURE_DELIVERED), outcomes)
        } finally {
            LocalCompletionNotices.watches.cancel(completionKey)
            LocalCompletionNotices.watches.cancel(failureKey)
            LocalCompletionNotices.clearHistory(context)
            manager.cancelAll()
        }
    }

    @Test fun cancellingAfterCollectionIntentButBeforeTheExactReadbackRefusesTheMembershipAndHandoffs() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val status = row("collection intent")
        val key = LocalCompletionWatches.key(status)
        val files = listOf(0)
        val complete = status.copy(state = LocalTransferState.SEEDING, doneBytes = status.wantedBytes,
            progressPpm = 1_000_000)
        val collection = "No late Collection"
        val store = TransferCollectionStore(context)
        val scope = TransferCollectionStore.LOCAL_ENGINE_SCOPE
        var reads = 0
        var sawDurableIntent = false
        assertTrue(LocalCompletionNotices.clearHistory(context))
        try {
            assertTrue(LocalCompletionNotices.watches.watch(status, files,
                LocalCompletionWatches.Rule.DEFAULT.copy(offerAndroidApp = true),
                LocalCompletionWatches.CollectionAction(collection, TransferPrivacyPolicyStore.revision)))
            val activeId = LocalCompletionNotices.watches.centre.value.single().id
            LocalCompletionNotices.observe(context, listOf(complete)) { exact ->
                assertEquals(key, exact)
                if (++reads == 2) {
                    sawDurableIntent = LocalCompletionHistoryStore(context).read().any {
                        it.outcome == LocalCompletionWatches.Outcome.COLLECTION_UPDATE_UNVERIFIED
                    }
                    LocalCompletionNotices.watches.cancelRule(activeId)
                }
                LocalCompletionObservation(complete, files, true)
            }
            LocalCompletionNotices.observe(context, listOf(complete)) { error("A cancelled Collection action must not replay") }
            assertEquals(2, reads)
            assertTrue(sawDurableIntent)
            assertTrue(store.readForEdit(scope, key.hash).isEmpty())
            assertTrue(LocalCompletionNotices.pendingHandoffs.value.isEmpty())
            val history = LocalCompletionHistoryStore(context).read()
            assertTrue(history.any { it.outcome == LocalCompletionWatches.Outcome.COLLECTION_NOT_APPLIED })
            assertFalse(history.toString().contains(collection))
        } finally {
            LocalCompletionNotices.watches.cancel(key)
            LocalCompletionNotices.clearHistory(context)
        }
    }

    @Test fun previewingAndSavingAnErrorTemplateCannotNotifyUntilTheExactRuleIsEnabled() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(LocalEngineService.CHANNEL_ID,
            "Device transfers", NotificationManager.IMPORTANCE_LOW))
        val status = row("engine error preview")
        val key = LocalCompletionWatches.key(status)
        val files = listOf(0)
        val failed = status.copy(stopped = true, error = "private provider message", retryableError = true)
        fun observeFailure() = LocalCompletionNotices.observe(context, listOf(failed), readFailure = { exact ->
            assertEquals(key, exact)
            LocalCompletionObservation(failed, files, false)
        }) { error("An engine error cannot prove completion") }
        try {
            compose.setContent {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    LocalCompletionNoticePanel(status, current = true) { LocalCompletionObservation(status, files, false) }
                }
            }
            compose.onNodeWithText("Review a download notification rule").performClick()
            awaitText("Preview only. No notice was scheduled.")
            compose.onNodeWithText(LocalCompletionWatches.Event.NATIVE_FAILURE.label).performScrollTo().performClick()
            compose.onNodeWithText("Prepare a webhook for review").assertDoesNotExist()
            compose.onNodeWithText("Offer a Plex library scan").assertDoesNotExist()
            compose.onNodeWithText("Save rule template").performScrollTo().performClick()
            awaitText("Rule template saved for future reviews.")
            assertEquals(LocalCompletionWatches.Event.NATIVE_FAILURE,
                LocalCompletionHistoryStore(context).templates().single().rule.event)
            observeFailure()
            assertTrue(manager.activeNotifications.isEmpty())

            compose.onNodeWithText("Enable download error rule").performScrollTo().performClick()
            awaitText("Watching this download while its current engine session runs.")
            repeat(2) { observeFailure() }
            val notification = manager.activeNotifications.single().notification
            assertEquals(Notification.VISIBILITY_SECRET, notification.visibility)
            assertEquals("A watched download reported an engine error.", notification.extras.getCharSequence(Notification.EXTRA_TEXT))
            assertFalse(notification.extras.toString().contains(requireNotNull(failed.error)))
            val receipts = LocalCompletionHistoryStore(context).read()
            assertEquals(listOf(LocalCompletionWatches.Outcome.FAILURE_DELIVERED), receipts.map { it.outcome })
        } finally {
            LocalCompletionNotices.watches.cancel(key)
            LocalCompletionNotices.clearHistory(context)
            LocalCompletionNotices.readTemplates(context).orEmpty().forEach { LocalCompletionNotices.deleteTemplate(context, it) }
            manager.cancelAll()
        }
    }

    @Test fun batteryThresholdUsesAnExactAndroidReadingAndNeverAssumesAnUnknownValue() {
        val rule = LocalCompletionWatches.Rule("Battery", minimumBatteryPercent = 50)
        fun battery(percent: Int?) = DeviceTransferConditions(null, null, null, percent)
        assertEquals(LocalCompletionWatches.Rule.Check("Battery at 50% or higher", false, "49%"),
            rule.checks(battery(49)).single())
        assertFalse(rule.permits { battery(49) })
        assertTrue(rule.permits { battery(50) })
        assertFalse(rule.permits { battery(null) })
        val none = rule.copy(match = LocalCompletionWatches.Rule.Match.NONE)
        assertTrue(none.permits { battery(49) })
        assertFalse(none.permits { battery(null) })
        assertTrue(runCatching { rule.copy(minimumBatteryPercent = 101) }.isFailure)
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

    @Test fun allSelectedConditionsAreCheckedAfterVerificationAndAClosedRuleNeverReplays() {
        val watches = LocalCompletionWatches()
        val selected = listOf(0)
        val guarded = row("guarded")
        val ordinary = row("ordinary")
        val ready = listOf(guarded, ordinary).map { it.copy(
            state = LocalTransferState.FINISHED, progressPpm = 1_000_000, doneBytes = 32) }
        val condition = LocalCompletionWatches.Rule("Private active name", requireCharging = true, requireUnmetered = true)
        assertTrue(watches.watch(guarded, selected, condition))
        assertTrue(watches.watch(ordinary, selected))
        fun exactRead(key: LocalCompletionWatches.Key, verified: Boolean) =
            LocalCompletionObservation(ready.single { it.nativeReviewToken == key.generation }, selected, verified)
        watches.observe(ready, { exactRead(it, false) }, readConditions = { error("Incomplete bytes cannot test device conditions") }) {
            error("Incomplete bytes cannot notify")
        }
        var sent = 0
        watches.observe(ready, { exactRead(it, true) }, readConditions = { DeviceTransferConditions(null, null, true, null) }) { sent += it; true }
        assertEquals(1, sent)
        assertEquals(LocalCompletionWatches.Outcome.CONDITION_UNMET, watches.outcomes.value[LocalCompletionWatches.key(guarded)])
        assertEquals(LocalCompletionWatches.Outcome.DELIVERED, watches.outcomes.value[LocalCompletionWatches.key(ordinary)])
        assertTrue(watches.centre.value.all { it.activeName == null })
        watches.observe(ready, { error("Settled rules never reread completion") }, readConditions = { DeviceTransferConditions(null, true, true, null) }) {
            error("Conditions changing later never replays a settled notification")
        }
        val newRule = row("charging")
        val verifiedNew = newRule.copy(state = LocalTransferState.SEEDING, progressPpm = 1_000_000, doneBytes = 32)
        assertTrue(watches.watch(newRule, selected, condition))
        watches.observe(listOf(verifiedNew), { LocalCompletionObservation(verifiedNew, selected, true) },
            readConditions = { DeviceTransferConditions(null, true, true, null) }) { sent += it; true }
        assertEquals(2, sent)
    }

    @Test fun aPostWithoutConfirmedDurableIntentIsHeldAndDoesNotReplay() {
        val watches = LocalCompletionWatches()
        val active = row("journal")
        assertTrue(watches.watch(active, listOf(0)))
        val id = watches.centre.value.single().id
        val complete = active.copy(state = LocalTransferState.FINISHED, progressPpm = 1_000_000, doneBytes = 32)
        watches.observe(listOf(complete),
            readCompletion = { LocalCompletionObservation(complete, listOf(0), verifiedFilesComplete = true) },
            beforeDelivery = { assertEquals(listOf(id), it); false },
            deliver = { error("Android must not receive a post after the journal failed") })
        assertEquals(LocalCompletionWatches.Outcome.DELIVERY_BLOCKED, watches.centre.value.single().outcome)
        watches.observe(listOf(complete), readCompletion = { error("A held notice cannot replay") },
            deliver = { error("A held notice cannot post on the next poll") })
    }

    private fun awaitText(text: String, substring: Boolean = false) {
        compose.waitUntil(timeoutMillis = 5_000) {
            try {
                compose.onNodeWithText(text, substring = substring).assertExists()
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
