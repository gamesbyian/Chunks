package io.github.gamesbyian.chunks.rpc

import java.io.IOException
import org.json.JSONArray

internal enum class TransmissionQueueMove(val method: String) {
    FRONT("queue-move-top"),
    EARLIER("queue-move-up"),
    LATER("queue-move-down"),
    BACK("queue-move-bottom")
}

/** One bounded, complete, ordered observation from a single authenticated client. */
@ConsistentCopyVisibility
internal data class TransmissionQueueRoster private constructor(private val rows: List<Row>) {
    private data class Row(val hash: String, val id: Long, val status: Long, val place: String)

    val size get() = rows.size
    val allStopped get() = rows.all { it.status == 0L }

    fun position(hash: String): Int? = rows.indexOfFirst { it.hash == hash }
        .takeIf { it >= 0 }?.plus(1)

    fun move(hash: String, move: TransmissionQueueMove): TransmissionQueueRoster? {
        val current = position(hash) ?: return null
        val target = targetPosition(current, move)
        if (!allStopped || current == target) return null
        val reordered = rows.toMutableList()
        val selected = reordered.removeAt(current - 1)
        reordered.add(target - 1, selected)
        return TransmissionQueueRoster(reordered.toList())
    }

    fun targetPosition(current: Int, move: TransmissionQueueMove): Int = when (move) {
        TransmissionQueueMove.FRONT -> 1
        TransmissionQueueMove.EARLIER -> maxOf(1, current - 1)
        TransmissionQueueMove.LATER -> minOf(size, current + 1)
        TransmissionQueueMove.BACK -> size
    }

    companion object {
        const val MAX_ROWS = 512

        fun read(torrents: JSONArray): TransmissionQueueRoster {
            if (torrents.length() > MAX_ROWS) throw IOException("Transmission queue exceeds review limit")
            val ordered = arrayOfNulls<Row>(torrents.length())
            val hashes = HashSet<String>()
            val ids = HashSet<Long>()
            for (i in 0 until torrents.length()) {
                val row = torrents.optJSONObject(i) ?: throw IOException("Invalid Transmission queue row")
                val position = row.exactFileInteger("queuePosition")?.takeIf { it in 0 until ordered.size.toLong() }
                    ?.toInt() ?: throw IOException("Incomplete Transmission queue order")
                val hash = ClientHashes.requireHash(row.opt("hashString") as? String
                    ?: throw IOException("Invalid Transmission queue hash"))
                val id = row.exactFileInteger("id")?.takeIf { it > 0 } ?: throw IOException("Invalid queue job ID")
                val status = row.exactFileInteger("status")?.takeIf { it in 0..6 }
                    ?: throw IOException("Unknown queue job state")
                val place = row.exactFilePath("downloadDir")
                if (ordered[position] != null || !hashes.add(hash) || !ids.add(id))
                    throw IOException("Ambiguous Transmission queue identity")
                ordered[position] = Row(hash, id, status, place)
            }
            return TransmissionQueueRoster(ordered.map { requireNotNull(it) })
        }
    }
}
