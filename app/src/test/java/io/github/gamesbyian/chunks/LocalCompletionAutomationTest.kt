package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.engine.localRecordIdentity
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
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.engine.LocalTransferState
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import java.util.concurrent.atomic.AtomicReference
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
class LocalCompletionAutomationTest {
    @get:Rule val compose = createComposeRule()

    @Test fun earlierSessionWarningIsClearableWithoutCreatingAWatchOrAnOffer() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val store = LocalCompletionHistoryStore(context)
        val mark = LocalCompletionHistoryStore.Checkpoint(java.util.UUID.randomUUID().toString(),
            System.currentTimeMillis(), 2)
        assertTrue(store.clear())
        try {
            assertTrue(store.append(emptyList(), checkpoint = mark))
            compose.setContent {
                Column(Modifier.verticalScroll(rememberScrollState())) { LocalCompletionAutomationOptions(null) }
            }
            awaitText("Rules still waiting at the last saved check: 2", true)
            awaitText("No active session rules.")
            assertTrue(store.read().isEmpty())
            compose.onNodeWithText("Clear rule history").performScrollTo().performClick()
            awaitText("No recent rule activity.")
            assertTrue(LocalCompletionNotices.earlierWatches(context).isEmpty())
        } finally { store.clear() }
    }

    @Test fun applyingSettingsRequiresAnExactSelectionAndSeparateConfirmation() {
        val watches = LocalCompletionWatches()
        val sourceRule = LocalCompletionWatches.Rule("Weekend", requireWifi = true, offerHandoff = true)
        assertTrue(watches.watch(row("one"), listOf(1), sourceRule))
        assertTrue(watches.watch(row("two"), listOf(2, 3), LocalCompletionWatches.Rule("Films")))
        assertTrue(watches.watch(row("three"), listOf(4), LocalCompletionWatches.Rule("Music")))
        val source = requireNotNull(watches.reviewRule(1))
        val targets = watches.copyTargets(source)
        var saved = false
        compose.setContent {
            CopyCompletionSettings(source, targets, { true }, { error("cancelled") }, { saved = true }, watches)
        }
        compose.onNodeWithText("Rule 2 · Films").performScrollTo().performClick()
        compose.onNodeWithText("Review selected rules").performClick()
        assertFalse(saved)
        assertEquals(targets, watches.copyTargets(source))
        compose.onNodeWithText("Apply to 1 rule").performClick()
        compose.waitForIdle()
        assertTrue(saved)
        assertEquals(source, watches.reviewRule(1))
        assertNull(watches.reviewRule(2))
        assertEquals(targets.last(), watches.reviewRule(3))
        val updated = requireNotNull(watches.reviewRule(4))
        assertEquals(sourceRule.copy(name = "Films"), updated.rule)
        assertEquals(2, updated.selectedFiles)
        assertEquals(listOf(targets.last()), watches.copyTargets(source))
    }

    @Test fun copyingSettingsIsAtomicAndRetiresInFlightObservations() {
        val watches = LocalCompletionWatches()
        val first = row("one")
        val second = row("two")
        val third = row("three")
        val preset = LocalCompletionWatches.Rule("Weekend", requireCharging = true)
        assertTrue(watches.watch(first, listOf(1), preset))
        assertTrue(watches.watch(second, listOf(2)))
        assertTrue(watches.watch(third, listOf(3)))
        val source = requireNotNull(watches.reviewRule(1))
        val targets = watches.copyTargets(source)
        assertFalse(watches.copySettings(source, targets + targets.first()))
        assertFalse(watches.copySettings(source, listOf(source)))
        watches.cancelRule(3)
        assertFalse(watches.copySettings(source, targets))
        assertEquals(targets.first(), watches.reviewRule(2))
        assertTrue(watches.watch(third, listOf(4)))
        val current = watches.copyTargets(source)
        assertEquals(2, current.size)
        val done = second.copy(state = LocalTransferState.FINISHED, progressPpm = 1_000_000, doneBytes = 32)
        watches.observe(listOf(first, done, third), readCompletion = {
            assertTrue(watches.copySettings(source, current))
            LocalCompletionObservation(done, listOf(2), true)
        }, deliver = { error("Old evidence cannot deliver") })
        assertEquals(0, watches.copyTargets(source).size)
        assertFalse(watches.copySettings(source, current))
        watches.observe(listOf(first, done, third), readCompletion = {
            LocalCompletionObservation(done, listOf(2), true)
        }, deliver = { error("Unconfirmed charging cannot deliver") })
        assertEquals(LocalCompletionWatches.Outcome.CONDITION_UNMET,
            watches.outcomes.value[LocalCompletionWatches.key(second)])
    }

    @Test fun activeEditorLoadsAndComparesATemplateWithoutReplacingTheLiveRuleUntilApply() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val preset = LocalCompletionWatches.Rule("Template", requireWifi = true,
            minimumBatteryPercent = 37, match = LocalCompletionWatches.Rule.Match.ANY, offerHandoff = true)
        val initial = requireNotNull(LocalCompletionTemplates.save(context, emptyList(), preset))
        val watches = LocalCompletionWatches()
        assertTrue(watches.watch(row("template-edit"), listOf(2), LocalCompletionWatches.Rule("Original", requireCharging = true)))
        val review = requireNotNull(watches.reviewRule(watches.centre.value.single().id))
        val selection = requireNotNull(watches.selectionFor(review))
        val saved = requireNotNull(LocalCompletionTemplates.restrict(context, initial, initial.single(), selection))
        assertFalse(saved.single().accepts(null))
        compose.setContent {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                CompletionTemplateEditor(null, null, emptyList(), true, cancel = {}, test = null,
                    active = review.rule, selection = selection, save = { watches.revise(review, it) })
            }
        }
        fun tap(text: String) {
            awaitText(text)
            compose.onNodeWithText(text).performScrollTo().performClick()
        }
        tap("Download templates")
        tap("Use template 1 in preview")
        tap("Compare with active rule")
        awaitText("Proposed changes", substring = true)
        assertEquals(review, watches.reviewRule(review.id))
        assertEquals(saved, LocalCompletionTemplates.read(context))
        tap("Apply to this active rule")
        val after = requireNotNull(watches.reviewRule(watches.centre.value.single().id))
        assertNull(watches.selectionFor(review))
        assertTrue(saved.single().accepts(watches.selectionFor(after)))
        assertEquals(preset.copy(name = "Original"), after.rule)
        assertEquals(review.selectedFiles, after.selectedFiles)
        assertEquals(review.selectedBytes, after.selectedBytes)
    }

    @Test fun settingsTestsConditionsWithoutEnablingAndConfirmsBeforeDeletion() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val store = LocalCompletionTemplates
        val saved = store.save(context, emptyList(),
            LocalCompletionWatches.Rule("Private name", requireWifi = true, minimumBatteryPercent = 37))!!
        val before = LocalCompletionNotices.watches.centre.value
        compose.setContent {
            Column(Modifier.verticalScroll(rememberScrollState())) { LocalCompletionAutomationOptions(null) }
        }
        fun tap(text: String) {
            awaitText(text)
            compose.onNodeWithText(text).performScrollTo().performClick()
        }
        tap("Download templates")
        tap("Test template 1")
        awaitText("Conditions only. No action scheduled.", substring = true)
        compose.onNodeWithText("Selected condition group", substring = true).assertExists()
        compose.onNodeWithText("Private name", substring = true).assertDoesNotExist()
        assertEquals(before, LocalCompletionNotices.watches.centre.value)
        tap("Delete template 1")
        tap("Keep template")
        assertEquals(saved, store.read(context))
        tap("Delete template 1")
        tap("Confirm deletion")
        awaitText("No saved templates.")
        assertTrue(store.read(context)!!.isEmpty())
    }

    @Test fun templateRoundTripIsInertAndStillRequiresExactSelectionAtEnable() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(AppNoticeChannel.STATUS.id, "Device transfers", NotificationManager.IMPORTANCE_LOW))
        val status = row("template")
        val key = LocalCompletionWatches.key(status)
        val selection = AtomicReference(listOf(0))
        compose.setContent {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                LocalCompletionNoticePanel(status, current = true) {
                    LocalCompletionObservation(status, selection.get(), verifiedFilesComplete = false)
                }
            }
        }
        fun tap(text: String) {
            awaitText(text)
            compose.onNodeWithText(text).performScrollTo().performClick()
        }
        tap("Notify when selected files finish")
        tap("Only while charging")
        tap("Offer delivery review")
        tap("Download templates")
        tap("Save as template")
        awaitText("Template saved.")
        compose.onNodeWithText("Close templates").performClick()
        tap("Close rule preview")
        tap("Notify when selected files finish")
        tap("Download templates")
        tap("Use template 1 in preview")
        awaitText("Template applied to this preview. No notice was scheduled.")
        compose.onNodeWithText("After the notice,", substring = true).assertExists()
        compose.onNodeWithText("All conditions").assertExists()
        assertNull(LocalCompletionNotices.watches.outcomes.value[key])
        tap("Download templates")
        tap("Delete template 1")
        tap("Confirm deletion")
        awaitText("Template deleted.")
        compose.onNodeWithText("Close templates").performClick()
        selection.set(listOf(1))
        tap("Enable completion rule")
        awaitText("The selected files changed. Review the download again.")
        assertNull(LocalCompletionNotices.watches.outcomes.value[key])
        assertTrue(LocalCompletionTemplates.read(context)!!.isEmpty())
    }

    @Test fun notificationSettingsReturnStillRequiresFreshPreviewAndApproval() {
        val app = ApplicationProvider.getApplicationContext<android.app.Application>()
        val manager = app.getSystemService(NotificationManager::class.java)
        val shadow = org.robolectric.Shadows.shadowOf(manager)
        shadow.setNotificationsEnabled(false)
        val status = row("settings")
        val reads = java.util.concurrent.atomic.AtomicInteger()
        try {
            compose.setContent {
                Column {
                    LocalCompletionNoticePanel(status, current = true) {
                        reads.incrementAndGet()
                        LocalCompletionObservation(status, listOf(0), verifiedFilesComplete = false)
                    }
                }
            }
            compose.onNodeWithText("Notify when selected files finish").performClick()
            awaitText("Open completion notification settings")
            compose.onNodeWithText("Open completion notification settings").performClick()
            val intent = org.robolectric.Shadows.shadowOf(app).nextStartedActivity
            assertEquals(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS, intent.action)
            assertEquals(app.packageName, intent.getStringExtra(android.provider.Settings.EXTRA_APP_PACKAGE))
            shadow.setNotificationsEnabled(true)
            compose.waitForIdle()
            assertEquals(0, reads.get())
            assertNull(LocalCompletionNotices.watches.outcomes.value[LocalCompletionWatches.key(status)])
        } finally { shadow.setNotificationsEnabled(true) }
    }

    @Test fun previewIsReadOnlyAndEnableRejectsAnEqualSizeSelectionChange() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(AppNoticeChannel.STATUS.id,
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
            compose.onNodeWithText("Notify when selected files finish").performClick()
            awaitText("Preview only. No notice was scheduled.")
            assertEquals(null, LocalCompletionNotices.watches.outcomes.value[key])
            assertEquals(0, manager.activeNotifications.size)

            selection.set(listOf(1))
            compose.onNodeWithText("Enable completion rule").performScrollTo().performClick()
            awaitText("The selected files changed. Review the download again.")
            assertEquals(null, LocalCompletionNotices.watches.outcomes.value[key])

            compose.onNodeWithText("Notify when selected files finish").performClick()
            awaitText("Preview only. No notice was scheduled.")
            compose.onNode(hasText("Rule name") and hasSetTextAction())
                .performScrollTo().performTextReplacement("Evening completion")
            compose.onNodeWithText("Offer delivery review").performScrollTo().performClick()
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
            compose.onNodeWithText("Enable completion rule").performScrollTo().performClick()
            awaitText("Watching this download while its current engine session runs.")
            assertEquals(LocalCompletionWatches.Outcome.WATCHING, LocalCompletionNotices.watches.outcomes.value[key])
            assertTrue(LocalCompletionNotices.watches.reviewRule(LocalCompletionNotices.watches.centre.value.single().id)!!.rule.offerHandoff)
            assertEquals("Evening completion", LocalCompletionNotices.watches.centre.value.single().activeName)
            assertEquals(0, manager.activeNotifications.size)
        } finally {
            LocalCompletionNotices.watches.cancel(key)
            LocalCompletionNotices.watches.clearHistory()
        }
    }

    @Test fun offerIsReviewedBeforeRevocationAndNeverReappears() = reviewHandoff(false)

    @Test fun sendRequiresASecondTapAfterRecipientSelection() = reviewHandoff(true)

    private fun reviewHandoff(send: Boolean) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val notices = LocalCompletionNotices
        assertTrue(notices.clearHistory(context))
        val status = row("handoff")
        val done = status.copy(state = LocalTransferState.SEEDING, progressPpm = 1_000_000, doneBytes = 32)
        val rule = LocalCompletionWatches.Rule("Private name", offerHandoff = true)
        try {
            assertTrue(notices.watches.watch(status, listOf(1), rule))
            notices.watches.observe(listOf(done), { LocalCompletionObservation(done, listOf(1), true) }) { true }
            notices.publishHistory(context)
            val receipt = notices.readHistory(context)!!.single()
            val target = if (send) installCompletionRecipient(context, "approved") else null
            val app = org.robolectric.Shadows.shadowOf(context as android.app.Application)
            compose.setContent {
                Column(Modifier.verticalScroll(rememberScrollState())) { LocalCompletionAutomationOptions(null) }
            }
            awaitText("Review app handoff")
            compose.onNodeWithText("Review app handoff").performScrollTo().performClick()
            awaitText(completionSummary(receipt))
            compose.onNodeWithText("Private name", substring = true).assertDoesNotExist()
            compose.onNodeWithText("Send once").assertDoesNotExist()
            compose.onNodeWithText("Copy summary").assertExists()
            if (target == null) {
                assertEquals(emptyList<String>(), completionRecipients(context).map { it.component.flattenToShortString() })
                compose.waitUntil(5_000) {
                    compose.onAllNodes(hasText("Checking available apps…")).fetchSemanticsNodes().isEmpty()
                }
                compose.onNodeWithText("No compatible app available.").assertExists()
                compose.onNodeWithText("Revoke handoff").performScrollTo().performClick()
                awaitText("App handoff revoked.")
                assertEquals(LocalCompletionWatches.Outcome.HANDOFF_REVOKED, notices.readHistory(context)!!.single().outcome)
            } else {
                awaitText(target.flattenToShortString())
                compose.onNodeWithText(target.flattenToShortString()).performScrollTo().performClick()
                assertEquals(null, app.peekNextStartedActivity())
                compose.onNodeWithText("Send once").performClick()
                compose.waitUntil(5_000) { app.peekNextStartedActivity() != null }
                val intent = app.nextStartedActivity
                assertEquals(target, intent.component)
                assertEquals(completionSummary(receipt), intent.getStringExtra(android.content.Intent.EXTRA_TEXT))
                compose.waitUntil(5_000) {
                    notices.readHistory(context)?.singleOrNull()?.outcome == LocalCompletionWatches.Outcome.HANDOFF_SUBMITTED
                }
            }
            compose.onNodeWithText("Review app handoff").assertDoesNotExist()
            assertEquals(null, app.peekNextStartedActivity())
        } finally {
            notices.clearHistory(context)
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

    @Test fun revisingDuringVerificationRetiresOldEvidenceAndKeepsTheSelection() {
        val watches = LocalCompletionWatches(capacity = 1)
        val start = row("revision")
        val done = start.copy(state = LocalTransferState.FINISHED, progressPpm = 1_000_000, doneBytes = 32)
        assertTrue(watches.watch(start, listOf(2), LocalCompletionWatches.Rule("Original")))
        val before = requireNotNull(watches.reviewRule(watches.centre.value.single().id))
        val draft = LocalCompletionWatches.Rule("Other", requireCharging = true)
        watches.observe(listOf(done), readCompletion = {
            assertTrue(watches.revise(before, draft))
            LocalCompletionObservation(done, listOf(2), true)
        }, deliver = { error("Old verification cannot deliver") })
        val after = requireNotNull(watches.reviewRule(watches.centre.value.single().id))
        assertEquals(draft.copy(name = "Original"), after.rule)
        assertFalse(watches.revise(before, before.rule))
        watches.cancelRule(before.id)
        assertEquals(after, watches.reviewRule(after.id))
        watches.observe(listOf(done), readCompletion = { LocalCompletionObservation(done, listOf(1), true) },
            deliver = { error("Wrong selection") })
        assertEquals(LocalCompletionWatches.Outcome.FILES_CHANGED, watches.centre.value.single().outcome)
        assertFalse(watches.revise(after, before.rule))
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

    @Test fun utcWindowsCheckOnceAcrossMidnightAndNeverCatchUpAfterAMiss() {
        val unknown = DeviceTransferConditions(null, null, null, null)
        val window = requireNotNull(CompletionHours.parse("22:30-05:15"))
        val rule = LocalCompletionWatches.Rule("Night", hours = window)
        for (bad in listOf("00:00-00:00", "24:00-06:00", "08:60-09:00", "1:00-02:00", "00:00-01:00Z"))
            assertNull(CompletionHours.parse(bad))
        val day = requireNotNull(CompletionHours.parse("05:15-22:30"))
        for ((clock, inside) in listOf("22:29" to false, "22:30" to true, "00:00" to true, "05:14" to true, "05:15" to false)) {
            val time = requireNotNull(io.github.gamesbyian.chunks.model.ClockMinute.localTime(clock))
            assertEquals(!inside, day.includes(time))
            for (match in LocalCompletionWatches.Rule.Match.entries) {
                val timed = rule.copy(match = match)
                assertFalse(timed.permits { unknown })
                assertEquals(inside != (match == LocalCompletionWatches.Rule.Match.NONE),
                    timed.permits { unknown.copy(utcTime = time) })
            }
            val watches = LocalCompletionWatches()
            val job = row("hours")
            assertTrue(watches.watch(job, listOf(0), rule))
            val complete = job.copy(state = LocalTransferState.FINISHED, progressPpm = 1_000_000, doneBytes = job.wantedBytes)
            var sent = 0
            for (now in listOf(time, window.start)) {
                watches.observe(listOf(complete), { LocalCompletionObservation(complete, listOf(0), true) },
                    readConditions = { unknown.copy(utcTime = now) }) { sent += it; true }
            }
            assertEquals(if (inside) 1 else 0, sent)
        }
    }

    @Test fun bothBoundariesAreOneInclusiveSelectionCondition() {
        val unknown = DeviceTransferConditions(null, null, null, null)
        val rule = LocalCompletionWatches.Rule("Range", minimumSelectedMiB = 2, maximumSelectedMiB = 4)
        val mib = 1048576L
        assertTrue(validSelectionRange("2", "2"))
        assertFalse(validSelectionRange("2", "1"))
        assertFalse(validSelectionRange("", "2147483648"))
        assertTrue(validSelectionRange("", "4"))
        for (match in LocalCompletionWatches.Rule.Match.entries) {
            val ranged = rule.copy(match = match)
            assertFalse(ranged.permits { unknown })
            val invert = match == LocalCompletionWatches.Rule.Match.NONE
            for (n in listOf(2 * mib - 1, 2 * mib, 4 * mib, 4 * mib + 1)) {
                assertEquals((n in 2 * mib..4 * mib) != invert, ranged.permits(n) { unknown })
            }
        }
        assertTrue(rule.copy(minimumSelectedMiB = null).permits(1) { unknown })
        assertFalse(rule.copy(minimumSelectedMiB = null).permits(Long.MAX_VALUE) { unknown })
    }

    @Test fun selectedSizeUsesExactWantedBytesAfterVerification() {
        val rule = LocalCompletionWatches.Rule("Size", minimumSelectedMiB = 2048)
        val limit = 2147483648L
        val unknown = DeviceTransferConditions(null, null, null, null)
        val none = rule.copy(match = LocalCompletionWatches.Rule.Match.NONE)
        assertFalse(none.permits { unknown })
        assertTrue(none.permits(limit - 1) { unknown })
        assertFalse(none.permits(limit) { unknown })
        val any = rule.copy(match = LocalCompletionWatches.Rule.Match.ANY, requireWifi = true)
        assertTrue(any.permits(limit) { error("A confirmed size already meets Any") })
        assertFalse(any.permits(limit - 1) { unknown })
        assertFalse(rule.copy(requireWifi = true).permits(limit - 1) { error("Size already rules out All") })
        assertTrue(rule.permits(limit) { error("Size does not need Android conditions") })
        var sampled = 0
        val network = rule.copy(requireWifi = true, requireCharging = true)
        assertTrue(network.permits(limit) {
            sampled++
            unknown.copy(wifi = true, charging = true)
        })
        assertEquals(1, sampled)
        for (bytes in listOf(limit - 1, limit)) {
            val watches = LocalCompletionWatches()
            val job = row("sized").copy(wantedBytes = bytes)
            assertTrue(watches.watch(job, listOf(0), rule))
            val complete = job.copy(state = LocalTransferState.FINISHED, progressPpm = 1_000_000, doneBytes = bytes)
            var sent = 0
            watches.observe(listOf(complete), { LocalCompletionObservation(complete, listOf(0), true) },
                readConditions = { unknown }) { sent += it; true }
            assertEquals(if (bytes == limit) 1 else 0, sent)
        }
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

    @Test fun activeRuleCheckUsesOneSampleAndLeavesTheWatchesUntouched() {
        val watches = LocalCompletionWatches()
        assertTrue(watches.watch(row("plain"), listOf(0)))
        assertTrue(watches.watch(row("unknown"), listOf(1), LocalCompletionWatches.Rule("Sensitive", requireWifi = true)))
        assertTrue(watches.watch(row("low"), listOf(2), LocalCompletionWatches.Rule("Battery", minimumBatteryPercent = 70)))
        val before = watches.centre.value
        val reviews = before.map { requireNotNull(watches.reviewRule(it.id)) }
        val report = completionRuleCheck(reviews, DeviceTransferConditions(null, false, true, 69))
        assertTrue(report.contains("Rule 1 · would pass"))
        assertTrue(report.contains("Rule 2 · unknown, would be blocked"))
        assertTrue(report.contains("Rule 3 · would be blocked"))
        assertTrue(report.contains("69%"))
        assertFalse(report.contains("Sensitive"))
        assertEquals(before, watches.centre.value)
    }

    @Test fun activeDownloadCanBeReusedAsAnInertTemplate() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val watches = LocalCompletionNotices.watches
        val status = row("reusable")
        val rule = LocalCompletionWatches.Rule("Private label", requireWifi = true, offerHandoff = true)
        try {
            assertTrue(watches.watch(status, listOf(0), rule))
            val before = watches.centre.value
            val id = before.single { it.outcome == LocalCompletionWatches.Outcome.WATCHING }.id
            compose.setContent {
                Column(Modifier.verticalScroll(rememberScrollState())) { LocalCompletionAutomationOptions(null) }
            }
            fun tap(text: String) {
                awaitText(text)
                compose.onNodeWithText(text).performScrollTo().performClick()
            }
            tap("Test all active rules")
            awaitText("Rule $id · ", substring = true)
            tap("Review rule $id")
            tap("Reuse as template")
            tap("Save as template")
            awaitText("Template saved.")
            val stored = LocalCompletionTemplates.read(context)!!.single()
            assertEquals(rule.copy(name = LocalCompletionWatches.Rule.SUGGESTED_NAME), stored.rule)
            assertEquals(before, watches.centre.value)
        } finally {
            watches.cancel(LocalCompletionWatches.key(status))
            watches.clearHistory()
        }
    }

    @Test fun reviewedCollectionStaysOnOneWatchAndRequiresASecondNativeReadAfterNotice() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(AppNoticeChannel.STATUS.id,
            "Device transfers", NotificationManager.IMPORTANCE_LOW))
        val running = row("collection preview")
        val files = listOf(0)
        val owner = LocalCompletionNotices
        val scope = TransferCollectionStore.LOCAL_ENGINE_SCOPE
        val key = LocalCompletionWatches.key(running)
        val record = running.localRecordIdentity()
        try {
            compose.setContent {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    LocalCompletionNoticePanel(running, current = true) { LocalCompletionObservation(running, files, false) }
                }
            }
            compose.onNodeWithText("Notify when selected files finish").performClick()
            awaitText("Preview only. No notice was scheduled.")
            compose.onNode(hasText("Also add to Collection (optional)") and hasSetTextAction())
                .performScrollTo().performTextReplacement("Linux")
            compose.onNodeWithText("Offer delivery review").assertDoesNotExist()
            assertTrue(TransferCollectionStore(context).readForEdit(scope, record).isEmpty())
            compose.onNodeWithText("Enable completion rule").performScrollTo().performClick()
            awaitText("Watching this download while its current engine session runs.")
            val active = requireNotNull(owner.watches.reviewRule(owner.watches.centre.value.single().id))
            assertEquals("Linux", active.collection?.name)
            assertFalse(owner.watches.revise(active, active.rule.copy(offerHandoff = true)))
            val done = running.copy(state = LocalTransferState.SEEDING, progressPpm = 1_000_000, doneBytes = running.wantedBytes)
            var reads = 0
            owner.observe(context, listOf(done)) {
                reads++
                LocalCompletionObservation(done, files, true)
            }
            assertEquals(2, reads)
            assertEquals(listOf("Linux"), TransferCollectionStore(context).readForEdit(scope, record))
            awaitText(LocalCompletionWatches.Outcome.COLLECTION_CONFIRMED.description)
        } finally {
            owner.watches.cancel(key)
            owner.clearHistory(context)
            manager.cancelAll()
        }
    }

    @Test fun previewingAnErrorRuleCannotNotifyUntilTheExactRuleIsEnabled() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(AppNoticeChannel.STATUS.id,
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
            compose.onNodeWithText("Notify on download error").performClick()
            awaitText("Preview only. No notice was scheduled.")
            compose.onNodeWithText("Download templates").performScrollTo().performClick()
            awaitText("Save as template")
            compose.onNodeWithText("Save as template").performScrollTo().performClick()
            awaitText("Template saved.")
            assertTrue(requireNotNull(LocalCompletionTemplates.read(context)).single().rule.onError)
            compose.onNodeWithText("Close templates").performClick()
            observeFailure()
            assertTrue(manager.activeNotifications.isEmpty())

            compose.onNodeWithText("Enable error rule").performScrollTo().performClick()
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
            manager.cancelAll()
        }
    }

    @Test fun savedSelectionRestoresOnlyAnExactNewPreviewAndNeverReplaysAfterCompletion() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(AppNoticeChannel.STATUS.id,
            "Device transfers", NotificationManager.IMPORTANCE_LOW))
        val running = row("after restart")
        val old = LocalCompletionWatches.key(row("previous session"))
        val selection = LocalCompletionTemplates.Selection(old, 32, listOf(1))
        val preset = LocalCompletionWatches.Rule("Device error", requireWifi = true, onError = true)
        val store = LocalCompletionTemplates
        val saved = requireNotNull(store.saveSelection(context, emptyList(), preset, selection))
        val observed = AtomicReference(LocalCompletionObservation(running, listOf(1), false))
        val shown = androidx.compose.runtime.mutableStateOf(running)
        val find = "Find rules saved for this selection"
        fun click(text: String) {
            awaitText(text)
            compose.onNodeWithText(text).performScrollTo().performClick()
        }
        try {
            compose.setContent {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    LocalCompletionNoticePanel(shown.value, current = true) { observed.get() }
                }
            }
            click(find)
            awaitText("Review matching rule 1")
            observed.set(LocalCompletionObservation(running, listOf(2), false))
            click("Review matching rule 1")
            awaitText("The template or selected files changed. Check again.")
            observed.set(LocalCompletionObservation(running, listOf(1), false))
            click(find)
            click("Review matching rule 1")
            awaitText("Enable error rule")
            assertNull(LocalCompletionNotices.watches.outcomes.value[LocalCompletionWatches.key(running)])
            val done = running.copy(state = LocalTransferState.FINISHED, progressPpm = 1_000_000, doneBytes = 32)
            observed.set(LocalCompletionObservation(done, listOf(1), true))
            compose.runOnIdle { shown.value = done }
            click(find)
            awaitText("Selected files verified complete now.", true)
            compose.onNodeWithText("Review matching rule 1").assertDoesNotExist()
            assertNull(LocalCompletionNotices.watches.outcomes.value[LocalCompletionWatches.key(done)])
        } finally { store.remove(context, saved, saved.single()) }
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
