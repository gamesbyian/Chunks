package io.github.gamesbyian.chunks.engine

/** Remaining seconds at one refresh. Never persist these or use them to authorize an announce. */
data class LocalTrackerSchedule(val nextSeconds: Long, val minimumSeconds: Long?) {
    companion object {
        // The packaged announce_infohash getters return epoch milliseconds, rounded to seconds.
        // Ignore sentinel timestamps, stale deadlines and implausible device clock jumps.
        internal fun sample(now: Long, next: Long, minimum: Long): LocalTrackerSchedule? {
            if (now <= 0 || next < now || next - now > 7L * 86_400_000) return null
            if (minimum > next) return null
            fun remaining(time: Long) = (time - now + 999) / 1000
            return LocalTrackerSchedule(remaining(next), minimum.takeIf { it > now }?.let(::remaining))
        }
    }
}
