package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.discovery.ServiceHttp
import io.github.gamesbyian.chunks.discovery.ServiceRequestNotSent
import java.io.IOException
import java.net.URI
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CompletionWebhookTest {
    @Test fun onlyExactReviewedPostCanCarryTheMinimalEvent() = runBlocking {
        val offer = CompletionHandoffOffer(UUID.randomUUID(), 17L, 1_700_000_000_000L, 0, CompletionHandoffKind.WEBHOOK)
        val address = requireNotNull(CompletionWebhook.endpoint("https://webhook-fixture.example/account/events"))
        assertNull(CompletionWebhook.endpoint("https://webhook-fixture.example/events?token=unexpected"))
        assertNull(CompletionWebhook.endpoint("http://webhook-fixture.example/events"))
        var sent = 0
        var mode = "accepted"
        val http = object : ServiceHttp {
            override fun get(uri: URI, headers: Map<String, String>): Pair<Int, ByteArray> = error("An event must not use GET")
            override fun postJson(uri: URI, headers: Map<String, String>, body: ByteArray): Pair<Int, ByteArray> {
                assertEquals(address, uri)
                assertEquals(mapOf("Idempotency-Key" to offer.id.toString()), headers)
                val payload = JSONObject(body.decodeToString())
                assertEquals(setOf("event", "time", "id"), payload.keys().asSequence().toSet())
                assertEquals("local_selected_files_verified", payload.getString("event"))
                assertEquals(offer.id.toString(), payload.getString("id"))
                if (mode == "not sent") throw ServiceRequestNotSent("Fixture refused before connect")
                sent++
                if (mode == "lost") throw IOException("Fixture dropped response")
                return 204 to ByteArray(0)
            }
        }
        assertEquals(LocalCompletionWatches.Outcome.WEBHOOK_NOT_SENT, CompletionWebhook.send(offer, address, { false }, http))
        assertEquals(0, sent)
        assertEquals(LocalCompletionWatches.Outcome.WEBHOOK_ACKNOWLEDGED, CompletionWebhook.send(offer, address, { true }, http))
        mode = "not sent"
        assertEquals(LocalCompletionWatches.Outcome.WEBHOOK_NOT_SENT, CompletionWebhook.send(offer, address, { true }, http))
        mode = "lost"
        assertEquals(LocalCompletionWatches.Outcome.WEBHOOK_SUBMISSION_UNVERIFIED, CompletionWebhook.send(offer, address, { true }, http))
        assertEquals(2, sent)
    }
}
