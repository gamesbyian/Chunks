package io.github.gamesbyian.chunks

import android.content.ClipboardManager
import android.content.Context
import androidx.compose.material3.Surface
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.model.EnvironmentAvailability
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.EnvironmentTransferSnapshot
import io.github.gamesbyian.chunks.model.LifecycleReply
import io.github.gamesbyian.chunks.model.ObservedTransferState
import io.github.gamesbyian.chunks.model.ObservedChange
import io.github.gamesbyian.chunks.model.TransferChangeRecord
import io.github.gamesbyian.chunks.model.TransferChangeRecords
import io.github.gamesbyian.chunks.model.UnifiedTransferDetails
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** F08.13: an observation-only change record; unreported facts never make a change. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
class TransferChangeRecordTest {
    @get:Rule val rule = createComposeRule()
    @After fun clear() = TransferChangeRecords.clearForTest()

    private fun state(started: Boolean? = true, complete: Boolean? = false, error: Boolean = false,
        metadata: Boolean? = false, checking: Boolean? = false) =
        ObservedTransferState(started, complete, error, metadata, checking)

    @Test fun onlyReportedDifferencesAreChanges() {
        val record = TransferChangeRecord()
        assertTrue(record.record(1_000, state()))
        assertFalse("the same read again is not considered twice", record.record(1_000, state(started = false)))
        assertFalse("an older read is refused", record.record(500, state(started = false)))
        record.record(2_000, state(started = null, complete = null, metadata = null, checking = null))
        assertTrue("an unreported read makes no change", record.snapshot().changes.isEmpty())
        record.record(3_000, state(started = false))
        record.record(4_000, state(started = true, complete = true, error = true))
        assertEquals(listOf("Stopped", "Started", "Completed", "Client reported an error"),
            record.snapshot().changes.map { it.text })
        assertEquals(listOf(3_000L, 4_000L, 4_000L, 4_000L), record.snapshot().changes.map { it.atEpochMillis })
    }

    @Test fun anUnreportedReadCannotHideALaterChange() {
        val record = TransferChangeRecord()
        record.record(1_000, state(started = true))
        record.record(2_000, state(started = null))
        record.record(3_000, state(started = false))
        assertEquals("compared with the last REPORTED value", listOf("Stopped"), record.snapshot().changes.map { it.text })
    }

    @Test fun theRecordIsBoundedAndSaysSo() {
        val record = TransferChangeRecord(maxChanges = 2)
        record.record(0, state(started = true))
        (1..5L).forEach { record.record(it * 1_000, state(started = it % 2 == 0L)) }
        val snapshot = record.snapshot()
        assertEquals(2, snapshot.changes.size)
        assertEquals(3, snapshot.dropped)
        val lines = changeRecordLines(snapshot) { "t$it" }
        assertEquals(listOf("t5000: Stopped.", "t4000: Started.", "3 older changes are no longer kept.", "Watching since t0."), lines)
        assertEquals(listOf("No change seen since t7."),
            changeRecordLines(TransferChangeRecord().also { it.record(7, state()) }.snapshot()) { "t$it" })
    }

    private val key = UnifiedTransferKey.of(EnvironmentId("change-record-test"), "12".repeat(20))
    private fun detail(at: Long, started: Boolean, ppm: Int = 500_000, availability: EnvironmentAvailability = EnvironmentAvailability.LIVE) =
        UnifiedTransferDetails.resolve(key, listOf(EnvironmentTransferSnapshot(key.environment, availability, true, at,
            listOf(UnifiedTransferObservation(key, "Film", "Film", 100L, ppm, started, 0L, 0L, null)))), null, at + 10)

