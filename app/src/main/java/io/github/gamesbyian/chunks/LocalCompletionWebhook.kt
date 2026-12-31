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
    resolve: ((String) -> List<InetAddress>)? = null,
    transport: TorrentLinkTransport? = null
) {
    private val route = defaultTorrentLinkRoute(WebTraffic.WEBHOOKS, HomeServices.Use.WEBHOOK, resolve = resolve, transport = transport)

    class Review internal constructor(val label: String, val uri: URI, internal val pins: Set<InetAddress>,
                                      val omitTime: Boolean = false) {
        override fun toString() = "Completion webhook review"
    }

    sealed interface Delivery {
        val outcome: Outcome

        data object NoAddress : Delivery {
            override val outcome = Outcome.WEBHOOK_BLOCKED
        }

        data object AddressChanged : Delivery {
            override val outcome = Outcome.WEBHOOK_BLOCKED
        }

        data class Result(override val outcome: Outcome) : Delivery
    }

    fun review(label: String, url: String, omitTime: Boolean = false): Review? {
        val name = label.trim()
        if (!LocalCompletionWatches.Rule.validName(name) || name.any { Character.getType(it) == Character.FORMAT.toInt() })
            return null
        val uri = (TorrentLinkCheck.inspect(url) as? TorrentLinkCheck.Fetchable)?.uri ?: return null
        if (!uri.scheme.equals("https", true) || uri.rawQuery != null || uri.rawFragment != null ||
            uri.rawPath.orEmpty().length > 1_024 || uri.normalize() != uri) return null
        if (uri.host == null) return null
        val pins = admittedAddresses(uri, lookup(uri)) ?: return null
        return Review(name, uri, pins, omitTime)
    }

    fun deliver(review: Review, receipt: Receipt, secret: String, current: () -> Boolean): Outcome {
        val id = eventId(receipt)
        val body = payload(receipt, review.omitTime, id).toByteArray(Charsets.UTF_8)
        return post(review, id, body, secret, current).outcome
    }

    /** One pinned POST after an exact, fresh address observation. */
    fun post(review: Review, eventId: String, body: ByteArray, secret: String, current: () -> Boolean): Delivery {
        val blocked = Delivery.Result(Outcome.WEBHOOK_BLOCKED)
        if (secret.length > 128 || secret.any { it.code !in 33..126 } || !current()) return blocked
        val answer = lookup(review.uri)
        if (!current()) return blocked
        if (answer.isEmpty()) return Delivery.NoAddress
        // DNS may reorder answers. An actual address change always requires a fresh review.
        if (admittedAddresses(review.uri, answer) != review.pins) return Delivery.AddressChanged
        val headers = buildMap {
            put("Accept", "application/json")
            put("Idempotency-Key", eventId)
            if (secret.isNotEmpty()) {
                val mac = Mac.getInstance("HmacSHA256")
                mac.init(SecretKeySpec(secret.toByteArray(Charsets.US_ASCII), "HmacSHA256"))
                put("X-Chunks-Signature", "sha256=" + mac.doFinal(body).toHexString())
            }
        }
        return try {
            route.transport.postJsonSigned(review.uri, review.pins.toList(), 8_000, headers, body, current).use { response ->
                Delivery.Result(if (response.status in 200..299) Outcome.WEBHOOK_ACKNOWLEDGED
                    else Outcome.WEBHOOK_UNACKNOWLEDGED)
            }
        } catch (_: TorrentLinkTransportRefusal) {
            blocked
        } catch (_: IOException) {
            Delivery.Result(Outcome.WEBHOOK_UNCERTAIN)
        }
    }

    private fun lookup(uri: URI): List<InetAddress> = try {
        route.resolve(uri.host)
    } catch (_: UnknownHostException) {
        emptyList()
    } catch (_: SecurityException) {
        emptyList()
    }

    private fun admittedAddresses(uri: URI, answer: List<InetAddress>): Set<InetAddress>? =
        answer.takeIf { it.size in 1..16 && HomeServices.admits(uri, it, HomeServices.Use.WEBHOOK) }?.toSet()

    companion object {
        private fun eventId(receipt: Receipt) = MessageDigest.getInstance("SHA-256")
            .digest("chunks.webhook.v1:${receipt.key}".toByteArray(Charsets.US_ASCII)).toHexString()
        fun receiptId(receipt: Receipt): String? = when (receipt.outcome) {
            Outcome.WEBHOOK_ACKNOWLEDGED, Outcome.WEBHOOK_UNACKNOWLEDGED, Outcome.WEBHOOK_UNCERTAIN -> eventId(receipt)
            else -> null
        }

        fun preview(receipt: Receipt, omitTime: Boolean = receipt.omitTime): String =
            payload(receipt, omitTime, eventId(receipt))

        private fun payload(receipt: Receipt, omitTime: Boolean, id: String): String = "{\"event\":\"selected_files_verified_complete\"," +
            (if (omitTime) "" else "\"time\":\"${Instant.ofEpochMilli(receipt.recordedAt)}\",") + "\"id\":\"$id\"}"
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
