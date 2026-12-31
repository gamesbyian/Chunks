package io.github.gamesbyian.chunks

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.Signature
import android.content.pm.SigningInfo
import org.robolectric.Shadows.shadowOf
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.LocalCompletionWatches.Outcome
import io.github.gamesbyian.chunks.engine.LocalTransferState
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.privacy.TransferLockMode
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LocalCompletionHandoffTest {
    private val context get() = ApplicationProvider.getApplicationContext<Context>()
    private val notices = LocalCompletionNotices
    private val target = CompletionRecipient(ComponentName("example.app", "example.app.Editor"), 123, 456, 2, setOf("key"))

    private fun finish(optIn: Boolean = true, posted: Boolean = true): LocalCompletionHistoryStore.Receipt {
        assertTrue(notices.clearHistory(context))
        val row = LocalTransferStatus(
            infoHash = "b".repeat(40), name = "private fixture", state = LocalTransferState.DOWNLOADING,
            stopped = false, progressPpm = 250_000, wantedBytes = 32, doneBytes = 8,
            payloadDownloadedBytes = 8, payloadUploadedBytes = 0, peers = 1, savePath = "/private-fixture",
            error = null, nativeReviewToken = "private-token"
        )
        val files = listOf(1)
        assertTrue(notices.watches.watch(row, files, LocalCompletionWatches.Rule("Private name", offerHandoff = optIn)))
        val ready = row.copy(state = LocalTransferState.SEEDING, progressPpm = 1_000_000, doneBytes = 32)
        notices.watches.observe(listOf(ready), { LocalCompletionObservation(ready, files, true) }) { posted }
        notices.publishHistory(context)
        return LocalCompletionHistoryStore(context).read().single()
    }

    @Test fun discoveryRejectsPrivateUnsignedPermissionGatedAndWrongTypeActivities() {
        installCompletionRecipient(context, "private", exported = false)
        installCompletionRecipient(context, "unsigned", signed = false)
        installCompletionRecipient(context, "protected", permission = "some.permission")
        installCompletionRecipient(context, "media", type = "image/png")
        val valid = installCompletionRecipient(context, "valid")
        val alsoValid = installCompletionRecipient(context, "other")
        val reviewed = completionRecipients(context)
        assertEquals(setOf(valid, alsoValid), reviewed.map { it.component }.toSet())
        assertEquals(reviewed.filter { it.component == valid }, completionRecipients(context, valid))
        assertTrue(completionRecipients(context, ComponentName(valid.packageName, "MissingActivity")).isEmpty())
        installCompletionRecipient(context, "valid", signed = false)
        assertTrue(completionRecipients(context, valid).isEmpty())
    }

    @Test fun exactExplicitRedactedTextAfterReservationOnlyOnce() = runBlocking {
        val receipt = finish()
        val intents = mutableListOf<Intent>()
        repeat(2) {
            submitCompletionHandoff(context, receipt, target, { true }, { listOf(target) }) {
                assertEquals(Outcome.HANDOFF_UNCERTAIN, LocalCompletionHistoryStore(context).read().single().outcome)
                intents.add(it)
            }
        }
        val intent = intents.single()
        assertEquals(target.component, intent.component)
        assertEquals(Intent.ACTION_SEND, intent.action)
        assertEquals("text/plain", intent.type)
        assertEquals(setOf(Intent.EXTRA_TEXT), intent.extras!!.keySet())
        assertEquals("Selected files verified complete on this device. Notice time: ${java.time.Instant.ofEpochMilli(receipt.recordedAt)}",
            intent.getStringExtra(Intent.EXTRA_TEXT))
        assertNull(intent.data)
        assertNull(intent.clipData)
        assertEquals(0, intent.flags)
        notices.publishHistory(context)
        assertEquals(Outcome.HANDOFF_SUBMITTED, LocalCompletionHistoryStore(context).read().single().outcome)
        assertFalse(notices.pendingHandoff(receipt))
    }

    @Test fun aWebhookConsumesTheExternalOfferAndKeepsOnlyARedactedReceipt() = exerciseWebhook(false)

    @Test fun omittingUtcTimeIsBoundToThePostedAndReconciledBody() = exerciseWebhook(true)

    @Test fun webhookCancellationSettlesTheEvidenceReachedByTheIoWorker() = runBlocking {
        for (cancelInLookup in listOf(true, false)) {
            val receipt = finish()
            var posts = 0
            val attempt = launch {
                val owner = checkNotNull(currentCoroutineContext()[Job])
                val address = java.net.InetAddress.getByAddress(byteArrayOf(8, 8, 4, 4))
                var reviewed = false
                val transport = object : TorrentLinkTransport {
                    override fun get(uri: java.net.URI, addresses: List<java.net.InetAddress>, timeoutMs: Int): TorrentLinkHop =
                        error("No GET")
                    override fun postJsonSigned(uri: java.net.URI, addresses: List<java.net.InetAddress>, timeoutMs: Int,
                        headers: Map<String, String>, body: ByteArray, current: () -> Boolean): TorrentLinkHop {
                        posts++
                        return object : TorrentLinkHop {
                            override val status = 202
                            override val contentLength = 0L
                            override fun header(name: String): String? = null
                            override fun body(): java.io.InputStream = error("No response body")
                            override fun close() { owner.cancel() }
                        }
                    }
                }
                val webhook = CompletionWebhook({
                    if (reviewed && cancelInLookup) owner.cancel()
                    listOf(address)
                }, transport)
                val review = requireNotNull(webhook.review("Receiver", "https://receiver.example/approved"))
                reviewed = true
                submitCompletionWebhook(context, receipt, review, "review-key", webhook) { true }
            }
            attempt.join()
            assertTrue(attempt.isCancelled)
            assertEquals(if (cancelInLookup) 0 else 1, posts)
            assertEquals(if (cancelInLookup) Outcome.WEBHOOK_BLOCKED else Outcome.WEBHOOK_ACKNOWLEDGED,
                LocalCompletionHistoryStore(context).read().single().outcome)
        }
    }

    private fun exerciseWebhook(omitTime: Boolean) = runBlocking {
        val receipt = finish()
        assertNull(CompletionWebhook.receiptId(receipt))
        assertTrue(CompletionHistoryFilter.OFFERS.accepts(receipt))
        var sentId = ""
        var posted = ""
        val address = java.net.InetAddress.getByAddress(byteArrayOf(8, 8, 4, 4))
        var writes = 0
        val transport = object : TorrentLinkTransport {
            override fun get(uri: java.net.URI, addresses: List<java.net.InetAddress>, timeoutMs: Int): TorrentLinkHop =
                error("No GET")

            override fun postJsonSigned(uri: java.net.URI, addresses: List<java.net.InetAddress>, timeoutMs: Int,
                headers: Map<String, String>, body: ByteArray, current: () -> Boolean): TorrentLinkHop {
                check(current())
                assertEquals(Outcome.WEBHOOK_UNCERTAIN, LocalCompletionHistoryStore(context).read().single().outcome)
                assertEquals(listOf(address), addresses)
                assertEquals("receiver.example", uri.host)
                sentId = headers.getValue("Idempotency-Key")
                posted = String(body, Charsets.UTF_8)
                assertEquals(CompletionWebhook.preview(receipt, omitTime), posted)
                assertEquals(!omitTime, posted.contains("\"time\""))
                assertEquals(omitTime, LocalCompletionHistoryStore(context).read().single().omitTime)
                assertEquals(setOf("Accept", "Idempotency-Key", "X-Chunks-Signature"), headers.keys)
                assertTrue(headers.getValue("X-Chunks-Signature").matches(Regex("sha256=[0-9a-f]{64}")))
                assertFalse(headers.values.any { it.contains("review-key") || it.contains(receipt.key) })
                writes++
                return object : TorrentLinkHop {
                    override val status = 202
                    override val contentLength = 99L
                    override fun header(name: String): String? = error("No header reads")
                    override fun body(): java.io.InputStream = error("No response body reads")
                    override fun close() = Unit
                }
            }
        }
        val webhook = CompletionWebhook({ listOf(address) }, transport)
        val review = requireNotNull(webhook.review("Receiver", "https://receiver.example/approved", omitTime))
        repeat(2) { submitCompletionWebhook(context, receipt, review, "review-key", webhook) { true } }
        submitCompletionHandoff(context, receipt, target, { true }, { error("Already consumed") }) { error("No send") }
        assertEquals(1, writes)
        assertEquals(Outcome.WEBHOOK_ACKNOWLEDGED, LocalCompletionHistoryStore(context).read().single().outcome)
        val confirmed = LocalCompletionHistoryStore(context).read().single()
        assertEquals(sentId, CompletionWebhook.receiptId(confirmed))
        assertTrue(CompletionHistoryFilter.WEBHOOKS.accepts(confirmed))
        assertFalse(CompletionHistoryFilter.UNCERTAIN.accepts(confirmed))
        assertFalse(CompletionHistoryFilter.OFFERS.accepts(confirmed))
        val uncertain = confirmed.copy(outcome = Outcome.WEBHOOK_UNCERTAIN)
        assertTrue(CompletionHistoryFilter.UNCERTAIN.accepts(uncertain))
        assertEquals(sentId, CompletionWebhook.receiptId(uncertain))
        val unresolved = setOf(Outcome.HANDOFF_SUBMITTED, Outcome.HANDOFF_UNCERTAIN,
            Outcome.COLLECTION_UNCONFIRMED, Outcome.WEBHOOK_UNACKNOWLEDGED, Outcome.WEBHOOK_UNCERTAIN)
        for (result in Outcome.entries.filterNot { it == Outcome.WATCHING }) {
            val saved = confirmed.copy(outcome = result)
            assertEquals(result in unresolved, CompletionHistoryFilter.UNCERTAIN.accepts(saved))
            assertEquals(result.name.startsWith("COLLECTION_"), CompletionHistoryFilter.COLLECTIONS.accepts(saved))
            assertEquals(result.name.startsWith("FAILURE_") || result == Outcome.FINISHED_WITHOUT_FAILURE,
                CompletionHistoryFilter.ERRORS.accepts(saved))
        }
        val altered = posted.replace("selected_files_verified_complete", "different_event")
        assertEquals(omitTime, confirmed.omitTime)
        val wrongTime = CompletionWebhook.preview(uncertain.copy(recordedAt = uncertain.recordedAt + 1), false)
        val unknown = posted.replace(sentId, "b".repeat(64))
        val bodies = listOf(altered, posted, wrongTime, unknown, posted).joinToString("\r\n")
        val receiverHistory = ReceiverLogHistory(listOf(uncertain))
        val exact = requireNotNull(receiverHistory.compare(bodies, bodies = true))
        assertEquals(mapOf(uncertain to 2), exact.matchedLines)
        assertEquals(listOf(1, 3), exact.changedLines)
        assertEquals(listOf(4), exact.missingLines)
        assertEquals(listOf(5), exact.repeatedLines)
        for (bad in listOf(posted + " ", posted.replace("{", "{\"id\":\"other\","), sentId,
            posted.dropLast(1), "$posted\n".repeat(129)))
            assertNull(receiverHistory.compare(bad, bodies = true))
        assertNull(receiverHistory.compare(posted))
        val blocked = confirmed.copy(outcome = Outcome.WEBHOOK_BLOCKED)
        val absent = uncertain.copy(key = "${java.util.UUID.randomUUID()}.1")
        val history = listOf(uncertain, absent, blocked.copy(key = "${java.util.UUID.randomUUID()}.2"))
        val partial = requireNotNull(ReceiverLogHistory(history).compare(wrongTime, bodies = true))
        assertEquals(setOf(absent), partial.absent)
        assertTrue(requireNotNull(partial.note(uncertain)).contains("body differs"))
        assertTrue(requireNotNull(partial.note(absent)).contains("absent"))
        assertNull(partial.note(history.last()))
        assertTrue(exact.absent.isEmpty())
        assertTrue(requireNotNull(exact.note(uncertain)).contains("Matches line 2"))
        val ids = listOf("a".repeat(64), sentId, sentId).joinToString("\r\n", postfix = "\r\n")
        val comparison = requireNotNull(receiverHistory.compare(ids))
        assertEquals(mapOf(uncertain to 2), comparison.matchedLines)
        assertEquals(listOf(1), comparison.missingLines)
        assertEquals(listOf(3), comparison.repeatedLines)
        assertEquals(listOf(1), ReceiverLogHistory(listOf(blocked)).compare(sentId)?.missingLines)
        for (bad in listOf("", sentId.dropLast(1), ids + "bad", "$sentId ",
            "$sentId\n".repeat(129))) assertNull(ReceiverLogHistory(listOf(confirmed)).compare(bad))
        assertEquals(1, writes)
        assertNull(CompletionWebhook.receiptId(confirmed.copy(outcome = Outcome.WEBHOOK_BLOCKED)))
        val saved = context.getSharedPreferences("chunks_local_completion_history_v1", Context.MODE_PRIVATE)
            .getString("history", null).orEmpty()
        assertFalse(saved.contains("review-key") || saved.contains("receiver.example") || saved.contains("approved"))
    }

    @Test fun dnsDriftAndMissingConsentBlockWebhookDispatch() = runBlocking {
        val safe = java.net.InetAddress.getByAddress(byteArrayOf(8, 8, 4, 4))
        val replacement = java.net.InetAddress.getByAddress(byteArrayOf(8, 8, 8, 8))
        val loopback = java.net.InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
        var answers = listOf(safe)
        val transport = object : TorrentLinkTransport {
            override fun get(uri: java.net.URI, addresses: List<java.net.InetAddress>, timeoutMs: Int): TorrentLinkHop =
                error("No GET")

            override fun postJsonSigned(uri: java.net.URI, addresses: List<java.net.InetAddress>, timeoutMs: Int,
                headers: Map<String, String>, body: ByteArray, current: () -> Boolean): TorrentLinkHop = error("No POST")
        }
        val webhook = CompletionWebhook({ answers }, transport)
        val receiver = "https://receiver.example/approved"
        assertNull(webhook.review("Receiver", "http://receiver.example/approved"))
        assertNull(webhook.review("Receiver", receiver + "?secret=token"))
        assertNull(webhook.review("Receiver", receiver + "#fragment"))
        answers = listOf(safe, loopback)
        assertNull(webhook.review("Receiver", receiver))
        answers = listOf(safe)
        val receipt = finish()
        val review = requireNotNull(webhook.review("Receiver", receiver))
        answers = listOf(replacement)
        assertEquals(Outcome.WEBHOOK_BLOCKED, webhook.deliver(review, receipt, "") { true })
        submitCompletionWebhook(context, receipt, review, "", webhook) { false }
        assertEquals(receipt, LocalCompletionHistoryStore(context).read().single())
        submitCompletionWebhook(context, receipt, review, "", webhook) { true }
        assertEquals(Outcome.WEBHOOK_BLOCKED, LocalCompletionHistoryStore(context).read().single().outcome)
    }

    @Test fun noAuthorityFromHistoryOrBlockedNoticeOrRevokedOffer() = runBlocking {
        val ordinary = finish(optIn = false)
        val blocked = finish(posted = false)
        assertFalse(notices.pendingHandoff(blocked))
        val revoked = finish()
        assertTrue(notices.transitionHandoff(context, revoked, Outcome.HANDOFF_REVOKED))
        assertEquals(Outcome.HANDOFF_REVOKED, LocalCompletionHistoryStore(context).read().single().outcome)
        val old = finish()
        notices.watches.clearHistory()
        listOf(ordinary, blocked, revoked, old).forEach {
            submitCompletionHandoff(context, it, target, { true }, { error("No discovery") }) { error("No send") }
        }
        assertEquals(old, LocalCompletionHistoryStore(context).read().single())
    }

    @Test fun changeDuringResolutionBlocksLaunch() = runBlocking {
        for (replacement in listOf(null, target.copy(signers = setOf("other")), target.copy(updated = 999),
            target.copy(uid = 789), target.copy(version = 3))) {
            val receipt = finish()
            submitCompletionHandoff(context, receipt, target, { true }, { listOfNotNull(replacement) }) { error("Wrong app") }
            assertEquals(Outcome.HANDOFF_BLOCKED, LocalCompletionHistoryStore(context).read().single().outcome)
        }
        var current = true
        submitCompletionHandoff(context, finish(), target, { current }, { current = false; listOf(target) }) { error("Stale") }
        assertEquals(Outcome.HANDOFF_BLOCKED, LocalCompletionHistoryStore(context).read().single().outcome)
        submitCompletionHandoff(context, finish(), target, { true }, {
            assertTrue(notices.clearHistory(context))
            listOf(target)
        }) { error("Cleared") }
        assertTrue(LocalCompletionHistoryStore(context).read().isEmpty())
    }

    @Test fun expiryClockRollbackAndLostReservationDuringResolutionPreventLaunch() = runBlocking {
        for (delta in listOf(-1L, LocalCompletionHistoryStore.RETENTION_MS + 1L)) {
            val receipt = finish()
            var clock = receipt.recordedAt
            submitCompletionHandoff(context, receipt, target, { true }, {
                clock += delta
                listOf(target)
            }, now = { clock }) { error("Outside retention") }
            assertEquals(Outcome.HANDOFF_BLOCKED, LocalCompletionHistoryStore(context).read().single().outcome)
            assertFalse(notices.pendingHandoff(receipt))
        }
        val receipt = finish()
        val store = LocalCompletionHistoryStore(context)
        submitCompletionHandoff(context, receipt, target, { true }, {
            assertTrue(notices.reservedHandoff(receipt))
            assertTrue(store.clear())
            listOf(target)
        }) { error("Only the in-memory reservation survived") }
        assertTrue(store.read().isEmpty())
    }

    @Test fun unreadableStoragePreventsAnyDispatchAndPreservesBytes() = runBlocking {
        val receipt = finish()
        val prefs = context.getSharedPreferences("chunks_local_completion_history_v1", Context.MODE_PRIVATE)
        try {
            assertTrue(prefs.edit().putString("history", "corrupt").commit())
            submitCompletionHandoff(context, receipt, target, { true }, { error("No discovery") }) { error("No send") }
            assertFalse(notices.pendingHandoff(receipt))
            assertEquals("corrupt", prefs.getString("history", null))
        } finally {
            assertTrue(notices.clearHistory(context))
        }
    }

    @Test fun competingApprovalsHaveOneDispatchOwner() = runBlocking {
        val receipt = finish()
        val launches = java.util.concurrent.atomic.AtomicInteger()
        List(8) {
            async(Dispatchers.Default) {
                submitCompletionHandoff(context, receipt, target, { true }, { listOf(target) }) {
                    launches.incrementAndGet()
                }
            }
        }.awaitAll()
        assertEquals(1, launches.get())
        assertEquals(Outcome.HANDOFF_SUBMITTED, LocalCompletionHistoryStore(context).read().single().outcome)
    }

    @Test fun privacyLockAndUncertainLaunchNeverReplay() = runBlocking {
        val privacy = TransferPrivacyPolicyStore(context)
        val scope = TransferCollectionStore.LOCAL_ENGINE_SCOPE
        val first = finish()
        try {
            submitCompletionHandoff(context, first, target, { true }, {
                assertTrue(privacy.setMode(scope, TransferLockMode.ONCE_PER_PROCESS, authenticatedForChange = true))
                listOf(target)
            }) { error("Locked") }
        } finally {
            privacy.setMode(scope, TransferLockMode.NEVER, authenticatedForChange = true)
        }
        assertEquals(Outcome.HANDOFF_BLOCKED, LocalCompletionHistoryStore(context).read().single().outcome)
        val second = finish()
        var count = 0
        repeat(2) {
            submitCompletionHandoff(context, second, target, { true }, { listOf(target) }) {
                count++
                throw SecurityException()
            }
        }
        assertEquals(1, count)
        assertEquals(Outcome.HANDOFF_UNCERTAIN, LocalCompletionHistoryStore(context).read().single().outcome)
    }
}

internal fun installCompletionRecipient(context: Context, name: String, exported: Boolean = true, signed: Boolean = true, permission: String? = null,
    type: String = "text/plain"): ComponentName {
    val manager = shadowOf(context.packageManager)
    val component = ComponentName("fixture.$name", "fixture.$name.Editor")
    val app = ApplicationInfo().apply {
        packageName = component.packageName
        uid = 12345
        enabled = true
    }
    val activity = ActivityInfo().apply {
        this.name = component.className
        packageName = app.packageName
        applicationInfo = app
        this.exported = exported
        this.permission = permission
        enabled = true
    }
    manager.installPackage(PackageInfo().apply {
        packageName = app.packageName
        applicationInfo = app
        if (signed) signingInfo = SigningInfo().also {
            shadowOf(it).setSignatures(arrayOf(Signature(byteArrayOf(1, 2, 3))))
        }
    })
    manager.addOrUpdateActivity(activity)
    manager.addIntentFilterForActivity(component, IntentFilter(Intent.ACTION_SEND).apply {
        addCategory(Intent.CATEGORY_DEFAULT)
        addDataType(type)
    })
    return component
}
