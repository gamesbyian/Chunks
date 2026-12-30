package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.engine.LocalQueueActivity
import io.github.gamesbyian.chunks.engine.LocalQueueDeletion
import io.github.gamesbyian.chunks.engine.LocalTransferState
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.model.TorrentIdentity
import kotlinx.coroutines.launch
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xxhdpi")
class LocalCapacityDialogTest {
    @get:Rule val rule = createComposeRule()

    @Test fun hidingTheHostCancelsConsentAndCannotLetAnOldDecisionCompleteANewReview() {
        val host = CapacityReviewHost<String, String>()
        val visible = mutableStateOf(true)
        val answers = mutableMapOf<String, String?>()
        lateinit var launch: (String, Any?) -> Unit
        lateinit var finish: (String?) -> Unit
        rule.setContent {
            val scope = rememberCoroutineScope()
            SideEffect {
                launch = { request, lease ->
                    scope.launch { answers[request] = host.review(request, lease) }
                }
            }
            host.Host(visible.value) { request, complete ->
                SideEffect { finish = complete }
                Column { Text("Review $request") }
            }
        }
        val original = rule.runOnIdle {
            requireNotNull(host.lease).also { launch("first", it) }
        }
        rule.onNodeWithText("Review first").assertExists()
        val late = rule.runOnIdle {
            val callback = finish
            launch("overlapping", original)
            visible.value = false
            callback
        }
        rule.runOnIdle {
            assertEquals(mapOf("first" to null, "overlapping" to null), answers)
            visible.value = true
        }
        rule.runOnIdle {
            launch("stale", original)
            launch("next", requireNotNull(host.lease))
        }
        rule.onNodeWithText("Review next").assertExists()
        rule.runOnIdle {
            late("old approval")
            assertEquals(mapOf("first" to null, "overlapping" to null, "stale" to null), answers)
            finish("current approval")
        }
        rule.runOnIdle { assertEquals("current approval", answers["next"]) }
    }

    @Test fun destructiveSelectionNeedsItsOwnReviewAndCanStillBeCancelled() = destructiveReview(null)

    @Test fun hybridDeletionShowsBothDigestsAtSeparatePermanentConsent() =
        destructiveReview(TorrentIdentity("a".repeat(40), "d".repeat(64)))

