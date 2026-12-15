package io.github.gamesbyian.chunks

import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNode
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.core.content.ContextCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.gamesbyian.chunks.engine.LocalTransferState
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import java.net.InetAddress
import java.net.URI
import java.security.MessageDigest
import java.time.Instant
import java.util.concurrent.LinkedBlockingQueue
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LocalCompletionHandoffInstrumentedTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    @Test fun foregroundApprovalSendsOnlyReviewedSummaryToSeparateTestUid() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val reader = instrumentation.context
        val component = ComponentName(reader.packageName,
            "io.github.gamesbyian.chunks.external.CompletionSummaryReceiverActivity")
        val replies = LinkedBlockingQueue<Intent>()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) { replies.add(intent) }
        }
        val notices = LocalCompletionNotices
        val row = LocalTransferStatus(
            infoHash = "b".repeat(40), name = "private fixture", state = LocalTransferState.DOWNLOADING,
            stopped = false, progressPpm = 250_000, wantedBytes = 32, doneBytes = 8,
            payloadDownloadedBytes = 8, payloadUploadedBytes = 0, peers = 1, savePath = "/private-fixture",
            error = null, nativeReviewToken = "handoff-token"
        )
        val done = row.copy(state = LocalTransferState.SEEDING, progressPpm = 1_000_000, doneBytes = 32)
        val watch = LocalCompletionWatches.Rule("Private name", offerHandoff = true)
        fun click(text: String) {
            rule.waitUntil(15_000) { rule.onAllNodesWithText(text).fetchSemanticsNodes().size == 1 }
            rule.onNodeWithText(text).performScrollTo().performClick()
        }
        ContextCompat.registerReceiver(context, receiver, IntentFilter(context.packageName + ".completionProof"),
            ContextCompat.RECEIVER_EXPORTED)
        try {
            assertTrue(notices.clearHistory(context))
            assertTrue(notices.watches.watch(row, listOf(1), watch))
            notices.watches.observe(listOf(done), { LocalCompletionObservation(done, listOf(1), true) }) { true }
            notices.publishHistory(context)
            val receipt = notices.readHistory(context)!!.single()
            val expected = "Selected files verified complete on this device. Notice time: ${Instant.ofEpochMilli(receipt.recordedAt)}"
            rule.setContent {
                Column(Modifier.verticalScroll(rememberScrollState())) { LocalCompletionAutomationOptions(null) }
            }
            click("Review app handoff")
            click(component.flattenToShortString())
            rule.onNodeWithText(expected).assertExists()
            assertTrue(replies.isEmpty())
            rule.onNodeWithText("Send once").performClick()
            // Compose v2 queues the continuation after each IO check. A blocking poll
            // starves that dispatcher between durable reservation and Activity launch.
            rule.waitUntil(20_000) { replies.isNotEmpty() }
            val result = replies.remove()
            assertEquals(reader.applicationInfo.uid, result.getIntExtra("uid", -1))
            assertNotEquals(android.os.Process.myUid(), result.getIntExtra("uid", -1))
            assertArrayEquals(MessageDigest.getInstance("SHA-256").digest(expected.toByteArray()),
                result.getByteArrayExtra("digest"))
            rule.waitUntil(10_000) {
                notices.readHistory(context)?.singleOrNull()?.outcome == LocalCompletionWatches.Outcome.HANDOFF_SUBMITTED
            }
            rule.onNodeWithText("Review app handoff").assertDoesNotExist()
            assertTrue(replies.isEmpty())
        } finally {
            context.unregisterReceiver(receiver)
            notices.watches.cancel(LocalCompletionWatches.key(row))
            notices.clearHistory(context)
        }
    }

    @Test fun foregroundWebhookReviewReservesAndConsumesOneExactEvent() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val notices = LocalCompletionNotices
        val row = LocalTransferStatus(
            infoHash = "d".repeat(40), name = "private webhook fixture", state = LocalTransferState.DOWNLOADING,
            stopped = false, progressPpm = 250_000, wantedBytes = 32, doneBytes = 8,
            payloadDownloadedBytes = 8, payloadUploadedBytes = 0, peers = 1, savePath = "/private-fixture",
            error = null, nativeReviewToken = "webhook-fixture-token"
        )
        val done = row.copy(state = LocalTransferState.SEEDING, progressPpm = 1_000_000, doneBytes = 32)
        val watch = LocalCompletionWatches.Rule("Private rule name", offerHandoff = true)
        val answers = listOf(InetAddress.getByAddress(byteArrayOf(198.toByte(), 51, 100, 77)))
        val bodies = LinkedBlockingQueue<String>()
        lateinit var receipt: LocalCompletionHistoryStore.Receipt
        val transport = object : TorrentLinkTransport {
            override fun get(uri: URI, addresses: List<InetAddress>, timeoutMs: Int): TorrentLinkHop = error("No GET")
            override fun postJsonSigned(uri: URI, addresses: List<InetAddress>, timeoutMs: Int,
                headers: Map<String, String>, body: ByteArray, current: () -> Boolean): TorrentLinkHop {
                assertTrue(current())
                assertEquals(URI("https://webhook-fixture.invalid/complete"), uri)
                assertEquals(answers, addresses)
                assertEquals(LocalCompletionWatches.Outcome.WEBHOOK_UNCERTAIN,
                    notices.readHistory(context)?.singleOrNull()?.outcome)
                bodies.add(String(body, Charsets.UTF_8))
                return object : TorrentLinkHop {
                    override val status = 202
                    override val contentLength = 0L
                    override fun header(name: String): String? = error("No response headers")
                    override fun body(): java.io.InputStream = error("No response body")
                    override fun close() = Unit
                }
            }
        }
        fun click(label: String) {
            rule.waitUntil(15_000) { rule.onAllNodesWithText(label).fetchSemanticsNodes().size == 1 }
            rule.onNodeWithText(label).performScrollTo().performClick()
        }
        val oldFixture = DebugTorrentLinkTransportOverride.fixture
        try {
            assertTrue(notices.clearHistory(context))
            assertTrue(notices.watches.watch(row, listOf(0), watch))
            notices.watches.observe(listOf(done), { LocalCompletionObservation(done, listOf(0), true) }) { true }
            notices.publishHistory(context)
            receipt = requireNotNull(notices.readHistory(context)).single()
            DebugTorrentLinkTransportOverride.fixture = DebugTorrentLinkTransportOverride.Fixture(transport) { host ->
                check(host == "webhook-fixture.invalid")
                answers
            }
            rule.setContent {
                Column(Modifier.verticalScroll(rememberScrollState())) { LocalCompletionAutomationOptions(null) }
            }
            click("Review webhook")
            rule.onNode(hasText("Destination name") and hasSetTextAction())
                .performScrollTo().performTextReplacement("Fixture receiver")
            rule.onNode(hasText("Public HTTPS endpoint") and hasSetTextAction())
                .performScrollTo().performTextReplacement("https://webhook-fixture.invalid/complete")
            click("Check destination")
            rule.onNodeWithText(CompletionWebhook.preview(receipt)).assertExists()
            assertTrue(bodies.isEmpty())
            click("Send webhook once")
            rule.waitUntil(20_000) { bodies.isNotEmpty() }
            assertEquals(CompletionWebhook.preview(receipt), bodies.remove())
            rule.waitUntil(10_000) {
                notices.readHistory(context)?.singleOrNull()?.outcome == LocalCompletionWatches.Outcome.WEBHOOK_ACKNOWLEDGED
            }
            rule.onNodeWithText("Review webhook").assertDoesNotExist()
            rule.onNodeWithText("Review app handoff").assertDoesNotExist()
            assertTrue(bodies.isEmpty())
        } finally {
            DebugTorrentLinkTransportOverride.fixture = oldFixture
            notices.watches.cancel(LocalCompletionWatches.key(row))
            notices.clearHistory(context)
        }
    }

}
