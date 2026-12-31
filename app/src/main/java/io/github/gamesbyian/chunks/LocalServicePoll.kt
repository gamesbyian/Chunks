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
        inline fun classify(
            transfers: List<LocalTransferStatus>?, retriesWaiting: Int = 0,
            delivering: (List<LocalTransferStatus>) -> Boolean = { false }
        ): LocalServicePoll {
            if (transfers == null) return Unavailable
            var running = 0
            var progress = 0L
            for (transfer in transfers) {
                if (!transfer.stopped) {
                    running++
                    // Native teardown can report malformed progress. Long also
                    // keeps the aggregate safe for large inventories.
                    progress += transfer.progressPpm.coerceIn(0, 1_000_000)
                }
            }
            if (running == 0) return when {
                delivering(transfers) -> Delivering
                retriesWaiting > 0 -> Waiting(retriesWaiting)
                else -> Idle
            }
            return Active(running, progress / running / 10_000)
        }
    }
}
