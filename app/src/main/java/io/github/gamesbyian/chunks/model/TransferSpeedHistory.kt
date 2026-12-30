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

        private fun average(values: List<Long>): Long? {
            val count = values.size
            // Quotients and remainders keep the exact integer average without overflowing a sum.
            return if (count == 0) null else values.sumOf { it / count } + values.sumOf { it % count } / count
        }

        internal fun project(samples: List<SpeedSample>): SpeedHistoryProjection {
            val interval = typicalInterval(samples)
            val gaps = gapStarts(samples, interval)
            val down = samples.mapNotNull { it.downloadBytesPerSecond }
            val up = samples.mapNotNull { it.uploadBytesPerSecond }
            val summary = SpeedSummary(
                samples = samples.size,
                spanMillis = if (samples.isEmpty()) 0 else samples.last().atEpochMillis - samples.first().atEpochMillis,
                typicalIntervalMillis = interval,
                gaps = gaps.size,
                downloadAverage = average(down),
                downloadPeak = down.maxOrNull(),
                uploadAverage = average(up),
                uploadPeak = up.maxOrNull(),
                unreportedDownload = samples.size - down.size,
                unreportedUpload = samples.size - up.size)
            return SpeedHistoryProjection(summary, gaps)
        }
    }
}

/** Process-only registry of bounded histories by exact transfer identity; least recently recorded is evicted. */
object TransferSpeedHistories {
    const val MAX_TRANSFERS = 32
    private val histories = LinkedHashMap<UnifiedTransferKey, TransferSpeedHistory>(16, 0.75f, true)

    @Synchronized fun of(key: UnifiedTransferKey): TransferSpeedHistory {
        val history = histories.getOrPut(key) { TransferSpeedHistory() }
        while (histories.size > MAX_TRANSFERS) histories.remove(histories.keys.first())
        return history
    }

    /** Only a CURRENT read with its own observation time becomes a sample. */
    fun record(detail: UnifiedTransferDetail): Boolean {
        val observation = detail.observation ?: return false
        val at = detail.observedAtEpochMillis ?: return false
        if (detail.readState != TransferDetailReadState.CURRENT || at < 0) return false
        return of(detail.key).record(SpeedSample(at, observation.downloadBytesPerSecond, observation.uploadBytesPerSecond))
    }

    @Synchronized internal fun clearForTest() = histories.clear()
}
