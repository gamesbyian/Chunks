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
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.hasSetTextAction
import io.github.gamesbyian.chunks.rpc.QueuePositionTarget
import io.github.gamesbyian.chunks.rpc.RemoteCredentials
import io.github.gamesbyian.chunks.rpc.TransmissionClient
import io.github.gamesbyian.chunks.rpc.TransmissionReadOnlyRpc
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

    @Test fun transmissionNumberedMoveNeedsASeparateConfirmation() {
        val rows = (0..4).joinToString { i ->
            """{"hashString":"${i.toString().repeat(40)}","queuePosition":$i,"id":${i+1},"status":0,"downloadDir":"/fixture"}"""
        }
        val client = TransmissionClient(RemoteCredentials("https://example.invalid/transmission/rpc", "", ""),
            TransmissionReadOnlyRpc.Wire {
                TransmissionReadOnlyRpc.Response(200, emptyMap(), """{"result":"success","arguments":{"torrents":[$rows]}}""")
            })
        var applied: Int? = null
        rule.setContent {
            ChunksTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    ReviewedQueueOrderActions(client, "4".repeat(40), "fixture", true, { true }) { _, target ->
                        applied = (target as QueuePositionTarget).position
                    }
                }
            }
        }
        rule.onNodeWithText("Review queue order").performClick()
        val review = "Review numbered position"
        rule.waitUntil(10_000) { rule.onAllNodesWithText(review).fetchSemanticsNodes().isNotEmpty() }
        rule.onNode(hasSetTextAction()).performTextInput("2")
        rule.onNodeWithText(review).performScrollTo().performClick()
        rule.onNodeWithText("from position 5 to 2", substring = true).assertExists()
        assertEquals(null, applied)
        rule.onNodeWithText("Confirm queue move").performScrollTo().performClick()
        rule.runOnIdle { assertEquals(2, applied) }
    }

    @Test fun draggingTheReviewedTransferOnlyProposesTheMove() {
        val rows = (0..4).joinToString { i ->
            """{"hashString":"${i.toString().repeat(40)}","queuePosition":$i,"id":${i+1},"status":0,"downloadDir":"/fixture"}"""
        }
        val client = TransmissionClient(RemoteCredentials("https://example.invalid/transmission/rpc", "", ""),
            TransmissionReadOnlyRpc.Wire {
                TransmissionReadOnlyRpc.Response(200, emptyMap(), """{"result":"success","arguments":{"torrents":[$rows]}}""")
            })
        var applied: Int? = null
        rule.setContent {
            ChunksTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    ReviewedQueueOrderActions(client, "4".repeat(40), "fixture", true, { true }) { _, target ->
                        applied = (target as QueuePositionTarget).position
                    }
                }
            }
        }
        rule.onNodeWithText("Review queue order").performClick()
        rule.waitUntil(10_000) { rule.onAllNodesWithText("Review numbered position").fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithTag("reviewed-queue-drag").performScrollTo().performTouchInput { swipeUp() }
        rule.onNodeWithText("Confirm queue move").assertExists()
        assertEquals(null, applied)
        rule.onNodeWithText("Confirm queue move").performScrollTo().performClick()
        rule.runOnIdle { assertTrue(requireNotNull(applied) in 1..4) }
    }

    @Test fun runningOrderSaysWhatAMoveCanSetOffAndRefreshesWithoutDispatch() {
        val selected = "b".repeat(40)
        val sibling = "a".repeat(40)
        var reads = 0
        val client = object : ReviewedQueueClient {
            override fun ordersQueue(version: String?) = true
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
        rule.onNodeWithText("Full client queue · position 2 of 2. 1 not stopped. A move can let this client start or pause " +
            "other transfers under its own limits.").assertExists()
        rule.onNodeWithText(sibling, substring = true).assertDoesNotExist()
        rule.onNodeWithText("/private", substring = true).assertDoesNotExist()
        rule.onNodeWithText("Move to front…").assertExists()
        rule.onNodeWithText("Review queue order").performClick()
        rule.onNodeWithText("Full client queue · position 2 of 2. All transfers are stopped.").assertExists()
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
            override fun ordersQueue(version: String?) = true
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