    private fun destructiveReview(identity: TorrentIdentity?) {
        val row = LocalTransferStatus("a".repeat(40), "Active", LocalTransferState.DOWNLOADING, false,
            0, 100, 0, 0, 0, 0, "/fixture", null, nativeReviewToken = "active", verifiedV2Identity = identity)
        val target = row.copy(name = "Target", infoHash = "b".repeat(40), stopped = true, nativeReviewToken = "target", verifiedV2Identity = null)
        val plan = LocalStartCapacity(target, listOf(row, target),
            LocalQueueActivity(1, 2, -1, 1, false, false, emptyList()), setOf(target.infoHash))
        val request = LocalCapacityStartReview.Request(plan, mapOf(row.infoHash to
            LocalQueueDeletion.Scope(listOf(LocalQueueDeletion.Entry("/fixture/test.bin", 100, 1)), 100, identity, row.nativeReviewToken)))
        val responses = mutableListOf<LocalCapacityStartReview.Approval?>()
        rule.setContent { ChunksTheme { LocalCapacityPrompt(request) { responses += it } } }
        fun click(text: String) {
            rule.onNode(hasScrollToIndexAction()).performScrollToNode(hasText(text))
            rule.onNodeWithText(text).assertHeightIsAtLeast(48.dp).performClick()
        }
        rule.onNodeWithText("0 selected of 1 active").assertExists()
        click("Select all eligible for Pause")
        rule.onNodeWithText("1 selected of 1 active").assertExists()
        click("All selected · Return to queue")
        rule.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("Review Make room and start"))
        rule.onNodeWithText("Review Make room and start").assertIsNotEnabled()
        click("Clear selection")
        click("Remove and delete data")
        click("Leave Active unchanged")
        rule.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("Select all eligible for Pause"))
        rule.onNodeWithText("Select all eligible for Pause").assertIsNotEnabled()
        rule.onNodeWithText("0 selected of 1 active").assertExists()
        rule.onNodeWithText("Suggest pauses · add 1").assertDoesNotExist()
        click("Allow changes to Active")
        click("Suggest pauses · add 1")
        click("Leave Active unchanged")
        click("Clear exclusions")
        click("Remove and delete data")
        click("Review Make room and start")
        click("Review permanent deletion")
        if (identity != null) rule.onNode(hasScrollToIndexAction()).performScrollToNode(
            hasText("Delete files for v1 · ${identity.v1}\nv2 · ${identity.v2}"))
        for (label in listOf("Folder · /fixture", "Files · 1 · 100 bytes at review", "/fixture/test.bin", "100 bytes"))
            rule.onNode(hasScrollToIndexAction()).performScrollToNode(hasText(label))
        assertTrue(responses.isEmpty())
        click("Cancel without changes")
        assertEquals(listOf<LocalCapacityStartReview.Approval?>(null), responses)
    }

    @Test fun hybridRemovalPreviewsBothHashesAndNeverAuthorizesFileDeletion() {
        val identity = TorrentIdentity("a".repeat(40), "c".repeat(64))
        val row = LocalTransferStatus(requireNotNull(identity.v1), "Active", LocalTransferState.DOWNLOADING, false,
            0, 100, 0, 0, 0, 0, "/fixture", null, nativeReviewToken = "active", verifiedV2Identity = identity)
        val target = row.copy(name = "Target", infoHash = "b".repeat(40), stopped = true,
            nativeReviewToken = "target", verifiedV2Identity = null)
        val plan = LocalStartCapacity(target, listOf(row, target),
            LocalQueueActivity(1, 2, -1, 1, false, false, emptyList()), setOf(target.infoHash))
        val request = LocalCapacityStartReview.Request(plan, emptyMap())
        val responses = mutableListOf<LocalCapacityStartReview.Approval?>()
        rule.setContent { ChunksTheme { LocalCapacityPrompt(request) { responses += it } } }
        fun reveal(label: String) {
            rule.onNode(hasScrollToIndexAction()).performScrollToNode(hasText(label))
        }
        fun click(label: String) {
            reveal(label)
            rule.onNodeWithText(label).assertHeightIsAtLeast(48.dp).performClick()
        }
        reveal("Remove and delete data")
        rule.onNodeWithText("Remove and delete data").assertIsNotEnabled()
        click("Remove and keep data")
        click("Review Make room and start")
        reveal("This device · v1 · ${identity.v1}\nv2 · ${identity.v2}")
        assertTrue(responses.isEmpty())
        click("Apply changes and start")
        val approval = requireNotNull(responses.single())
        assertEquals(mapOf(row.infoHash to LocalStartCapacity.Action.REMOVE), approval.choices)
        assertTrue(approval.deletionConsent.isEmpty())
        assertFalse(approval.overrideLimit)
    }

    @Test fun waitingIsAnIndependentConsentWithNoDisplacementOrOverride() {
        val row = LocalTransferStatus("a".repeat(40), "Active", LocalTransferState.DOWNLOADING, false,
            0, 100, 0, 0, 0, 0, "/fixture", null, nativeReviewToken = "active", automaticallyManaged = true)
        val target = row.copy(name = "Target", infoHash = "b".repeat(40), stopped = true, automaticallyManaged = false, nativeReviewToken = "target")
        val jobs = listOf(
            LocalQueueActivity.Job(row.state, false, true, false, "active", row.name, row.infoHash, position = 0),
            LocalQueueActivity.Job(target.state, true, false, false, "target", position = 1))
        val limits = LocalQueueActivity(1, 2, -1, 1, false, false, jobs)
        fun plan(snapshot: LocalQueueActivity) = LocalStartCapacity(target, listOf(row, target), snapshot, setOf(target.infoHash))
        assertFalse(plan(limits.copy(ignoreSlow = true)).canQueueNext())
        assertFalse(plan(limits.copy(jobs = listOf(jobs.first(), jobs.last().copy(position = 0)))).canQueueNext())
        val waiting = row.copy(name = "Earlier", infoHash = "c".repeat(40), waitingForSlot = true,
            nativeReviewToken = "earlier")
        fun behind(position: Int): LocalStartCapacity {
            val earlier = jobs.first().copy(registration = "earlier", hash = waiting.infoHash, paused = true,
                position = position)
            return LocalStartCapacity(target, listOf(target, waiting, row),
                limits.copy(jobs = listOf(jobs.first(), jobs.last().copy(position = 2), earlier)), setOf(target.infoHash))
        }
        assertTrue(behind(1).canQueueNext())
        assertFalse(behind(0).canQueueNext())
        assertFalse(behind(2).canQueueNext())
        assertFalse(behind(3).canQueueNext())
        val request = LocalCapacityStartReview.Request(plan(limits), emptyMap())
        val responses = mutableListOf<LocalCapacityStartReview.Approval?>()
        rule.setContent { ChunksTheme { LocalCapacityPrompt(request) { responses += it } } }
        fun click(text: String) {
            rule.onNode(hasScrollToIndexAction()).performScrollToNode(hasText(text))
            rule.onNodeWithText(text).assertHeightIsAtLeast(48.dp).performClick()
        }
        click("Queue next")
        click("Edit choices")
        click("Queue next")
        assertTrue(responses.isEmpty())
        click("Confirm Queue next")
        val choice = requireNotNull(responses.single())
        assertTrue(choice.queueNext && !choice.overrideLimit && choice.choices.isEmpty() && choice.deletionConsent.isEmpty())
    }
}
