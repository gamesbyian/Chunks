package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.engine.LocalTransferStatus

/**
 * Foreground-service liveness decision for the last observed local engine state.
 * Null means a failed read, never an empty queue. An unavailable observation
 * must not terminate the service and interrupt torrents that may still run.
 */
internal sealed class LocalServicePoll {
    object Idle : LocalServicePoll()
    object Unavailable : LocalServicePoll()
    /** F12.11: nothing runs, but a watched transfer has a retry due, so the service stays to send it. */
    data class Waiting(val count: Int) : LocalServicePoll()
    /** Nothing runs in the engine, but finished files are on their way to a server the person chose. */
    object Delivering : LocalServicePoll()
    data class Active(val count: Int, val averagePercent: Long) : LocalServicePoll()

    companion object {
        fun classify(transfers: List<LocalTransferStatus>?, retriesWaiting: Int = 0, delivering: Int = 0): LocalServicePoll {
            if (transfers == null) return Unavailable
            val running = transfers.filterNot { it.stopped }
            if (running.isEmpty()) return when {
                delivering > 0 -> Delivering
                retriesWaiting > 0 -> Waiting(retriesWaiting)
                else -> Idle
            }
            return Active(
                count = running.size,
                // A native status can be temporarily malformed during teardown or
                // recovery. Never expose impossible progress in the ongoing
                // notification; calculate with Long to avoid Int overflow.
                averagePercent = running.sumOf {
                    it.progressPpm.toLong().coerceIn(0L, 1_000_000L)
                } / running.size / 10_000
            )
        }
    }
}
