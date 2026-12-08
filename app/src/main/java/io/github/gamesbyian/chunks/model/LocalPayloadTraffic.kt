package io.github.gamesbyian.chunks.model

import io.github.gamesbyian.chunks.engine.LocalTransferStatus

/** Native cumulative traffic for one exact registration. Neither value measures verified on-disk bytes. */
data class LocalPayloadTraffic(val nativeGeneration: String, val downloaded: Long, val uploaded: Long) {
    companion object {
        internal fun from(status: LocalTransferStatus): LocalPayloadTraffic? {
            if (!status.metadataKnown || status.nativeReviewToken.isBlank() ||
                status.payloadDownloadedBytes < 0 || status.payloadUploadedBytes < 0) return null
            return LocalPayloadTraffic(status.nativeReviewToken, status.payloadDownloadedBytes, status.payloadUploadedBytes)
        }
    }
}

/** Only samples collected by the open chart. Gaps and falling counters start a new line. */
internal class LocalPayloadTrafficHistory {
    data class Sample(val at: Long, val downloaded: Long, val uploaded: Long, val gap: Boolean, val reset: Boolean)

    private val points = ArrayDeque<Sample>()
    private var paused = false
    var clockChanged = false
        private set

    fun interrupt() { paused = true }

    fun observe(at: Long, counter: LocalPayloadTraffic): Boolean {
        if (at < 0 || counter.downloaded < 0 || counter.uploaded < 0) return false
        var previous = points.lastOrNull()
        if (previous != null && at == previous.at) return false
        if (previous != null && at < previous.at) {
            points.clear()
            previous = null
            clockChanged = true
        }
        if (previous != null && at - previous.at < MIN_INTERVAL_MILLIS) return false
        val typicalInterval = typicalIntervalMillis()
        val gap = previous != null && (paused || at - previous.at >
            (typicalInterval?.times(3) ?: INITIAL_GAP_MILLIS))
        val reset = previous != null && (counter.downloaded < previous.downloaded || counter.uploaded < previous.uploaded)
        points.addLast(Sample(at, counter.downloaded, counter.uploaded, gap, reset))
        while (points.size > MAX_SAMPLES || at - points.first().at > RETENTION_MILLIS) points.removeFirst()
        paused = false
        return true
    }

    fun snapshot(): List<Sample> = points.toList()

    fun typicalIntervalMillis(): Long? {
        val intervals = points.zipWithNext().mapNotNull { (before, after) ->
            (after.at - before.at).takeUnless { after.gap }
        }.sorted()
        return intervals.getOrNull(intervals.size / 2)
    }

    companion object {
        private const val MIN_INTERVAL_MILLIS = 1_000L
        private const val INITIAL_GAP_MILLIS = 15_000L
        internal const val MAX_SAMPLES = 60
        internal const val RETENTION_MILLIS = 10 * 60 * 1_000L
    }
}