    @Test fun onlyCurrentReadsAreConsideredAndDetailsShowsTheRecord() {
        assertTrue(TransferChangeRecords.record(detail(1_000, true)))
        assertFalse("a stale read is not considered", TransferChangeRecords.record(detail(2_000, false, availability = EnvironmentAvailability.STALE)))
        assertTrue(TransferChangeRecords.of(key).snapshot().changes.isEmpty())
        TransferChangeRecords.clearForTest()

        val current = mutableStateOf(detail(1_000, true))
        rule.setContent { ChunksTheme { Surface { UnifiedTransferDetailPanel(current.value, "Test client", onBack = {}) } } }
        rule.waitUntil(5_000) { rule.onAllNodesWithText("No change seen since", substring = true).fetchSemanticsNodes().isNotEmpty() }
        current.value = detail(2_000, false)
        rule.waitUntil(5_000) { rule.onAllNodesWithText(": Stopped.", substring = true).fetchSemanticsNodes().isNotEmpty() }
        current.value = detail(3_000, false, ppm = 1_000_000)
        rule.waitUntil(5_000) { rule.onAllNodesWithText(": Completed.", substring = true).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText("their cause is unknown", substring = true).assertExists()
    }

    @Test fun reportsUseOnlyBoundedStateLabelsAndExactUtcTimes() {
        val changes = listOf(ObservedChange(1_000, "Started"), ObservedChange(2_000, "Completed"))
        val report = requireNotNull(reviewedChangeReport(changes, saved = true, dropped = 0))
        assertEquals(listOf("1970-01-01T00:00:02Z · Completed", "1970-01-01T00:00:01Z · Started"),
            report.lines().takeLast(2))
        assertTrue(report.contains("Saved observations on this device."))
        assertNull(reviewedChangeReport(changes + ObservedChange(3_000, "https://private.example/passkey"), false, 0))
        assertNull(reviewedChangeReport(List(51) { ObservedChange(it.toLong(), "Started") }, false, 0))
    }

    @Test fun detailsCopiesOnlyTheReviewedReportAndRevokesItOnLock() {
        val current = mutableStateOf(detail(1_000, true))
        val owner = DetailCopyOwner("exact-client-generation") { current.value.observation != null &&
            current.value.readState == io.github.gamesbyian.chunks.model.TransferDetailReadState.CURRENT }
        rule.setContent {
            ChunksTheme {
                Surface { UnifiedTransferDetailPanel(current.value, "Private account", onBack = {}, copyOwner = owner) }
            }
        }
        rule.waitUntil(5_000) { rule.onAllNodesWithText("No change seen since", substring = true).fetchSemanticsNodes().isNotEmpty() }
        rule.runOnIdle { current.value = detail(2_000, false) }
        rule.waitUntil(5_000) { rule.onAllNodesWithText("Review change report…").fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText("Copy change report").assertDoesNotExist()
        rule.onNodeWithText("Review change report…").performScrollTo().performClick()
        rule.onNodeWithText("Copy change report").performScrollTo().performClick()
        val clipboard = ApplicationProvider.getApplicationContext<Context>().getSystemService(ClipboardManager::class.java)
        val report = requireNotNull(reviewedChangeReport(listOf(ObservedChange(2_000, "Stopped")), false, 0))
        rule.runOnIdle {
            assertEquals(report, clipboard.primaryClip?.getItemAt(0)?.text?.toString())
            assertTrue(clipboard.primaryClipDescription?.extras?.getBoolean("android.content.extra.IS_SENSITIVE") == true)
            current.value = detail(3_000, false, availability = EnvironmentAvailability.LOCKED)
        }
        rule.onNodeWithText("Copy change report").assertDoesNotExist()
        rule.onNodeWithText("Changes seen by Chunks", substring = true).assertDoesNotExist()
    }

    @Test fun savedObservationsAreOptInScopedFilteredBoundedAndExpired() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val owner = "exact-account-one"
        val otherOwner = "exact-account-two"
        val hash = key.infoHash
        var now = 1_000_000L
        val store = TransferObservationHistoryStore(context) { now }
        assertNull(store.observe(owner, hash, now, listOf(ObservedChange(now, "Started"))))
        requireNotNull(store.edit(owner, hash, null, TransferObservationHistoryStore.Edit.ENABLE))
        assertEquals(emptyList<ObservedChange>(), store.observe(owner, hash, now,
            listOf(ObservedChange(now, "Started")))?.changes)
        now++
        val row = ObservedChange(now, "Stopped")
        val untrusted = ObservedChange(now, "announce.example/private-passkey")
        store.observe(owner, hash, now, listOf(row, row, untrusted))
        val reopened = TransferObservationHistoryStore(context) { now }
        assertEquals(listOf(row), reopened.observe(owner, hash.uppercase(), null, emptyList())?.changes)
        assertNull(reopened.observe(otherOwner, hash, now, listOf(row)))
        assertNull(reopened.observe(owner, "13".repeat(20), null, emptyList()))
        repeat(60) {
            now++
            reopened.observe(owner, hash, now, listOf(ObservedChange(now, "Completed")))
        }
        val stored = requireNotNull(reopened.observe(owner, hash, null, emptyList()))
        assertEquals(50, stored.changes.size)
        assertEquals(now - 49, stored.changes.first().atEpochMillis)
        val persisted = context.getSharedPreferences(TransferObservationHistoryStore.PREFS, Context.MODE_PRIVATE).all
            .entries.joinToString()
        assertFalse(persisted.contains(owner))
        assertFalse(persisted.contains(hash))
        assertFalse(persisted.contains("private-passkey"))
        assertTrue(reopened.confirmsReview(owner, hash, stored))
        assertFalse(reopened.confirmsReview(otherOwner, hash, stored))
        now += TransferObservationHistoryStore.RETENTION_MILLIS + 1
        assertFalse(reopened.confirmsReview(owner, hash, stored))
        assertEquals(persisted, context.getSharedPreferences(TransferObservationHistoryStore.PREFS,
            Context.MODE_PRIVATE).all.entries.joinToString())
        assertNull(reopened.observe(owner, hash, null, emptyList()))
        assertTrue(context.getSharedPreferences(TransferObservationHistoryStore.PREFS, Context.MODE_PRIVATE).all.isEmpty())
    }

    @Test fun durableCommandsKeepSeparateConsentAndNeverRecreateClearedReceipts() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val scope = "commands-account-one"
        val anotherScope = "commands-account-two"
        val hash = key.infoHash
        var now = 20_000_000L
        val firstStore = TransferObservationHistoryStore(context) { now }
        assertNull(firstStore.recordCommandRequest(scope, hash, ProtocolOperationKind.START) { true })
        val commandsOnly = requireNotNull(firstStore.editCommands(scope, hash, null, enable = true) { true })
        assertTrue(commandsOnly.receipts.isEmpty())
        assertFalse(requireNotNull(firstStore.observe(scope, hash, null, emptyList())).saveObservations)
        assertNull(firstStore.recordCommandRequest(scope, hash, ProtocolOperationKind.START) { false })
        assertNull(firstStore.recordCommandRequest(anotherScope, hash, ProtocolOperationKind.START) { true })
        val id = requireNotNull(firstStore.recordCommandRequest(scope, hash, ProtocolOperationKind.START) { true })

        val reopened = TransferObservationHistoryStore(context) { now }
        val unresolved = requireNotNull(reopened.observe(scope, hash, null, emptyList()))
        assertNull(unresolved.commands?.receipts?.single()?.outcome)
        now++
        reopened.recordCommandOutcome(anotherScope, hash, id, TransferObservationHistoryStore.CommandOutcome.VERIFIED) { true }
        reopened.recordCommandOutcome(scope, hash, id, TransferObservationHistoryStore.CommandOutcome.VERIFIED) { true }
        val verified = requireNotNull(reopened.observe(scope, hash, null, emptyList()))
        assertEquals(TransferObservationHistoryStore.CommandOutcome.VERIFIED, verified.commands?.receipts?.single()?.outcome)
        assertEquals(now, verified.commands?.receipts?.single()?.settledAt)
        assertNull(reopened.observe(anotherScope, hash, null, emptyList()))
        assertTrue(reopened.edit(scope, hash, verified.generation, TransferObservationHistoryStore.Edit.ENABLE)?.saveObservations == true)
        now++
        val pending = requireNotNull(reopened.recordCommandRequest(scope, hash, ProtocolOperationKind.STOP) { true })
        val current = reopened.observe(scope, hash, now, listOf(ObservedChange(now, "Started")))
        assertEquals(listOf("Started"), current?.changes?.map { it.text })
        reopened.editCommands(scope, hash, current?.commands, enable = false) { true }
        reopened.recordCommandOutcome(scope, hash, pending, TransferObservationHistoryStore.CommandOutcome.UNCERTAIN) { true }
        val after = reopened.observe(scope, hash, null, emptyList())
        assertNull(after?.commands)
        assertEquals(listOf("Started"), after?.changes?.map { it.text })
    }

