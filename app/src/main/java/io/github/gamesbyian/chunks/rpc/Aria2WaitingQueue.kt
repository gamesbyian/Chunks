package io.github.gamesbyian.chunks.rpc

/** Absolute positions in the exact complete native waiting list, including other downloads. */
internal enum class Aria2QueueMove(val label: String) {
    FRONT("Move to front"), EARLIER("Move one position earlier"), LATER("Move one position later"), BACK("Move to back")
}

internal data class Aria2WaitingQueue internal constructor(
    val activeCount: Int, val stoppedCount: Int, val rows: List<Row>,
    private val activeSeeds: Set<Aria2Rpc.Torrent> = emptySet()
) {
    data class Row(val gid: String, val torrent: Aria2Rpc.Torrent?, val state: Aria2Rpc.State,
        private val directory: String, private val total: Long, private val completed: Long, private val uploaded: Long) {
        override fun toString() = "aria2 waiting job (redacted)"
    }

    val allActiveVerifiedSeeds get() = activeCount == activeSeeds.size
    val mayChange: Boolean get() = allActiveVerifiedSeeds && rows.size > 1 && rows.all { it.state == Aria2Rpc.State.PAUSED }

    fun target(position: Int, move: Aria2QueueMove): Int? {
        if (!mayChange || position !in 1..rows.size || rows[position - 1].torrent == null) return null
        return when (move) {
            Aria2QueueMove.FRONT -> 1
            Aria2QueueMove.EARLIER -> position - 1
            Aria2QueueMove.LATER -> position + 1
            Aria2QueueMove.BACK -> rows.size
        }.takeIf { it in 1..rows.size && it != position }
    }

    fun moved(row: Row, target: Int): Aria2WaitingQueue {
        val ordered = rows.toMutableList().apply { remove(row); add(target - 1, row) }
        return copy(rows = ordered)
    }

    override fun toString() = "aria2 waiting queue (redacted)"
}
