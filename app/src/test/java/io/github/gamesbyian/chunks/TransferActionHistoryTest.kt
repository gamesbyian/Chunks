package io.github.gamesbyian.chunks

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.TransferActionKind
import io.github.gamesbyian.chunks.model.TransferActionOrigin
import io.github.gamesbyian.chunks.model.TransferActionResult
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import java.util.concurrent.Executor
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** F13.14 and F02.11: the record is bounded, private, clearable and never more certain than the command was. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xxhdpi")
class TransferActionHistoryTest {
    @get:Rule val rule = createComposeRule()
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val hash = "ab".repeat(20)
    private val local = EnvironmentSnapshots.LOCAL.value
    private val person = TransferActionOrigin.PERSON
    private var now = 1_800_000_000_000L
    private val direct = Executor { it.run() }

    private fun store(writer: Executor = direct) = TransferActionStore(context, { now }, writer)
    private fun packed() = context.getSharedPreferences(TransferActionStore.PREFS, Context.MODE_PRIVATE).getString("rows", null)

    @Before @After fun clean() {
        TransferActionStore.shared(context).run { clear(); setEnabled(true) }
    }

    @Test fun aCommandSurvivesRestartWithoutClaimingAResultOrNamingTheTransfer() {
        val first = store()
        val id = requireNotNull(first.requested(local, hash, TransferActionKind.REMOVE, person))
        assertEquals(TransferActionResult.REQUESTED, store().of(local, setOf(hash)).single().result)
        first.settled(id, TransferActionResult.UNCERTAIN)
        assertEquals(TransferActionResult.UNCERTAIN, store().of(local, setOf(hash)).single().result)
        assertTrue("another client's same transfer is separate", store().of("ef".repeat(32), setOf(hash)).isEmpty())
        val saved = requireNotNull(packed())
        assertFalse(saved.contains(hash, ignoreCase = true))
        val report = requireNotNull(actionReport(store().read()))
        assertFalse(report.contains(hash, ignoreCase = true))
        assertTrue(report.contains("may have been applied, not confirmed"))
    }

    @Test fun rowsAndAgeAreBoundedAndAnUnreadableRowIsDroppedAlone() {
        val store = store()
        repeat(TransferActionStore.MAX_ROWS + 5) { store.requested(local, hash, TransferActionKind.START, person) }
        assertEquals(TransferActionStore.MAX_ROWS, store().read().size)
        now += TransferActionStore.RETENTION_MS + 1
        assertTrue(store().read().isEmpty())
        store().requested(local, hash, TransferActionKind.STOP, person)
        val row = requireNotNull(packed()).removePrefix("[").removeSuffix("]")
        assertEquals(1, TransferActionStore.decode("[$row,[1,2],\"x\"]").size)
        assertTrue(TransferActionStore.decode("{").isEmpty())
    }

    @Test fun clearingBeatsAQueuedWriteAndOffRecordsNothing() {
        val queued = ArrayDeque<Runnable>()
        val store = store { queued += it }
        store.requested(local, hash, TransferActionKind.START, person)
        assertTrue(store.clear())
        queued.forEach(Runnable::run)
        assertTrue(store().read().isEmpty())
        assertTrue(store.setEnabled(false))
        assertNull(store.requested(local, hash, TransferActionKind.START, person))
        assertTrue(store.setEnabled(true))
        assertNotNull(store.requested(local, hash, TransferActionKind.START, person))
    }

    @Test fun commandBurstQueuesOneWriteOfTheLatestRows() {
        val queued = ArrayDeque<Runnable>()
        val recording = store { queued += it }
        repeat(16) {
            val id = requireNotNull(recording.requested(local, hash, TransferActionKind.START, person))
            recording.settled(id, TransferActionResult.VERIFIED)
        }

        assertEquals(1, queued.size)
        assertNull(packed())
        queued.removeFirst().run()
        assertEquals(recording.read(), store().read())
        assertEquals(List(16) { TransferActionResult.VERIFIED }, store().read().map { it.result })
    }

    @Test fun aLateResultNeverLandsOnACommandSentAfterClearing() {
        val store = store()
        val removed = requireNotNull(store.requested(local, hash, TransferActionKind.REMOVE_DATA, person))
        assertTrue(store.clear())
        val other = requireNotNull(store.requested(local, "ef".repeat(20), TransferActionKind.STOP, person))
        store.settled(other, TransferActionResult.VERIFIED)
        store.settled(removed, TransferActionResult.FOUND_ABSENT)
        assertEquals(listOf(TransferActionKind.STOP to TransferActionResult.VERIFIED), store.read().map { it.kind to it.result })
    }