    @Test fun commonLifecycleReportsRemainSeparateAcrossScopesAndRetiredOwners() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val store = TransferObservationHistoryStore(context)
        val local = TransferCollectionStore.LOCAL_ENGINE_SCOPE
        val remote = "scoped-rtorrent-connection"
        val hash = "d3".repeat(20)
        val wanted = ProtocolOperationKind.START
        store.editCommands(local, hash, null, enable = true) { true }
        var current = true
        val device = ProtocolCommandHistory(context, local, hash, wanted) { current }
        val server = ProtocolCommandHistory(context, remote, hash, wanted) { true }
        device.requested()
        server.requested()
        current = false
        device.completed(LifecycleReply.VERIFIED)
        server.completed(LifecycleReply.VERIFIED)
        assertNull(store.observe(local, hash, null, emptyList())?.commands?.receipts?.single()?.outcome)
        assertNull(store.observe(remote, hash, null, emptyList()))

        current = true
        val stopped = ProtocolCommandHistory(context, local, hash, ProtocolOperationKind.STOP) { current }
        stopped.requested()
        stopped.completed(LifecycleReply.ACKNOWLEDGED)
        val reopened = TransferObservationHistoryStore(context).observe(local, hash, null, emptyList())?.commands
        assertEquals(listOf(null, TransferObservationHistoryStore.CommandOutcome.ACKNOWLEDGED), reopened?.receipts?.map { it.outcome })
    }

    @Test fun pruningExpiresUnopenedHistoriesAndMakesRoomWithoutDroppingARecentAccount() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = context.getSharedPreferences(TransferObservationHistoryStore.PREFS, Context.MODE_PRIVATE)
        var now = 1_000_000L
        val store = TransferObservationHistoryStore(context) { now }
        val abandoned = (1 until TransferObservationHistoryStore.MAX_HISTORIES).map { "removed-account-$it" }
        for (scope in abandoned + "active-account") {
            store.edit(scope, key.infoHash, null, TransferObservationHistoryStore.Edit.ENABLE)
            now += 2
            store.observe(scope, key.infoHash, now, listOf(ObservedChange(now, "Stopped")))
        }
        assertEquals(TransferObservationHistoryStore.MAX_HISTORIES, prefs.all.size)
        assertTrue(runCatching { store.edit("new-account", key.infoHash, null,
            TransferObservationHistoryStore.Edit.ENABLE) }.isFailure)
        now += TransferObservationHistoryStore.RETENTION_MILLIS / 2
        val recent = ObservedChange(now, "Started")
        store.observe("active-account", key.infoHash, now, listOf(recent))
        now += TransferObservationHistoryStore.RETENTION_MILLIS / 2 + 100L
        TransferObservationHistoryStore(context) { now }.pruneExpired()
        assertEquals(1, prefs.all.size)
        assertEquals(listOf(recent), store.observe("active-account", key.infoHash, null, emptyList())?.changes)
        store.edit("new-account", key.infoHash, null, TransferObservationHistoryStore.Edit.ENABLE)
        assertEquals(2, prefs.all.size)
    }

    @Test fun clearedHistoryRejectsAnOlderObservationAndAStaleEdit() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        var now = 1_000L
        val store = TransferObservationHistoryStore(context) { now }
        val owner = "clear-history-test"
        val initial = requireNotNull(store.edit(owner, key.infoHash, null, TransferObservationHistoryStore.Edit.ENABLE))
        now += 10
        val old = ObservedChange(now, "Completed")
        store.observe(owner, key.infoHash, now, listOf(old))
        val cleared = requireNotNull(store.edit(owner, key.infoHash, initial.generation,
            TransferObservationHistoryStore.Edit.CLEAR))
        now++
        val fresh = ObservedChange(now, "Started")
        store.observe(owner, key.infoHash, old.atEpochMillis, listOf(old))
        store.observe(owner, key.infoHash, now, listOf(fresh))
        assertTrue(runCatching { store.edit(owner, key.infoHash, initial.generation,
            TransferObservationHistoryStore.Edit.DISABLE) }.isFailure)
        assertEquals(cleared.copy(changes = listOf(fresh)), store.observe(owner, key.infoHash, null, emptyList()))
    }

    @Test fun detailsCanSaveAndStopSavingHistoryForItsExactAccount() {
        val scope = "details-history-test"
        val current = mutableStateOf(detail(System.currentTimeMillis() - 10_000, true))
        rule.setContent {
            ChunksTheme { Surface { UnifiedTransferDetailPanel(current.value, "Test client", onBack = {}, privateOwnerScope = scope) } }
        }
        fun waitFor(text: String) = rule.waitUntil(5_000) {
            rule.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()
        }
        waitFor("Save future observations")
        rule.onNodeWithText("Save future observations").performScrollTo().performClick()
        waitFor("New observations will be saved")
        val store = TransferObservationHistoryStore(ApplicationProvider.getApplicationContext())
        val started = requireNotNull(store.observe(scope, key.infoHash, null, emptyList()))
        rule.waitUntil(5_000) { System.currentTimeMillis() > started.enabledAfter }
        current.value = detail(System.currentTimeMillis(), false)
        waitFor(": Stopped.")
        assertEquals(listOf("Stopped"), store.observe(scope, key.infoHash, null, emptyList())?.changes?.map { it.text })
        rule.onNodeWithText("Stop saving observations…").performScrollTo().performClick()
        val newer = requireNotNull(store.edit(scope, key.infoHash, started.generation, TransferObservationHistoryStore.Edit.CLEAR))
        rule.waitUntil(5_000) { System.currentTimeMillis() > newer.enabledAfter }
        current.value = detail(System.currentTimeMillis(), false, ppm = 1_000_000)
        waitFor(": Completed.")
        rule.onNodeWithText("Stop and clear").performScrollTo().performClick()
        waitFor("The saved history change could not be confirmed.")
        assertEquals(newer.enabledAfter, store.observe(scope, key.infoHash, null, emptyList())?.enabledAfter)
        rule.onNodeWithText("Stop saving observations…").performScrollTo().performClick()
        rule.onNodeWithText("Stop and clear").performScrollTo().performClick()
        waitFor("Saving stopped and saved observations cleared.")
        assertNull(store.observe(scope, key.infoHash, null, emptyList()))
    }
}
