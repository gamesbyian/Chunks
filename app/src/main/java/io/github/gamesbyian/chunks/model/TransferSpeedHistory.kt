package io.github.gamesbyian.chunks.model

/**
 * F08.10 speed history: bounded, timestamped samples of the RATE each engine/client itself reported for one exact
 * transfer, taken only from CURRENT Details reads at the owning snapshot's own observation time.
 *
 * A sample comes from a current observation. Unreported rates remain missing and explicitly
 * interrupted sessions or much wider spacings are drawn as gaps. Rates are not cumulative counters, so
 * a client restart cannot appear as a negative or rolled-over delta.
 */
data class SpeedSample(
    val atEpochMillis: Long,
    val downloadBytesPerSecond: Long?,
    val uploadBytesPerSecond: Long?,
    val startsAfterGap: Boolean = false
) {
    init {
        require(atEpochMillis >= 0)
        require(downloadBytesPerSecond == null || downloadBytesPerSecond >= 0)
        require(uploadBytesPerSecond == null || uploadBytesPerSecond >= 0)
    }
}

data class SpeedSummary(
    val samples: Int,
    val spanMillis: Long,
    /** Median spacing between consecutive samples; null with fewer than two samples. */
    val typicalIntervalMillis: Long?,
    val gaps: Int,
    val downloadAverage: Long?,
    val downloadPeak: Long?,
    val uploadAverage: Long?,
    val uploadPeak: Long?,
    val unreportedDownload: Int,
    val unreportedUpload: Int
)

internal data class SpeedHistoryProjection(val summary: SpeedSummary, val gapStarts: Set<Int>)

class TransferSpeedHistory(
    private val maxSamples: Int = MAX_SAMPLES,
    private val windowMillis: Long = WINDOW_MILLIS
) {
    private val samples = ArrayDeque<SpeedSample>()

    /** False for a repeated or older observation time: one poll is one sample, never re-recorded. */
    @Synchronized fun record(sample: SpeedSample): Boolean {
        val last = samples.lastOrNull()
        if (last != null && sample.atEpochMillis <= last.atEpochMillis) return false
        samples.addLast(sample)
        while (samples.size > maxSamples ||
            sample.atEpochMillis - samples.first().atEpochMillis > windowMillis) samples.removeFirst()
        return true
    }

    @Synchronized fun snapshot(): List<SpeedSample> = samples.toList()

    companion object {
        const val MAX_SAMPLES = 240
        const val WINDOW_MILLIS = 30L * 60_000L
        /** A spacing above this many typical intervals (and at least [MIN_GAP_MILLIS]) is a gap. */
        const val GAP_FACTOR = 3L
        const val MIN_GAP_MILLIS = 10_000L

        private fun typicalInterval(samples: List<SpeedSample>): Long? {
            if (samples.size < 2) return null
            val deltas = LongArray(samples.size - 1)
            var count = 0
            for (i in 1 until samples.size) {
                if (!samples[i].startsAfterGap) deltas[count++] = samples[i].atEpochMillis - samples[i - 1].atEpochMillis
            }
            if (count == 0) return null
            deltas.sort(0, count)
            return deltas[count / 2]
        }

        /** Indices i where the spacing between samples i-1 and i is a gap. */
        private fun gapStarts(samples: List<SpeedSample>, typicalInterval: Long?): Set<Int> {
            val typical = typicalInterval ?: Long.MAX_VALUE
            val threshold = maxOf(typical.coerceAtMost(Long.MAX_VALUE / GAP_FACTOR) * GAP_FACTOR, MIN_GAP_MILLIS)
            return (1 until samples.size).filterTo(mutableSetOf()) {
                samples[it].startsAfterGap || samples[it].atEpochMillis - samples[it - 1].atEpochMillis > threshold
            }
        }

        private data class RateSummary(val count: Int, val peak: Long?, val average: Long?)

        private inline fun summarizeRates(samples: List<SpeedSample>, rate: (SpeedSample) -> Long?): RateSummary {
            var count = 0
            var peak = 0L
            var total = 0L
            var overflow = false
            for (sample in samples) {
                val value = rate(sample) ?: continue
                count++
                peak = maxOf(peak, value)
                if (value <= Long.MAX_VALUE - total) total += value else overflow = true
            }
            if (count == 0) return RateSummary(0, null, null)
            if (!overflow) return RateSummary(count, peak, total / count)
            // Divide before accumulating when a remote rate would overflow a raw sum.
            var quotients = 0L
            var remainders = 0L
            for (sample in samples) {
                val value = rate(sample) ?: continue
                quotients += value / count
                remainders += value % count
            }
            return RateSummary(count, peak, quotients + remainders / count)
        }

        internal fun project(samples: List<SpeedSample>): SpeedHistoryProjection {
            val interval = typicalInterval(samples)
            val gaps = gapStarts(samples, interval)
            val down = summarizeRates(samples) { it.downloadBytesPerSecond }
            val up = summarizeRates(samples) { it.uploadBytesPerSecond }
            val summary = SpeedSummary(
                samples = samples.size,
                spanMillis = if (samples.isEmpty()) 0 else samples.last().atEpochMillis - samples.first().atEpochMillis,
                typicalIntervalMillis = interval,
                gaps = gaps.size,
                downloadAverage = down.average,
                downloadPeak = down.peak,
                uploadAverage = up.average,
                uploadPeak = up.peak,
                unreportedDownload = samples.size - down.count,
                unreportedUpload = samples.size - up.count)
            return SpeedHistoryProjection(summary, gaps)
        }
    }
}

/** Process-only registry of bounded histories by exact transfer identity; least recently recorded is evicted. */
object TransferSpeedHistories {
    const val MAX_TRANSFERS = 32
    private val histories = LinkedHashMap<TransferObservationOwner, TransferSpeedHistory>(16, 0.75f, true)

    @Synchronized fun of(key: UnifiedTransferKey, ownerScope: String?): TransferSpeedHistory {
        val history = histories.getOrPut(TransferObservationOwner(key, ownerScope)) { TransferSpeedHistory() }
        while (histories.size > MAX_TRANSFERS) histories.remove(histories.keys.first())
        return history
    }

    /** Only a CURRENT read with its own observation time becomes a sample. */
    fun record(detail: UnifiedTransferDetail, ownerScope: String?): Boolean {
        val observation = detail.observation ?: return false
        val at = detail.observedAtEpochMillis ?: return false
        if (detail.readState != TransferDetailReadState.CURRENT || at < 0) return false
        return of(detail.key, ownerScope).record(SpeedSample(at, observation.downloadBytesPerSecond, observation.uploadBytesPerSecond))
    }

    @Synchronized internal fun clearForTest() = histories.clear()
}
