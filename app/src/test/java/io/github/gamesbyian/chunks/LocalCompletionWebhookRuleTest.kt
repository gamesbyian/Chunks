package io.github.gamesbyian.chunks

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.LocalCompletionWatches.Outcome
import io.github.gamesbyian.chunks.engine.LocalTransferState
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import java.io.IOException
import java.net.InetAddress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class LocalCompletionWebhookRuleTest {
    private val address = InetAddress.getByAddress("receiver.example", byteArrayOf(93, 184.toByte(), 216.toByte(), 34))
    private val selected = listOf(0)
    private fun row(token: String) = LocalTransferStatus(
        infoHash = "c".repeat(40), name = "Synthetic private name", state = LocalTransferState.DOWNLOADING,
        stopped = false, progressPpm = 100_000, wantedBytes = 100, doneBytes = 10,
        payloadDownloadedBytes = 10, payloadUploadedBytes = 0, peers = 1, savePath = "/fixture",
        error = null, nativeReviewToken = token
    )
    private fun LocalTransferStatus.done() = copy(state = LocalTransferState.SEEDING, doneBytes = 100, progressPpm = 1_000_000)

    private class Receiver(val context: Context, val lose: Boolean = false) : TorrentLinkTransport {
        val bodies = mutableListOf<String>()
        override fun get(uri: java.net.URI, addresses: List<InetAddress>, timeoutMs: Int): TorrentLinkHop = error("No GET")
        override fun postJsonSigned(uri: java.net.URI, addresses: List<InetAddress>, timeoutMs: Int,
            headers: Map<String, String>, body: ByteArray, current: () -> Boolean): TorrentLinkHop {
            check(current())
            // The receipt is durable and uncertain before the only request.
            val receipt = LocalCompletionHistoryStore(context).read().first()
            val payload = String(body, Charsets.UTF_8)
            assertEquals(Outcome.WEBHOOK_UNCERTAIN, receipt.outcome)
            assertEquals(CompletionWebhook.preview(receipt), payload)
            assertEquals(CompletionWebhook.receiptId(receipt), headers.getValue("Idempotency-Key"))
            assertEquals(org.json.JSONObject(payload).getString("id"), headers.getValue("Idempotency-Key"))
            assertFalse(payload.contains("Synthetic") || headers.values.any { it.contains("rule-key") })
            assertTrue(headers.getValue("X-Chunks-Signature").matches(Regex("sha256=[0-9a-f]{64}")))
            bodies += payload
            if (lose) throw IOException("Reply lost")
            return object : TorrentLinkHop {
                override val status = 204
                override val contentLength = 0L
                override fun header(name: String): String? = error("No header reads")
                override fun body(): java.io.InputStream = error("No body reads")
                override fun close() = Unit
            }
        }
    }

    private fun context(): Context = ApplicationProvider.getApplicationContext<Context>().also {
        it.getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(LocalEngineService.CHANNEL_ID, "Local transfers", NotificationManager.IMPORTANCE_LOW))
    }

    private fun action(receiver: Receiver, omitTime: Boolean = false): LocalCompletionWatches.WebhookAction {
        val webhook = CompletionWebhook({ listOf(address) }, receiver)
        val review = requireNotNull(webhook.review("Receiver", "https://receiver.example/hook", omitTime))
        return LocalCompletionWatches.WebhookAction(review, "rule-key", TransferPrivacyPolicyStore.revision, webhook)
    }

    private fun settle(key: LocalCompletionWatches.Key): Outcome? {
        repeat(200) {
            val outcome = LocalCompletionNotices.watches.outcomes.value[key]
            if (outcome != Outcome.WEBHOOK_UNCERTAIN) return outcome
            Thread.sleep(10)
        }
        return LocalCompletionNotices.watches.outcomes.value[key]
    }

    @Test fun webhookIsExclusiveWithOtherActionsAndCanBeWithdrawnBeforeCompletion() {
        val receiver = Receiver(context())
        val watches = LocalCompletionWatches()
        val start = row("exclusive")
        val webhook = action(receiver)
        assertFalse(watches.watch(start, selected, LocalCompletionWatches.Rule("Both", offerHandoff = true), webhook = webhook))
        assertFalse(watches.watch(start, selected, LocalCompletionWatches.Rule("Error", onError = true), webhook = webhook))
        assertFalse(watches.watch(start, selected, collection = LocalCompletionWatches.CollectionAction("Linux", 0), webhook = webhook))
        assertTrue(watches.watch(start, selected, webhook = webhook))
        val review = requireNotNull(watches.reviewRule(watches.centre.value.single().id))
        assertTrue(watches.copyTargets(review).isEmpty())
        assertFalse(watches.revise(review, review.rule.copy(requireCharging = true)))
        assertTrue(watches.withdrawCollection(review))
        val queued = mutableListOf<LocalCompletionWatches.WebhookDelivery>()
        watches.observe(listOf(start.done()), { LocalCompletionObservation(start.done(), selected, true) },
            queueWebhook = { queued += it }) { true }
        assertTrue(queued.isEmpty())
        assertEquals(Outcome.DELIVERED, watches.outcomes.value[LocalCompletionWatches.key(start)])
    }

    @Test fun approvedTimeOmissionMatchesReservedSignedBodyAndSurvivesLostResponse() {
        val context = context()
        val receiver = Receiver(context, lose = true)
        val start = row("time-omitted")
        assertTrue(LocalCompletionNotices.watches.watch(start, selected, webhook = action(receiver, true)))
        repeat(2) {
            LocalCompletionNotices.observe(context, listOf(start.done())) { LocalCompletionObservation(start.done(), selected, true) }
        }
        assertEquals(Outcome.WEBHOOK_UNCERTAIN, settle(LocalCompletionWatches.key(start)))
        val saved = LocalCompletionHistoryStore(context).read().first()
        assertTrue(saved.omitTime)
        assertEquals(CompletionWebhook.preview(saved), receiver.bodies.single())
        assertFalse(receiver.bodies.single().contains("\"time\""))
    }

    @Test fun acknowledgedOmissionSurvivesHistoryRefresh() = acknowledged(true)
    @Test fun verifiedCompletionSendsOneSignedPostAfterTheDurableReceiptAndNeverReplays() = acknowledged(false)

    private fun acknowledged(omitTime: Boolean) {
        val context = context()
        val receiver = Receiver(context)
        val start = row("acknowledged")
        assertTrue(LocalCompletionNotices.watches.watch(start, selected, webhook = action(receiver, omitTime)))
        var reads = 0
        repeat(2) {
            LocalCompletionNotices.observe(context, listOf(start.done())) { reads++; LocalCompletionObservation(start.done(), selected, true) }
        }
        val key = LocalCompletionWatches.key(start)
        assertEquals(Outcome.WEBHOOK_ACKNOWLEDGED, settle(key))
        assertEquals(2, reads)
        assertEquals(1, receiver.bodies.size)
        val receipt = LocalCompletionHistoryStore(context).read().first()
        assertEquals(Outcome.WEBHOOK_ACKNOWLEDGED, receipt.outcome)
        assertEquals(omitTime, receipt.omitTime)
        assertEquals(!omitTime, receiver.bodies.single().contains("\"time\""))
        assertEquals(CompletionWebhook.preview(receipt), receiver.bodies.single())
        LocalCompletionNotices.observe(context, listOf(start.done())) { error("No replay") }
        assertEquals(1, receiver.bodies.size)
    }

    @Test fun changedFreshReadBlocksAndALostReplyStaysUncertainWithoutRetry() {
        val context = context()
        val blocked = Receiver(context)
        val changed = row("changed")
        assertTrue(LocalCompletionNotices.watches.watch(changed, selected, webhook = action(blocked)))
        var reads = 0
        LocalCompletionNotices.observe(context, listOf(changed.done())) {
            reads++
            LocalCompletionObservation(changed.done(), if (reads == 1) selected else listOf(1), true)
        }
        assertEquals(Outcome.WEBHOOK_BLOCKED, settle(LocalCompletionWatches.key(changed)))
        assertTrue(blocked.bodies.isEmpty())

        val lost = Receiver(context, lose = true)
        val start = row("lost")
        assertTrue(LocalCompletionNotices.watches.watch(start, selected, webhook = action(lost)))
        LocalCompletionNotices.observe(context, listOf(start.done())) { LocalCompletionObservation(start.done(), selected, true) }
        repeat(100) { if (lost.bodies.isEmpty()) Thread.sleep(10) }
        Thread.sleep(100)
        LocalCompletionNotices.observe(context, listOf(start.done())) { error("No replay") }
        assertEquals(1, lost.bodies.size)
        assertEquals(Outcome.WEBHOOK_UNCERTAIN, LocalCompletionNotices.watches.outcomes.value[LocalCompletionWatches.key(start)])
        assertTrue(LocalCompletionHistoryStore(context).read().any { it.outcome == Outcome.WEBHOOK_UNCERTAIN })
    }
}
