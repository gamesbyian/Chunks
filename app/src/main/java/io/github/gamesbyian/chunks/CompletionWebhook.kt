package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.discovery.PinnedServiceHttp
import io.github.gamesbyian.chunks.discovery.ServiceHttp
import io.github.gamesbyian.chunks.discovery.ServiceRequestNotSent
import java.io.IOException
import java.net.URI
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import org.json.JSONObject

internal data class CompletionHandoffOffer(
    val id: UUID, val ruleId: Long, val observedAt: Long, val privacyRevision: Int,
    val kind: CompletionHandoffKind, val historyGeneration: Long = 0
) {
    fun payload(): String = JSONObject().put("event", "local_selected_files_verified")
        .put("time", Instant.ofEpochMilli(observedAt).toString()).put("id", id.toString()).toString()
}

internal enum class CompletionHandoffKind(val unverified: LocalCompletionWatches.Outcome) {
    WEBHOOK(LocalCompletionWatches.Outcome.WEBHOOK_SUBMISSION_UNVERIFIED),
    ANDROID_APP(LocalCompletionWatches.Outcome.ANDROID_APP_SUBMISSION_UNVERIFIED),
    PLEX_SCAN(LocalCompletionWatches.Outcome.PLEX_SCAN_SUBMISSION_UNVERIFIED)
}

internal object CompletionWebhook {

    fun endpoint(input: String): URI? {
        if (input.length !in 1..2048) return null
        val link = TorrentLinkCheck.inspect(input) as? TorrentLinkCheck.Fetchable ?: return null
        return link.uri.takeIf { it.rawQuery == null && it.rawFragment == null && it.rawUserInfo == null }
    }

    /** Caller holds a durable one-use intent. A failed or lost response is never a retry signal. */
    suspend fun send(offer: CompletionHandoffOffer, destination: URI, stillAllowed: () -> Boolean,
                     http: ServiceHttp = PinnedServiceHttp()): LocalCompletionWatches.Outcome = runInterruptible(Dispatchers.IO) {
        if (offer.kind != CompletionHandoffKind.WEBHOOK || endpoint(destination.toString()) != destination || !stillAllowed())
            return@runInterruptible LocalCompletionWatches.Outcome.WEBHOOK_NOT_SENT
        val status = try {
            http.postJson(destination, mapOf("Idempotency-Key" to offer.id.toString()), offer.payload().encodeToByteArray()).first
        } catch (_: ServiceRequestNotSent) {
            return@runInterruptible LocalCompletionWatches.Outcome.WEBHOOK_NOT_SENT
        } catch (_: IOException) {
            return@runInterruptible LocalCompletionWatches.Outcome.WEBHOOK_SUBMISSION_UNVERIFIED
        }
        if (status in 200..299) LocalCompletionWatches.Outcome.WEBHOOK_ACKNOWLEDGED
        else LocalCompletionWatches.Outcome.WEBHOOK_SUBMISSION_UNVERIFIED
    }
}
