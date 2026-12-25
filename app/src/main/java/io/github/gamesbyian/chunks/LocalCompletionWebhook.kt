package io.github.gamesbyian.chunks

import android.content.Context
import io.github.gamesbyian.chunks.LocalCompletionHistoryStore.Receipt
import io.github.gamesbyian.chunks.LocalCompletionWatches.Outcome
import java.io.IOException
import java.net.InetAddress
import java.net.URI
import java.net.UnknownHostException
import java.security.MessageDigest
import java.time.Instant
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal class CompletionWebhook(
    private val resolve: (String) -> List<InetAddress> = defaultTorrentLinkResolver(WebTraffic.WEBHOOKS),
    private val transport: TorrentLinkTransport = defaultTorrentLinkTransport(WebTraffic.WEBHOOKS)
) {
    class Review internal constructor(val label: String, val uri: URI, internal val pins: Set<InetAddress>,
                                      val omitTime: Boolean = false) {
        override fun toString() = "Completion webhook review"
    }

    fun review(label: String, url: String, omitTime: Boolean = false): Review? {
        val name = label.trim()
        if (!LocalCompletionWatches.Rule.validName(name) || name.any { Character.getType(it) == Character.FORMAT.toInt() })
            return null
        val uri = (TorrentLinkCheck.inspect(url) as? TorrentLinkCheck.Fetchable)?.uri ?: return null
        if (!uri.scheme.equals("https", true) || uri.rawQuery != null || uri.rawFragment != null ||
            uri.rawPath.orEmpty().length > 1_024 || uri.normalize() != uri) return null
        if (uri.host == null) return null
        val pins = addresses(uri) ?: return null
        return Review(name, uri, pins, omitTime)
    }

    fun deliver(review: Review, receipt: Receipt, secret: String, current: () -> Boolean): Outcome =
        post(review, eventId(receipt), preview(receipt, review.omitTime).toByteArray(Charsets.UTF_8), secret, current)

    /** One POST of [body] with [eventId] as its idempotency key. BLOCKED means nothing was sent. */
    fun post(review: Review, eventId: String, body: ByteArray, secret: String, current: () -> Boolean): Outcome {
        if (secret.length > 128 || secret.any { it.code !in 33..126 } || !current()) return Outcome.WEBHOOK_BLOCKED
        // Fresh DNS may reorder answers. Any actual new answer requires fresh review, even when it looks public.
        if (addresses(review.uri) != review.pins || !current()) return Outcome.WEBHOOK_BLOCKED
        val headers = buildMap {
            put("Accept", "application/json")
            put("Idempotency-Key", eventId)
            if (secret.isNotEmpty()) {
                val mac = Mac.getInstance("HmacSHA256")
                mac.init(SecretKeySpec(secret.toByteArray(Charsets.US_ASCII), "HmacSHA256"))
                put("X-Chunks-Signature", "sha256=" + mac.doFinal(body).hex())
            }
        }
        return try {
            transport.postJsonSigned(review.uri, review.pins.toList(), 8_000, headers, body, current).use { response ->
                if (response.status in 200..299) Outcome.WEBHOOK_ACKNOWLEDGED else Outcome.WEBHOOK_UNACKNOWLEDGED
            }
        } catch (_: TorrentLinkTransportRefusal) {
            Outcome.WEBHOOK_BLOCKED
        } catch (_: IOException) {
            Outcome.WEBHOOK_UNCERTAIN
        }
    }

    /** Fresh resolution of [review]'s host: true = the reviewed answer, false = changed or not public, null = no answer. */
    fun recheck(review: Review): Boolean? = try {
        val answer = resolve(review.uri.host)
        when {
            answer.isEmpty() -> null
            answer.size > 16 || !HomeServices.admits(review.uri, answer, HomeServices.Use.WEBHOOK) -> false
            else -> answer.toSet() == review.pins
        }
    } catch (_: UnknownHostException) {
        null
    } catch (_: SecurityException) {
        null
    }

    private fun addresses(uri: URI): Set<InetAddress>? = try {
        resolve(uri.host).takeIf { it.size in 1..16 && HomeServices.admits(uri, it, HomeServices.Use.WEBHOOK) }?.toSet()
    } catch (_: UnknownHostException) {
        null
    } catch (_: SecurityException) {
        null
    }

    companion object {
        private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }
        private fun eventId(receipt: Receipt) = MessageDigest.getInstance("SHA-256")
            .digest("chunks.webhook.v1:${receipt.key}".toByteArray(Charsets.US_ASCII)).hex()
        fun receiptId(receipt: Receipt): String? = when (receipt.outcome) {
            Outcome.WEBHOOK_ACKNOWLEDGED, Outcome.WEBHOOK_UNACKNOWLEDGED, Outcome.WEBHOOK_UNCERTAIN -> eventId(receipt)
            else -> null
        }

        fun preview(receipt: Receipt, omitTime: Boolean = receipt.omitTime): String = "{\"event\":\"selected_files_verified_complete\"," +
            (if (omitTime) "" else "\"time\":\"${Instant.ofEpochMilli(receipt.recordedAt)}\",") + "\"id\":\"${eventId(receipt)}\"}"
    }
}

/** Consume the live external-action offer durably before the only POST. No executor restores a receipt. */
internal suspend fun submitCompletionWebhook(
    context: Context, receipt: Receipt, review: CompletionWebhook.Review, secret: String,
    webhook: CompletionWebhook, current: () -> Boolean
): String {
    if (!current()) return "Review expired. Nothing sent."
    val reservation = receipt.copy(outcome = Outcome.WEBHOOK_UNCERTAIN, omitTime = review.omitTime)
    val reserved = withContext(Dispatchers.IO) {
        LocalCompletionNotices.transitionHandoff(context, receipt, reservation.outcome, reservation.omitTime)
    }
    if (!reserved) return "Could not reserve this webhook. Nothing sent."
    var result = Outcome.WEBHOOK_UNCERTAIN
    var saved = false
    try {
        val job = currentCoroutineContext()
        result = withContext(Dispatchers.IO) {
            fun authorized() = current() && LocalCompletionNotices.activityVisible(context) &&
                LocalCompletionNotices.reservedWebhook(context, reservation) && reservation.currentAt(System.currentTimeMillis())
            job.ensureActive()
            if (!authorized())
                Outcome.WEBHOOK_BLOCKED
            else webhook.deliver(review, receipt, secret) { job.ensureActive(); authorized() }
        }
    } finally {
        saved = result == Outcome.WEBHOOK_UNCERTAIN || withContext(NonCancellable + Dispatchers.IO) {
            LocalCompletionNotices.transitionHandoff(context, reservation, result)
        }
    }
    return if (saved) result.description else "Webhook result could not be saved. Do not resend."
}