    @Test fun aRulesHeldRequestIsDroppedWhileAPersonsRefusalIsKept() {
        val store = store()
        val rule = requireNotNull(store.requested(local, hash, TransferActionKind.START, TransferActionOrigin.RETRY))
        val mine = requireNotNull(store.requested(local, hash, TransferActionKind.START, person))
        store.settled(rule, TransferActionResult.REFUSED)
        store.settled(mine, TransferActionResult.REFUSED)
        assertEquals(listOf(person), store.read().map { it.origin })
    }

    @Test fun detailsShowsOnlyThisTransferAndOptionsClearsAfterConfirmation() {
        val shared = TransferActionStore.shared(context)
        val remote = "cd".repeat(32)
        shared.settled(requireNotNull(shared.requested(remote, hash, TransferActionKind.STOP, TransferActionOrigin.SEEDING)),
            TransferActionResult.VERIFIED)
        shared.requested(local, hash, TransferActionKind.RECHECK, person)
        rule.setContent {
            Column(androidx.compose.ui.Modifier.verticalScroll(rememberScrollState())) {
                val commands = rememberTransferCommandHistory(UnifiedTransferKey.of(EnvironmentId(remote), hash))
                TransferActionSection(commands?.actions.orEmpty(), null)
                TransferActionHistoryOptions()
            }
        }
        fun shown(text: String) = rule.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().size
        rule.waitUntil(5_000) { shown("Stop · requested by Smart Seeding · confirmed.") == 1 && shown("(2)") == 1 }
        assertEquals(0, shown("Recheck · requested by you"))
        rule.onNodeWithTag("$ACTION_HISTORY_TAG.enabled").performScrollTo().assertIsOn().performClick()
        // The switch follows the saved choice, a moment after the store does.
        rule.waitUntil(5_000) {
            !shared.enabled && runCatching { rule.onNodeWithTag("$ACTION_HISTORY_TAG.enabled").assertIsOff() }.isSuccess
        }
        rule.onNodeWithTag("$ACTION_HISTORY_TAG.clear").performScrollTo().performClick()
        assertEquals(2, shared.read().size)
        rule.onNodeWithText("Clear history").performScrollTo().performClick()
        rule.waitUntil(5_000) { shown("No commands recorded.") == 1 && shown("Commands sent") == 0 }
        assertTrue(shared.read().isEmpty())
    }

    @Test fun theReviewedHistoryIsSharedAsAReadOnlyFileWithExactlyThatText() {
        val shared = TransferActionStore.shared(context)
        shared.requested(local, hash, TransferActionKind.RECHECK, person)
        val report = requireNotNull(actionReport(shared.read()))
        val app = org.robolectric.Shadows.shadowOf(context as android.app.Application)
        rule.setContent {
            Column(androidx.compose.ui.Modifier.verticalScroll(rememberScrollState())) { TransferActionHistoryOptions() }
        }
        rule.waitUntil(5_000) {
            rule.onAllNodesWithText("Review command history (1)").fetchSemanticsNodes().size == 1
        }
        assertEquals("nothing is offered before the review", 0,
            rule.onAllNodesWithText("Share command history as a file").fetchSemanticsNodes().size)
        rule.onNodeWithTag("$ACTION_HISTORY_TAG.review").performScrollTo().performClick()
        rule.onNodeWithTag("$ACTION_HISTORY_TAG.share").performScrollTo().performClick()
        rule.waitUntil(10_000) { app.peekNextStartedActivity() != null }
        val chooser = requireNotNull(app.nextStartedActivity)
        assertEquals(android.content.Intent.ACTION_CHOOSER, chooser.action)
        val share = requireNotNull(chooser.getParcelableExtra(android.content.Intent.EXTRA_INTENT, android.content.Intent::class.java))
        assertEquals("text/plain", share.type)
        assertEquals(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION, share.flags and
            (android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION))
        val uri = requireNotNull(share.getParcelableExtra(android.content.Intent.EXTRA_STREAM, android.net.Uri::class.java))
        val file = java.io.File(io.github.gamesbyian.chunks.exports.OwnedDiagnosticExportProvider.folder(context),
            requireNotNull(uri.lastPathSegment))
        assertEquals(report, file.readText())
    }
}
