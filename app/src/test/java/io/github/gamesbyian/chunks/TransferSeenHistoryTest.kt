package io.github.gamesbyian.chunks

import android.content.Context
import androidx.compose.ui.test.printToString
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.TorrentIdentity
import io.github.gamesbyian.chunks.model.TransferActionKind
import io.github.gamesbyian.chunks.model.TransferActionOrigin
import io.github.gamesbyian.chunks.model.TransferActionResult
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** F02.11, O034/O077: a difference between two lists is recorded as seen, and its cause only as far as it is known. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h1600dp-xxhdpi")
class TransferSeenHistoryTest {
    @get:Rule val rule = createComposeRule()
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val client = "c1".repeat(32)
    private var at = System.currentTimeMillis() - 3_600_000
    private var sent: List<TransferAction>? = emptyList()
    private fun hash(n: Int) = "%040x".format(n)
    private fun key(n: Int) = UnifiedTransferKey.of(EnvironmentId(client), hash(n))
    private fun row(n: Int, started: Boolean? = true, ppm: Int? = 500_000, error: Boolean = false) = UnifiedTransferObservation(
        key(n), "Private name $n", "Private name $n", 100, ppm, started, 0, 0, 0, hasError = error)
    /** A new instance each time: what one process saved is all the next one has. */
    private fun store() = TransferSeenStore(context) { sent }
    private fun list(vararg rows: UnifiedTransferObservation) { at += 60_000; store().observe(client, at, rows.toList()) }
    private fun seen(n: Int) = store().of(key(n)).map { it.event }
    private fun command(n: Int, environment: String = client) = TransferAction(1, at, privateTransferRecordKey(environment, hash(n)),
        TransferActionStore.environmentKey(environment), TransferActionKind.STOP, TransferActionOrigin.PERSON, TransferActionResult.VERIFIED)

    @Before @After fun clean() { store().setEnabled(false) }

    @Test fun nothingIsKeptUntilItIsChosenAndTurningItOffErasesEverything() {
        list(row(1)); list(row(1, started = false))
        assertFalse(store().enabled)
        assertTrue(store().read().isEmpty())
        assertTrue(store().setEnabled(true))
        list(row(1)); list(row(1, started = false))
        assertEquals(1, store().read().size)
        val file = File(context.noBackupFilesDir, "transfer-seen-v1.json")
        assertFalse(file.readText().contains("Private name"))
        assertFalse(file.readText().contains(hash(1)))
        assertTrue(store().setEnabled(false))
        assertFalse(file.exists())
        assertTrue(store().read().isEmpty())
    }

    @Test fun eachDifferenceIsOneEventBetweenTwoListsAlsoAfterARestart() {
        store().setEnabled(true)
        list(row(1), row(2), row(3), row(4, started = false))
        assertTrue("the first list is only the start", store().read().isEmpty())
        list(row(1, started = false, ppm = 1_000_000), row(2, started = false, error = true), row(4), row(5))
        assertEquals(listOf(TransferSeenEvent.FINISHED), seen(1))
        assertEquals(listOf(TransferSeenEvent.FAILED), seen(2))
        assertEquals(listOf(TransferSeenEvent.REMOVED), seen(3))
        assertEquals(listOf(TransferSeenEvent.STARTED), seen(4))
        assertEquals(listOf(TransferSeenEvent.ADDED), seen(5))
        assertTrue(store().read().all { it.since == at - 60_000 && it.at == at })
        val count = store().read().size
        list(row(1, started = null, ppm = null), row(2, started = false, error = true), row(4), row(5))
        assertEquals("a fact the client left out is not a change", count, store().read().size)
        list()
        assertEquals("a client that is still loading its list lost nothing", count, store().read().size)
        store().observe(client, at - 600_000, listOf(row(9)))
        assertEquals("an older list says nothing", count, store().read().size)
        list(*(10..60).map { row(it) }.toTypedArray(), row(1), row(2, started = false, error = true), row(4), row(5))
        assertEquals(TransferSeenEvent.MANY, store().read()[count].event)
        assertTrue(seen(10).isEmpty())
    }

    @Test fun combinedMembershipChangesCollapseWithoutHidingRetainedJobEvents() {
        assertTrue(store().setEnabled(true))
        list(row(1), *(2..14).map { row(it) }.toTypedArray())
        // Thirteen removals and thirteen arrivals exceed the limit together.
        list(row(1, started = false), *(15..27).map { row(it) }.toTypedArray())
        assertEquals(listOf(TransferSeenEvent.MANY, TransferSeenEvent.STOPPED), store().read().map { it.event })
        assertEquals(listOf(TransferSeenEvent.STOPPED), seen(1))
        assertTrue(seen(2).isEmpty())
        assertTrue(seen(15).isEmpty())
    }

