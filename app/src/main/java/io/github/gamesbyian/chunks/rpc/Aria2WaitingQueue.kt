package io.github.gamesbyian.chunks.rpc

import io.github.gamesbyian.chunks.l10n.Message
import io.github.gamesbyian.chunks.l10n.message

/** Absolute positions in the exact complete native waiting list, including other downloads. */
internal enum class Aria2QueueMove(private val labelMessage: Message) {
    FRONT(message("common.move_to_front", "Move to front")), EARLIER(message("common.move_one_position_earlier", "Move one position earlier")), LATER(message("common.move_one_position_later", "Move one position later")), BACK(message("common.move_to_back",
        "Move to back"));
    val label: String get() = labelMessage.text
}

internal data class Aria2WaitingQueue internal constructor(
    val activeCount: Int, val stoppedCount: Int, val rows: List<Row>,
    private val activeSeeds: Set<Aria2Rpc.Torrent> = emptySet(),
    /** Every active GID with its info hash, if it has one. Null when the active jobs could not be read twice alike. */
    private val active: Map<String, String?>? = null
) {
    data class Row(val gid: String, val torrent: Aria2Rpc.Torrent?, val state: Aria2Rpc.State,
        private val directory: String, private val total: Long, private val completed: Long, private val uploaded: Long) {
        override fun toString() = "aria2 waiting job (redacted)"
    }

    val allActiveVerifiedSeeds get() = activeCount == activeSeeds.size
    val mayChange: Boolean get() = active?.size == activeCount && rows.size > 1
    /** Waiting jobs start by themselves, from the front, as soon as an active one ends. */
    val startsByItself: Boolean get() = rows.any { it.state == Aria2Rpc.State.WAITING }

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
