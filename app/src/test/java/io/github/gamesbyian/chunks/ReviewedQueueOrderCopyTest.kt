package io.github.gamesbyian.chunks

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.rpc.ClientOperationOutcome
import io.github.gamesbyian.chunks.rpc.QueueOrderMove
import io.github.gamesbyian.chunks.rpc.ReviewedQueueClient
import io.github.gamesbyian.chunks.rpc.ReviewedQueueRoster
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ReviewedQueueOrderCopyTest {
    @get:Rule val rule = createComposeRule()

    @Test fun blockedOrderShowsNativePositionsAndRefreshesWithoutDispatch() {
        val selected = "b".repeat(40)
        val sibling = "a".repeat(40)
        var reads = 0
        val client = object : ReviewedQueueClient {
            override suspend fun queueRoster(): ReviewedQueueRoster {
                val state = if (reads++ == 0) 4 else 0
                return ReviewedQueueRoster.transmission(this, JSONArray("""
                    [
                        {"hashString":"$selected","id":2,"status":0,"queuePosition":1,"downloadDir":"/private/selected"},
                        {"hashString":"$sibling","id":1,"status":$state,"queuePosition":0,"downloadDir":"/private/other"}
                    ]
                """.trimIndent()))
            }
            override suspend fun moveInStoppedQueue(hash: String, reviewed: ReviewedQueueRoster,
                direction: QueueOrderMove): ClientOperationOutcome = error("Unexpected write")
        }
        rule.setContent {
            ChunksTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    ReviewedQueueOrderActions(client, selected, "generation", true, { true }) { _, _ ->
                        error("Unexpected confirmation")
                    }
                }
            }
        }
        rule.onNodeWithText("Review queue order").performClick()
        rule.onNodeWithText("Positions without a confirmed stop (1)\n1\n", substring = true).assertExists()
        rule.onNodeWithText(sibling, substring = true).assertDoesNotExist()
        rule.onNodeWithText("/private", substring = true).assertDoesNotExist()
        rule.onNodeWithText("Move to front…").assertDoesNotExist()
        rule.onNodeWithText("Review queue order").performClick()
        rule.onNodeWithText("Move to front…").assertExists()
        assertEquals(2, reads)
    }

    @Test fun reviewedPositionAndProposalCopyExactlyWithoutLeakingRosterOrDispatchingAMove() {
        val first = "a".repeat(40)
        val selected = "b".repeat(40)
        val roster = ReviewedQueueRoster.transmission(Any(), JSONArray("""
            [
                {"hashString":"$first","id":1,"status":0,"queuePosition":0,"downloadDir":"/private/bystander"},
                {"hashString":"$selected","id":2,"status":0,"queuePosition":1,"downloadDir":"/private/selected"}
            ]
        """.trimIndent()))
        val client = object : ReviewedQueueClient {
            override suspend fun queueRoster() = roster
            override suspend fun moveInStoppedQueue(hash: String, reviewed: ReviewedQueueRoster,
                                                     direction: QueueOrderMove): ClientOperationOutcome =
                error("Copy must never dispatch the queue command")
        }
        val active = AtomicBoolean(true)
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        rule.setContent {
            ChunksTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    ReviewedQueueOrderActions(client, selected, "exact auth generation", true, active::get) { _, _ ->
                        error("Copy must never confirm a queue move")
                    }
                }
            }
        }
        rule.onNodeWithText("Review queue order").performClick()
        val copy = "Copy reviewed queue order"
        rule.waitUntil(10_000) { rule.onAllNodesWithText(copy).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText("Move to front…").performScrollTo().performClick()
        rule.onNodeWithText(copy).performScrollTo().performClick()
        rule.runOnIdle {
            val text = clipboard.primaryClip?.getItemAt(0)?.text?.toString()
            assertEquals("Full client queue · position 2 of 2. All transfers are stopped.\n" +
                "Move this transfer from position 2 to 1. Other transfers keep their relative order.", text)
            assertTrue(clipboard.primaryClipDescription?.extras?.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE) == true)
            clipboard.setPrimaryClip(ClipData.newPlainText("Witness", "retained fixture"))
            active.set(false)
        }
        rule.onNodeWithText(copy).performScrollTo().performClick()
        rule.runOnIdle {
            assertEquals("retained fixture", clipboard.primaryClip?.getItemAt(0)?.text?.toString())
        }
    }
}
