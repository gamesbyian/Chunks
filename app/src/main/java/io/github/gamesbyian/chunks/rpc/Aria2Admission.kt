package io.github.gamesbyian.chunks.rpc

/** One exact, fixed-capacity native queue. Active byte counters can advance between reads. */
internal class Aria2Admission(
    private val owner: Aria2Rpc.RegistrationRead,
    private val gid: String,
    private val active: Set<Aria2Rpc.Torrent>,
    private val queue: Aria2WaitingQueue,
    val limit: Int,
    internal val held: List<String> = emptyList(),
    private val detachSeeds: Boolean = false
) {
    // tellActive includes detached seeds. They remain registration witnesses throughout
    // the review, but pausing one would not release a download slot.
    val detached = if (detachSeeds) active.count { it.seeder == true } else 0
    val occupied = queue.activeCount - detached
    init {
        require(active.size == queue.activeCount && occupied in 0..limit)
        require(!detachSeeds || active.all { it.seeder != null })
    }
    val startsNow = occupied < limit
    val position = queue.rows.indexOfFirst { it.gid == gid } + 1
    val size = queue.rows.size
    val target get() = requireNotNull(queue.rows[position - 1].torrent)

    val candidates = active.filterNot { it.metadataPending || detachSeeds && it.seeder == true }.sortedBy { it.gid }

    // RequestGroupMan 1.37.0 prepends a paused registration. No other waiting
    // row (including non-BitTorrent downloads) may change or move.
    fun confirmsPause(other: Aria2Admission, job: Aria2Rpc.Torrent): Boolean {
        val front = other.queue.rows.firstOrNull()?.torrent ?: return false
        return owner === other.owner && gid == other.gid && limit == other.limit &&
            detachSeeds == other.detachSeeds && job in candidates && other.active == active - job && other.held == held + job.gid &&
            front.stableRegistration() == job.copy(state = Aria2Rpc.State.PAUSED) &&
            other.queue.copy(rows = other.queue.rows.drop(1)) == queue.copy(activeCount = queue.activeCount - 1)
    }

    fun matches(other: Aria2Admission, changed: Aria2Rpc.State? = null): Boolean {
        if (detachSeeds != other.detachSeeds || owner !== other.owner || gid != other.gid || limit != other.limit || held != other.held) return false
        if (changed == Aria2Rpc.State.ACTIVE) {
            val started = other.active.singleOrNull { it.gid == gid } ?: return false
            return startsNow && other.active == active + started &&
                other.queue == queue.copy(activeCount = queue.activeCount + 1, rows = queue.rows.filterNot { it.gid == gid })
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

internal fun Aria2Rpc.Torrent.stableRegistration() = copy(completedBytes = 0, uploadedBytes = 0,
    downloadBytesPerSecond = 0, uploadBytesPerSecond = 0)
