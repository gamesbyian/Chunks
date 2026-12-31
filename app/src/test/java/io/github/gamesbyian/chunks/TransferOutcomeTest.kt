package io.github.gamesbyian.chunks

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.content.ClipDescription
import android.content.ClipboardManager

import androidx.compose.material3.Surface
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.model.EnvironmentAvailability
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.EnvironmentTransferSnapshot
import io.github.gamesbyian.chunks.model.TransferDetailReadState
import io.github.gamesbyian.chunks.model.UnifiedTransferDetails
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** An exact transfer's optional device-local outcome and manual checkpoint. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
class TransferOutcomeTest {
    @get:Rule val rule = createComposeRule()
    private val context get() = ApplicationProvider.getApplicationContext<android.content.Context>()
    private val hash = "ab".repeat(20)
    private val scope = "local-app"
    private fun read(ppm: Int?, current: Boolean = true, pending: Boolean? = false, checking: Boolean? = false,
        error: Boolean = false) = OutcomeObservation(current, ppm, pending, checking, error, OutcomeEvidenceSource.LOCAL_ENGINE)

    @Test fun earlierGoalIsOptInAndCarriesNoCompletionOrNextStep() {
        val store = TransferOutcomeStore(context)
        val local = TransferCollectionStore.LOCAL_ENGINE_SCOPE
        val pair = io.github.gamesbyian.chunks.model.TorrentIdentity(hash, "f".repeat(64))
        val owner = io.github.gamesbyian.chunks.engine.LocalVerifiedInfohashes(pair, "generation")
        val original = TransferOutcome.start(1).withGoal("Inspect subtitles", 2).markGoalDone(true, 3)
            .observe(read(1_000_000), 4).withNextStep("Watch", read(1_000_000), 5)
        val target = TransferOutcome.start(6)
        store.save(local, hash, null, original)
        assertNull(store.earlierGoal(owner))
        store.save(local, pair.encode(), null, target)
        val selection = requireNotNull(store.earlierGoal(owner))
        assertFalse(store.copyEarlierGoal(selection, owner) { false })
        assertFalse(store.copyEarlierGoal(selection, owner.copy(nativeRegistration = "other")) { true })
        val revised = original.withGoal("Different", 7)
        store.save(local, hash, original, revised)
        assertFalse(store.copyEarlierGoal(selection, owner) { true })
        store.save(local, hash, revised, original)
        assertTrue(store.copyEarlierGoal(requireNotNull(store.earlierGoal(owner)), owner) { true })
        val saved = requireNotNull(TransferOutcomeStore(context).read(local, pair.encode()).outcome)
        assertEquals(original.ownGoal, saved.ownGoal)
        assertNull(saved.ownGoalMarkedAtMillis)
        assertNull(saved.dataVerified)
        assertNull(saved.checkpoint)
        assertEquals(original, store.read(local, hash).outcome)
        assertNull(store.earlierGoal(owner))
        assertFalse(store.copyEarlierGoal(selection, owner) { true })
    }

    @Test fun onlyACurrentSettledCompleteReadVerifiesData() {
        assertTrue(read(1_000_000).verifiesData)
        assertFalse("last known is not current", read(1_000_000, current = false).verifiesData)
        assertFalse(read(999_999).verifiesData)
        assertFalse("unknown progress is never complete", read(null).verifiesData)
        assertFalse(read(1_000_000, pending = true).verifiesData)
        assertTrue("an unreported pending flag does not block a reported complete read",
            read(1_000_000, pending = null).verifiesData)
        assertFalse(read(1_000_000, checking = true).verifiesData)
        assertFalse(read(1_000_000, error = true).verifiesData)
    }

