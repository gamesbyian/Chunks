package io.github.gamesbyian.chunks.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test

class MediaEnrichmentCachePolicyTest {
    private val key = MediaMetadataCacheKey("musicbrainz", "recording", "uuid")
    private fun receipt(
        state: MediaMetadataReceiptState, expires: Long = 2000, retry: Long? = null,
        receiptKey: MediaMetadataCacheKey = key
    ) = MediaMetadataCacheReceipt(receiptKey, 1, 1, 1000, expires, state, retry)

    private fun decision(
        receipt: MediaMetadataCacheReceipt?, now: Long = 1500, network: Boolean = true,
        schema: Int = 1, stale: Boolean = false
    ) = MediaEnrichmentCachePolicy.decide(key, receipt, network, schema, now, stale)

    @Test fun verifiedPositiveIsFreshOnlyWithinExpiryAndCorrectSchema() {
        val cache = receipt(MediaMetadataReceiptState.VERIFIED)
        assertEquals(MediaMetadataCacheDecision.FRESH_VERIFIED, decision(cache))
        assertEquals(MediaMetadataCacheDecision.FETCH_ELIGIBLE, decision(cache, now=2000))
        assertEquals(MediaMetadataCacheDecision.FETCH_ELIGIBLE, decision(cache, now=2000, stale=true))
        assertEquals(MediaMetadataCacheDecision.STALE_DISPLAY_ONLY, decision(cache, now=2000, network=false, stale=true))
        assertEquals(MediaMetadataCacheDecision.OFFLINE_MISS, decision(cache, now=2000, network=false))
        assertEquals(MediaMetadataCacheDecision.SCHEMA_QUARANTINE, decision(cache, schema=2))
        assertEquals(MediaMetadataCacheDecision.SCHEMA_QUARANTINE, decision(cache, now=999))
    }

    @Test fun missingAndNegativeCacheAvoidRepeatedProbesAndRespectOffline() {
        assertEquals(MediaMetadataCacheDecision.OFFLINE_MISS, decision(null, network=false))
        assertEquals(MediaMetadataCacheDecision.FETCH_ELIGIBLE, decision(null))
        val negative = receipt(MediaMetadataReceiptState.NOT_FOUND)
        assertEquals(MediaMetadataCacheDecision.NEGATIVE_CACHE, decision(negative))
        assertEquals(MediaMetadataCacheDecision.OFFLINE_MISS, decision(negative, now=2100, network=false))
        assertEquals(MediaMetadataCacheDecision.FETCH_ELIGIBLE, decision(negative, now=2100))
    }

    @Test fun throttleAndFailuresHaveExplicitRetryGate() {
        val throttle = receipt(MediaMetadataReceiptState.RATE_LIMITED, expires = 2000, retry = 3000)
        assertEquals(MediaMetadataCacheDecision.WAIT_FOR_RETRY, decision(throttle, now=2500))
        assertEquals(MediaMetadataCacheDecision.FETCH_ELIGIBLE, decision(throttle, now=3000))
        val failure = receipt(MediaMetadataReceiptState.TEMPORARY_FAILURE)
        assertEquals(MediaMetadataCacheDecision.WAIT_FOR_RETRY, decision(failure))
        assertEquals(MediaMetadataCacheDecision.FETCH_ELIGIBLE, decision(failure, now=3000))
    }

    @Test fun unsupportedSchemaAndAnotherQueryCannotSupplyVerifiedFacts() {
        assertEquals(MediaMetadataCacheDecision.SCHEMA_QUARANTINE,
            decision(receipt(MediaMetadataReceiptState.UNSUPPORTED_SCHEMA)))
        assertEquals(MediaMetadataCacheDecision.SCHEMA_QUARANTINE,
            decision(receipt(MediaMetadataReceiptState.VERIFIED, receiptKey = key.copy(externalId = "other"))))
    }

    @Test fun cacheIdsNeverCollideAcrossEntityTypes() {
        assertFalse(MediaMetadataCacheKey("tmdb", "person", "42") == MediaMetadataCacheKey("tmdb", "film", "42"))
        assertThrows(IllegalArgumentException::class.java) { MediaMetadataCacheKey("tmdb", "person", "") }
    }
}
