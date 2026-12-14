package io.github.gamesbyian.chunks.rpc

/** One exact, fixed-capacity native queue. Active byte counters can advance between reads. */
internal class Aria2Admission(
    private val owner: Aria2Rpc.RegistrationRead,
    private val gid: String,
    private val active: Set<Aria2Rpc.Torrent>,
    private val queue: Aria2WaitingQueue,
    val limit: Int
) {
    val occupied = queue.activeCount
    val startsNow = occupied < limit
    val position = queue.rows.indexOfFirst { it.gid == gid } + 1
    val size = queue.rows.size

    fun matches(other: Aria2Admission, changed: Aria2Rpc.State? = null): Boolean {
        if (owner !== other.owner || gid != other.gid || limit != other.limit) return false
        if (changed == Aria2Rpc.State.ACTIVE) {
            val started = other.active.singleOrNull { it.gid == gid } ?: return false
            return startsNow && other.active == active + started &&
                other.queue == queue.copy(activeCount = occupied + 1, rows = queue.rows.filterNot { it.gid == gid })
        }
        if (active != other.active) return false
        if (changed == null) return queue == other.queue
        val after = queue.rows.map { row ->
            if (row.gid != gid) row else row.copy(state = changed, torrent = row.torrent?.copy(state = changed))
        }
        return other.queue == queue.copy(rows = after)
    }

    override fun toString() = "aria2 admission (redacted)"
}