    @Test fun theReceiptIsMonotonicUntilTheUserClearsIt() {
        val start = TransferOutcome.start(10)
        assertSame("an incomplete read changes nothing", start, start.observe(read(500_000), 20))
        val verified = start.observe(read(1_000_000), 30)
        assertEquals(OutcomeReceipt(30, OutcomeEvidenceSource.LOCAL_ENGINE), verified.dataVerified)
        assertSame("a later lower read keeps the receipt", verified, verified.observe(read(100_000), 40))
        assertSame("a later complete read does not move the receipt time", verified, verified.observe(read(1_000_000), 50))
        assertNull(verified.clearVerification(60).dataVerified)
        assertEquals(TransferOutcome.Aggregate.COMPLETE_VERIFIED, verified.aggregate)
    }

    @Test fun anOwnGoalIsOnlyEverMarkedDoneByThePerson() {
        val withGoal = TransferOutcome.start(1).observe(read(1_000_000), 2).withGoal("  Watch with family ", 3)
        assertEquals("Watch with family", withGoal.ownGoal)
        assertEquals("verified data is not the person's goal", TransferOutcome.Aggregate.IN_PROGRESS, withGoal.aggregate)
        val marked = withGoal.markGoalDone(true, 4)
        assertEquals(TransferOutcome.Aggregate.COMPLETE_WITH_YOUR_CONFIRMATION, marked.aggregate)
        assertNull("editing the goal drops the old mark", marked.withGoal("Something else", 5).ownGoalMarkedAtMillis)
        assertEquals(4L, marked.withGoal("Watch with family", 5).ownGoalMarkedAtMillis)
        assertNull("a blank goal removes it", marked.withGoal("  ", 6).ownGoal)
        assertEquals(TransferOutcome.Aggregate.IN_PROGRESS,
            TransferOutcome.start(1).withGoal("x", 2).markGoalDone(true, 3).aggregate)
    }

    @Test fun storeRoundTripsUnderTheExactIdentityAndRefusesUnreadableRecords() {
        val store = TransferOutcomeStore(context)
        val outcome = TransferOutcome(5, 9, OutcomeReceipt(7, OutcomeEvidenceSource.CLIENT_READ), "Goal", 8)
        assertEquals(TransferOutcomeStore.SaveStatus.VERIFIED, store.save(scope, hash, null, outcome).status)
        assertEquals(outcome, store.read(scope, hash.uppercase()).outcome)
        assertNull("another scope is another identity", store.read("other", hash).outcome)
        assertNull("another hash is another identity", store.read(scope, "cd".repeat(20)).outcome)
        assertEquals("a stale expected value is refused", TransferOutcomeStore.SaveStatus.CONFLICT,
            store.save(scope, hash, null, TransferOutcome.start(1)).status)
        assertEquals(outcome, store.read(scope, hash).outcome)
        for (raw in listOf("{}", "not json", """{"schema":2,"created":1,"updated":1}""",
            """{"schema":1,"created":1,"updated":1,"extra":true}""",
            """{"schema":1,"created":1,"updated":1,"verifiedAt":3}""",
            """{"schema":1,"created":5,"updated":1}""")) {
            try { TransferOutcomeStore.decode(raw); fail("accepted $raw") } catch (_: IllegalStateException) {}
        }
        assertEquals(outcome, TransferOutcomeStore.decode(TransferOutcomeStore.encode(outcome)))
        assertEquals(TransferOutcomeStore.SaveStatus.VERIFIED, store.save(scope, hash, outcome, null).status)
        assertNull(store.read(scope, hash).outcome)
    }

