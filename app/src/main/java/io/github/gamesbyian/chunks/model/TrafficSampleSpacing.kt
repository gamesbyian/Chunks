package io.github.gamesbyian.chunks.model

/** Upper median of the observed intervals, excluding explicit gaps. */
internal inline fun <T> typicalTrafficSpacing(
    samples: List<T>, time: (T) -> Long, startsAfterGap: (T) -> Boolean
): Long? {
    if (samples.size < 2) return null
    val intervals = LongArray(samples.size - 1)
    var previous = time(samples.first())
    var count = 0
    for (i in 1 until samples.size) {
        val sample = samples[i]
        val current = time(sample)
        if (!startsAfterGap(sample)) intervals[count++] = current - previous
        previous = current
    }
    if (count == 0) return null
    intervals.sort(0, count)
    return intervals[count / 2]
}
