package io.github.gamesbyian.chunks.rpc

/** One exact, saturated native queue. Active byte counters can advance between reads. */
internal class Aria2Admission(
    private val owner: Aria2Rpc.RegistrationRead,
    private val gid: String,
    private val active: Set<Aria2Rpc.Torrent>,
    private val queue: Aria2WaitingQueue
) {
    val limit = queue.activeCount
    val position = queue.rows.indexOfFirst { it.gid == gid } + 1
    val size = queue.rows.size

    fun matches(other: Aria2Admission, changed: Aria2Rpc.State? = null): Boolean {
        if (owner !== other.owner || gid != other.gid || active != other.active) return false
        if (changed == null) return queue == other.queue
        val after = queue.rows.map { row ->
            if (row.gid != gid) row else row.copy(state = changed, torrent = row.torrent?.copy(state = changed))
        }
        return other.queue == queue.copy(rows = after)
    }

    override fun toString() = "aria2 admission (redacted)"
}