    @Test fun cachedReceiptAfterAnUnconfirmedWriteNeedsExplicitConfirmation() {
        val prefs = context.getSharedPreferences("chunks_transfer_outcomes_v1", Context.MODE_PRIVATE)
        var failCommit = true
        val writer = TransferOutcomeStore(object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
                object : SharedPreferences by prefs {
                    override fun edit(): SharedPreferences.Editor {
                        val delegate = prefs.edit()
                        return object : SharedPreferences.Editor by delegate {
                            override fun commit(): Boolean = delegate.commit() && !failCommit
                        }
                    }
                }
        })
        val reader = TransferOutcomeStore(context)
        val principal = "$scope-outcome-recovery"
        val receipt = OutcomeReceipt(7, OutcomeEvidenceSource.CLIENT_READ)
        val saved = TransferOutcome(5, 9, receipt)
        try {
            assertEquals(TransferOutcomeStore.SaveStatus.UNVERIFIED, writer.save(principal, hash, null, saved).status)
            assertEquals(TransferOutcomeStore.Observation(saved, writeUnverified = true), reader.read(principal, hash))
            assertNull(reader.reviewReceipt(principal, hash, receipt))

            failCommit = false
            assertEquals(TransferOutcomeStore.SaveStatus.VERIFIED, writer.save(principal, hash, saved, saved).status)
            assertNotNull(reader.reviewReceipt(principal, hash, receipt))
        } finally {
            failCommit = false
            writer.save(principal, hash, reader.read(principal, hash).outcome, null)
        }
    }

    @Test fun wordingNeverClaimsMoreThanTheReadOrReceipt() {
        val start = TransferOutcome.start(1)
        assertEquals(listOf("Data verified: not yet. 42% verified so far."), dataMilestoneLines(start, read(420_000)))
        assertEquals(listOf("Data verified: not yet. Waiting for a current read of this transfer."),
            dataMilestoneLines(start, read(1_000_000, current = false)))
        assertEquals(listOf("Data verified: not yet. The client does not report verified progress."),
            dataMilestoneLines(start, read(null)))
        val lines = dataMilestoneLines(start.observe(read(1_000_000), 2), read(10_000))
        assertTrue(lines[0].startsWith("Data verified: complete. Local engine piece check, "))
        assertEquals("The current read shows less than complete. The earlier receipt stays until you clear it.", lines[1])
    }

    @Test fun aCheckpointExtendsAnExistingOutcomeWithoutChangingItsReceiptOrGoal() {
        val legacy = """{"schema":1,"created":1,"updated":4,"verifiedAt":2,"verifiedSource":"LOCAL_ENGINE","goal":"Watch","goalMarkedAt":4}"""
        val original = TransferOutcomeStore.decode(legacy)
        assertNull(original.checkpoint)
        val saved = original.withNextStep("  Check playback  ", read(999_999, current = false), 5)
        assertEquals(OutcomeCheckpoint("Check playback", 5, null), saved.checkpoint)
        assertEquals(original.dataVerified, saved.dataVerified)
        assertEquals(original.ownGoalMarkedAtMillis, saved.ownGoalMarkedAtMillis)
        assertEquals(saved, TransferOutcomeStore.decode(TransferOutcomeStore.encode(saved)))
        val cleared = saved.withNextStep(null, read(500_000), 6)
        assertEquals(original.copy(updatedAtMillis = 6), TransferOutcomeStore.decode(TransferOutcomeStore.encode(cleared)))
        for (checkpoint in listOf("""{"nextStep":"x","savedAt":5,"progressPpm":1000001}""",
            """{"nextStep":"x","savedAt":5,"operation":"retry"}""")) {
            try {
                TransferOutcomeStore.decode("""{"schema":2,"created":1,"updated":5,"checkpoint":$checkpoint}""")
                fail("Accepted an invalid checkpoint")
            } catch (_: IllegalStateException) { }
        }
    }

    @Test fun aCheckpointUsesOnlySettledProgressEvenWhenTheCurrentReadReportsComplete() {
        val start = TransferOutcome.start(1)
        for (unsettled in listOf(read(1_000_000, checking = true), read(1_000_000, error = true))) {
            assertNull(unsettled.settledProgressPpm)
            assertEquals(OutcomeCheckpoint("Check playback", 5, null),
                start.withNextStep("Check playback", unsettled, 5).checkpoint)
        }
        assertEquals(1_000_000, start.withNextStep("Check playback", read(1_000_000), 5).checkpoint?.progressPpm)
    }

    private val key = UnifiedTransferKey.of(EnvironmentId("outcome-details-test"), hash)
    private fun detail(ppm: Int) = UnifiedTransferDetails.resolve(key, listOf(EnvironmentTransferSnapshot(key.environment,
        EnvironmentAvailability.LIVE, true, 100L, listOf(UnifiedTransferObservation(key, "Film", "Film", 100L, ppm,
            true, 0L, 0L, null)))), null, 110L)
    private fun waitText(text: String) =
        rule.waitUntil(10_000) { rule.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }

    @Test fun detailsTracksRecordsAndStopsAnOutcomeWithoutTouchingTheTransfer() {
        val store = TransferOutcomeStore(context)
        val current = mutableStateOf(detail(600_000))
        var clock = 1_000L
        rule.setContent {
            ChunksTheme {
                Surface {
                    val details = current.value
                    UnifiedTransferDetailPanel(details, "Test client", onBack = {}, collections = { transfer ->
                        TransferOutcomeSection(scope, transfer.key.infoHash,
                            OutcomeObservation.of(transfer, details.readState == TransferDetailReadState.CURRENT, true)) { clock }
                    })
                }
            }
        }
        waitText("Track outcome")
        assertNull("viewing Details writes nothing", store.read(scope, hash).outcome)
        rule.onNodeWithText("Track outcome").performScrollTo().performClick()
        waitText("Data verified: not yet. 60% verified so far.")
        rule.onNodeWithText("Outcome: in progress").assertExists()
        assertNull(store.read(scope, hash).outcome?.dataVerified)

        rule.onNodeWithText("Add your own goal").performScrollTo().performClick()
        rule.onNodeWithTag("transfer-outcome-goal-input").performScrollTo().assertIsEnabled().performTextInput("Watch tonight")
        rule.onNodeWithText("Save your goal").performScrollTo().performClick()
        waitText("Not marked done. Chunks cannot check this goal.")

        clock = 2_000L
        current.value = detail(1_000_000)
        waitText("Data verified: receipt recorded.")
        assertEquals(OutcomeReceipt(2_000L, OutcomeEvidenceSource.LOCAL_ENGINE), store.read(scope, hash).outcome?.dataVerified)
        rule.onNodeWithText("Outcome: in progress").assertExists()

        rule.onNodeWithText("Mark your goal done").performScrollTo().performClick()
        waitText("Outcome: complete, including your own confirmation")
        rule.onNodeWithText("Marked done by you, ", substring = true).assertExists()

        current.value = detail(300_000)
        waitText("The current read shows less than complete. The earlier receipt stays until you clear it.")
        assertEquals(2_000L, store.read(scope, hash).outcome?.dataVerified?.observedAtMillis)

        rule.onNodeWithText("Stop tracking outcome").performScrollTo().performClick()
        waitText("Stopped tracking this outcome.")
        assertNull(store.read(scope, hash).outcome)
        rule.onNodeWithText("Film").assertExists()
    }

    @Test fun reviewedDataReceiptCopiesOnlyVerifiedFactsAndRevokesOnAnotherWrite() {
        val store = TransferOutcomeStore(context)
        val recorded = OutcomeReceipt(120L, OutcomeEvidenceSource.LOCAL_ENGINE)
        val saved = TransferOutcome(createdAtMillis = 100L, updatedAtMillis = 120L, dataVerified = recorded,
            ownGoal = "Private goal fixture", checkpoint = OutcomeCheckpoint("Private next step", 120L, 1_000_000))
        assertEquals(TransferOutcomeStore.SaveStatus.VERIFIED, store.save(scope, hash, null, saved).status)
        val details = detail(1_000_000)
        rule.setContent {
            ChunksTheme {
                UnifiedTransferDetailPanel(details, "Test client", onBack = {}, collections = { transfer ->
                    TransferOutcomeSection(scope, transfer.key.infoHash, OutcomeObservation.of(transfer, true, true),
                        copyOwner = DetailCopyOwner(transfer.key) { true })
                })
            }
        }
        waitText("Review copy of data receipt")
        rule.onNodeWithText("Review copy of data receipt").performScrollTo().performClick()
        waitText("Verified data receipt")
        rule.onNodeWithText("Copy verified data receipt").performScrollTo().performClick()
        rule.runOnIdle {
            val manager = context.getSystemService(ClipboardManager::class.java)
            val clip = manager.primaryClip?.getItemAt(0)?.text?.toString()
            assertEquals("Data verified: complete. " + recorded.source.label + ", " +
                outcomeTime(recorded.observedAtMillis) + ".", clip)
            assertTrue(manager.primaryClipDescription?.extras?.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE) == true)
            assertEquals(saved, store.read(scope, hash).outcome)
            assertEquals(TransferOutcomeStore.SaveStatus.VERIFIED,
                store.save(scope, hash, saved, saved.clearVerification(140L)).status)
        }
        waitText("The saved receipt changed. Review it again.")
        rule.onNodeWithText("Copy verified data receipt").assertDoesNotExist()
    }

    @Test fun detailsReopensTheSavedNextStepAndShowsCurrentProgressWithoutWriting() {
        val store = TransferOutcomeStore(context)
        val initial = TransferOutcome.start(100)
        assertEquals(TransferOutcomeStore.SaveStatus.VERIFIED, store.save(scope, hash, null, initial).status)
        val shown = mutableStateOf(true)
        val current = mutableStateOf(detail(600_000))
        val exactStep = "Check  playback 雪"
        rule.setContent {
            if (shown.value) ChunksTheme {
                val details = current.value
                UnifiedTransferDetailPanel(details, "Test client", onBack = {}, collections = { transfer ->
                    TransferOutcomeSection(scope, transfer.key.infoHash,
                        OutcomeObservation.of(transfer, details.readState == TransferDetailReadState.CURRENT, true),
                        copyOwner = DetailCopyOwner(transfer.key) { shown.value }) { 1_000L }
                })
            }
        }
        waitText("Save a next step")
        rule.onNodeWithText("Save a next step").performScrollTo().performClick()
        rule.onNodeWithText("Your next step").performScrollTo().performTextInput(exactStep)
        rule.onNodeWithText("Save next step").performScrollTo().performClick()
        waitText("Next step saved on this device.")
        val stored = store.read(scope, hash).outcome
        val checkpoint = OutcomeCheckpoint(exactStep, 1_000L, 600_000)
        assertEquals(checkpoint, stored?.checkpoint)
        assertNull(store.read("another client", hash).outcome)
        assertNull(store.reviewNextStep("another client", hash, checkpoint))

        shown.value = false
        rule.waitForIdle()
        current.value = detail(750_000)
        shown.value = true
        waitText("Continue task")
        rule.onNodeWithText("Continue task").performScrollTo().performClick()
        waitText("Your next step: $exactStep")
        waitText("Verified progress when saved was 60%. The client now reports 75%.")
        assertEquals(stored, store.read(scope, hash).outcome)

        rule.onNodeWithText("Copy next step").assertDoesNotExist()
        rule.onNodeWithText("Review copy of next step").performScrollTo().performClick()
        waitText("Private next step")
        rule.onNodeWithText("Copy next step").performScrollTo().performClick()
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        rule.waitUntil(5_000) { clipboard.primaryClip?.getItemAt(0)?.text?.toString() == exactStep }
        assertTrue(clipboard.primaryClipDescription?.extras?.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE) == true)
        assertEquals(stored, store.read(scope, hash).outcome)

        rule.onNodeWithText("Clear next step").performScrollTo().performClick()
        waitText("Next step cleared.")
        assertEquals(initial.copy(updatedAtMillis = 1_000L), store.read(scope, hash).outcome)
        assertNull(store.reviewNextStep(scope, hash, checkpoint))
        rule.waitUntil(5_000) { rule.onAllNodesWithText("Copy next step").fetchSemanticsNodes().isEmpty() }
        assertEquals(exactStep, clipboard.primaryClip?.getItemAt(0)?.text?.toString())
    }
}
