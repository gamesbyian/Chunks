package io.github.gamesbyian.chunks.engine

import org.libtorrent4j.Priority
import org.libtorrent4j.TorrentHandle
import org.libtorrent4j.TorrentInfo
import org.libtorrent4j.TorrentStatus

/** Optional observations fail independently of the native verified bitfield.
 * Download queue entries are reduced to scalar counts before another JNI query. */
internal object LocalNativePieceEvidence {
    fun blocks(handle: TorrentHandle, native: TorrentStatus): List<LocalVerifiedPieceMap.BlockState>? =
        try {
            // libtorrent may free its picker when a job stops or seeds.
            if (native.state() != TorrentStatus.State.DOWNLOADING ||
                native.flags().and_(org.libtorrent4j.TorrentFlags.PAUSED).non_zero()) null
            else handle.getDownloadQueue().map { row ->
                LocalVerifiedPieceMap.BlockState(row.pieceIndex(), row.blocksInPiece(), row.writing(),
                    row.finished(), row.requested())
            }
        } catch (_: Exception) { null }

    fun availability(handle: TorrentHandle, native: TorrentStatus): IntArray? = try {
        if (native.numPeers() > 0 &&
            !native.flags().and_(org.libtorrent4j.TorrentFlags.PAUSED).non_zero()) handle.pieceAvailability()
        else null
    } catch (_: Exception) { null }

    fun layout(handle: TorrentHandle, info: TorrentInfo, pieces: Int): LocalPieceLayoutEvidence? {
        return try {
            val storage = info.files()
            val count = storage.numFiles()
            if (count !in 1..20_000) return null
            val priorities = handle.filePriorities()
            if (priorities.size != count) return null
            val layout = LocalSharedPieces.Layout(storage.pieceLength().toLong(), pieces,
                LongArray(count, storage::fileOffset), LongArray(count, storage::fileSize),
                BooleanArray(count, storage::padFileAt))
            LocalPieceLayoutEvidence.from(layout) { priorities[it] != Priority.IGNORE }
        } catch (_: Exception) { null }
    }
}