    @Test fun onlySilenceTowardsThatClientSupportsTheConclusionThatItWasNotChunks() {
        store().setEnabled(true)
        fun stopped(commands: List<TransferAction>?): TransferSeenCause {
            list(row(1), row(2))
            sent = commands
            list(row(1, started = false), row(2))
            return store().of(key(1)).last().cause
        }
        assertEquals(TransferSeenCause.NOT_CHUNKS, stopped(emptyList()))
        assertEquals(TransferSeenCause.THIS_TRANSFER, stopped(listOf(command(1))))
        assertEquals(TransferSeenCause.THIS_CLIENT, stopped(listOf(command(2))))
        assertEquals(TransferSeenCause.NOT_CHUNKS, stopped(listOf(command(1, environment = "d2".repeat(32)))))
        assertEquals("command history is off", TransferSeenCause.UNKNOWN, stopped(null))
        val report = requireNotNull(seenReport(store().read()))
        assertTrue(report.contains("inferred: not Chunks on this device"))
        assertFalse(report.contains(hash(1)) || report.contains(client) || report.contains("Private name"))
        assertNull(seenReport(emptyList()))
    }

    @Test fun unchangedPollAdvancesTheLiveBaselineWithoutReadingCommandsOrWriting() {
        var commandReads = 0
        val history = TransferSeenStore(context) { commandReads++; emptyList() }
        assertTrue(history.setEnabled(true))
        history.observe(client, at, listOf(row(1), row(2)))
        val file = File(context.noBackupFilesDir, "transfer-seen-v1.json")
        val first = file.readText()
        val unchangedAt = at + 60_000
        history.observe(client, unchangedAt, listOf(row(1), row(2)))
        assertEquals(first, file.readText())
        assertEquals(0, commandReads)

        history.observe(client, unchangedAt + 60_000, listOf(row(1, started = false), row(2)))
        assertEquals(unchangedAt, history.read().single().since)
        assertEquals(1, commandReads)
    }

    @Test fun consecutiveUnchangedReadsCheckpointEvenWhenEveryPollIsRecent() {
        val history = store()
        assertTrue(history.setEnabled(true))
        val hybrid = UnifiedTransferKey.verified(EnvironmentId(client), TorrentIdentity(hash(1), "ab".repeat(32)))
        val listed = row(1).copy(key = hybrid)
        val stable = listOf(listed, row(2))
        history.observe(client, at, stable)
        val file = File(context.noBackupFilesDir, "transfer-seen-v1.json")
        val first = file.readText()
        for (minute in 1..9) history.observe(client, at + minute * 60_000L, stable)
        assertEquals(first, file.readText())

        val checkpoint = at + 10 * 60_000L
        history.observe(client, checkpoint, stable)
        assertFalse(first == file.readText())

        sent = listOf(command(1).copy(at = checkpoint,
            transfer = privateTransferRecordKey(client, hybrid.storedIdentity())))
        val restored = store()
        restored.observe(client, checkpoint + 60_000, listOf(listed.copy(started = false), row(2)))
        val stopped = restored.of(hybrid).single()
        assertEquals(checkpoint, stopped.since)
        assertEquals(TransferSeenEvent.STOPPED, stopped.event)
        assertEquals(TransferSeenCause.THIS_TRANSFER, stopped.cause)
    }

    @Test fun optionsTurnsItOnShowsWhatWasSeenAndErasesItOnlyAfterAsking() {
        rule.setContent { ChunksTheme { androidx.compose.foundation.layout.Column { TransferSeenHistoryOptions() } } }
        rule.waitForIdle()
        fun has(tag: String) = rule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
        rule.waitUntil(5_000) { rule.onAllNodes(hasTestTag("$SEEN_HISTORY_TAG.enabled") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithTag("$SEEN_HISTORY_TAG.enabled").performClick()
        // The write is real background I/O, which a loaded run can hold up for seconds.
        try { rule.waitUntil(30_000) { store().enabled } } catch (late: androidx.compose.ui.test.ComposeTimeoutException) {
            throw AssertionError("Recording was not turned on:\n" + rule.onRoot().printToString(), late)
        }
        TransferSeenStore.shared(context).let { it.observe(client, at, listOf(row(1), row(2))); it.observe(client, at + 60_000, listOf(row(1))) }
        rule.waitUntil(5_000) { has("$SEEN_HISTORY_TAG.review") }
        rule.onNodeWithTag("$SEEN_HISTORY_TAG.review").performClick()
        rule.onNodeWithText("No longer on the client", substring = true).assertExists()
        rule.onNodeWithTag("$SEEN_HISTORY_TAG.enabled").performClick()
        rule.onNodeWithText("Stop recording and erase all 1 recorded changes?").assertExists()
        assertTrue(store().enabled)
        rule.onNodeWithText("Stop and erase").performClick()
        rule.waitUntil(5_000) { !store().enabled }
    }
}
