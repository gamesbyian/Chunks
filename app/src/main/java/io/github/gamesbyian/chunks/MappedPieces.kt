package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.media.inspection.MediaByteSource
import io.github.gamesbyian.chunks.rpc.LocalMetainfoPreview
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoFile
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import io.github.gamesbyian.chunks.rpc.TorrentV2Definition
import io.github.gamesbyian.chunks.rpc.TorrentV2Piece
import java.io.IOException
import java.security.MessageDigest
import io.github.gamesbyian.chunks.l10n.tr

/** One piece at a time: name it, feed its bytes in order, then ask whether they are the torrent's. */
internal interface PieceSum {
    fun begin(piece: Int)
    fun update(bytes: ByteArray, offset: Int, count: Int)
    fun matches(): Boolean
}

/**
 * A torrent's files laid end to end, and how each piece of that range is proven. A v2 or hybrid torrent's files
 * each start on a piece boundary, so the gaps are padding entries that are never read.
 */
internal class MappedPieces private constructor(
    val layout: List<TorrentMetainfoFile>, val pieceLength: Long, val total: Long,
    /** The files' own bytes, without padding a v2 layout implies. */
    val payload: Long,
    private val fileEnds: LongArray = endsOf(layout),
    private val sums: () -> PieceSum
) {
    val count = ((total + pieceLength - 1) / pieceLength).toInt()
    fun sum(): PieceSum = sums()

    fun fileStart(index: Int): Long = if (index == 0) 0L else fileEnds[index - 1]
    fun fileEnd(index: Int): Long = fileEnds[index]

    /** First file ending after this offset. Equal boundaries can include empty files. */
    fun firstFileWithBytesAtOrAfter(offset: Long): Int {
        var first = 0
        var after = fileEnds.size
        while (first < after) {
            val middle = (first + after) ushr 1
            if (fileEnds[middle] <= offset) first = middle + 1 else after = middle
        }
        return first
    }

    /** Bytes of real files within a range. Padding is never read. */
    fun realBytes(from: Long, end: Long): Long {
        if (from >= end) return 0L
        var bytes = 0L
        for (index in firstFileWithBytesAtOrAfter(from) until layout.size) {
            val start = fileStart(index)
            if (start >= end) break
            if (!layout[index].padding) bytes += minOf(fileEnd(index), end) - maxOf(start, from)
        }
        return bytes
    }

    /** Whether a piece holds bytes of files outside [ready], so this device cannot prove it. */
    fun lacks(piece: Int, ready: Set<Int>): Boolean {
        val from = piece * pieceLength
        val end = from + pieceLength
        for (index in firstFileWithBytesAtOrAfter(from) until layout.size) {
            if (fileStart(index) >= end) break
            val file = layout[index]
            if (file.sizeBytes > 0 && !file.padding && index !in ready) return true
        }
        return false
    }

    /** The same files, under the names the client gave them. */
    fun named(names: Map<Int, String>) = if (names.isEmpty()) this else
        MappedPieces(layout.mapIndexed { index, file -> names[index]?.let { file.copy(path = it) } ?: file }, pieceLength, total, payload, fileEnds, sums)

    /** Parsed definition only. Each candidate still opens and verifies its own files. */
    class V1Review private constructor(val preview: LocalMetainfoPreview, internal val pieces: MappedPieces) {
        fun forTopic(hash: String): MappedPieces? = pieces.takeIf { preview.infoHashV1.equals(hash, ignoreCase = true) }

        companion object {
            fun read(metainfo: ByteArray, hash: String): V1Review? {
                val plan = TorrentMetainfoReader.v1PieceLayout(metainfo)
                val preview = plan.preview
                if (!preview.infoHashV1.equals(hash, ignoreCase = true)) return null
                val layout = preview.files.ifEmpty { listOf(TorrentMetainfoFile(preview.name, preview.sizeBytes, false)) }
                return V1Review(preview, MappedPieces(layout, preview.pieceLength, preview.sizeBytes, preview.sizeBytes) {
                    V1Sum(plan.digests)
                })
            }
        }
    }

    companion object {
        private fun endsOf(layout: List<TorrentMetainfoFile>): LongArray {
            var end = 0L
            return LongArray(layout.size) { index ->
                end += layout[index].sizeBytes
                end
            }
        }

        fun v1(metainfo: ByteArray, hash: String): MappedPieces? = V1Review.read(metainfo, hash)?.pieces

        fun v2(definition: TorrentV2Definition): MappedPieces {
            val layout = ArrayList<TorrentMetainfoFile>()
            val owners = ArrayList<Pair<Int, Int>>()
            var at = 0L
            var payload = 0L
            definition.files.forEachIndexed { index, file ->
                val gap = if (file.length == 0L) 0L else Math.floorMod(-at, definition.pieceLength)
                if (gap > 0) layout += TorrentMetainfoFile("", gap, true)
                at = Math.addExact(at, gap)
                if (file.length > 0) owners += index to Math.toIntExact(at / definition.pieceLength)
                layout += TorrentMetainfoFile(definition.declaredBackingPath(file), file.length, false)
                at = Math.addExact(at, file.length)
                payload += file.length
            }
            Math.toIntExact(at / definition.pieceLength + 1)
            return MappedPieces(layout, definition.pieceLength, at, payload) { V2Sum(definition, owners) }
        }
    }

    private class V1Sum(private val digests: ByteArray) : PieceSum {
        private val sha = MessageDigest.getInstance("SHA-1")
        private var piece = 0
        override fun begin(piece: Int) { this.piece = piece; sha.reset() }
        override fun update(bytes: ByteArray, offset: Int, count: Int) = sha.update(bytes, offset, count)
        override fun matches() = (piece + 1) * 20 <= digests.size &&
            sha.digest().contentEquals(digests.copyOfRange(piece * 20, piece * 20 + 20))
    }

    private class V2Sum(private val definition: TorrentV2Definition, private val owners: List<Pair<Int, Int>>) : PieceSum {
        private var sum: TorrentV2Piece.Sum? = null
        override fun begin(piece: Int) {
            val at = owners.binarySearchBy(piece) { it.second }.let { if (it >= 0) it else -it - 2 }
            sum = owners.getOrNull(at)?.let { (file, first) -> definition.piece(file, (piece - first).toLong())?.sum() }
        }
        override fun update(bytes: ByteArray, offset: Int, count: Int) { sum?.update(bytes, offset, count) }
        override fun matches() = sum?.matches() == true
    }
}

/**
 * One file for one receiving app. Small pieces are read together, so a request does not reopen the document for
 * each one. A piece too large to hold is read through once and matched to the torrent; each block of it is then
 * read again on demand and must equal what that pass saw.
 */
internal fun MappedPieces.checkedReader(
    origin: Long, size: Long, allowed: () -> Boolean,
    /** Pieces with bytes of files that are not there. Theirs pass unchecked, and the person was told so. */
    unproven: (Int) -> Boolean = { false },
    read: (start: Long, count: Long, sum: ((ByteArray, Int) -> Unit)?, into: ByteArray?, check: () -> Unit) -> Unit
): MediaByteSource {
    val held = pieceLength <= RemotePathMapper.MAX_HELD_PIECE
    val block = if (held) (maxOf(1L, HANDOFF_BLOCK / pieceLength) * pieceLength).toInt() else HANDOFF_BLOCK
    val witnesses = HashMap<Long, ByteArray>()
    return VerifiedMediaReader(size, origin, total, block, allowed, Long.MAX_VALUE) { _, start, count, check ->
        val bytes = ByteArray(count)
        val sum = sum()
        if (held) {
            read(start, count.toLong(), null, bytes, check)
            var at = 0
            while (at < count) {
                val length = minOf(pieceLength, (count - at).toLong()).toInt()
                sum.begin(((start + at) / pieceLength).toInt())
                sum.update(bytes, at, length)
                if (!sum.matches() && !unproven(((start + at) / pieceLength).toInt())) throw IOException(tr("common.mapped_piece_changed",
                    "Mapped piece changed"))
                at += length
            }
        } else {
            val sha = MessageDigest.getInstance("SHA-256")
            if (start !in witnesses) {
                val piece = start / pieceLength
                val from = piece * pieceLength
                val fresh = HashMap<Long, ByteArray>()
                var position = from
                sum.begin(piece.toInt())
                read(from, minOf(pieceLength, total - from), { buffer, n ->
                    sum.update(buffer, 0, n)
                    var at = 0
                    while (at < n) {
                        val take = minOf((n - at).toLong(), block - position % block).toInt()
                        sha.update(buffer, at, take)
                        at += take
                        position += take
                        if (position % block == 0L) fresh[position - block] = sha.digest()
                    }
                }, null, check)
                if (position % block != 0L) fresh[position - position % block] = sha.digest()
                if (!sum.matches() && !unproven(piece.toInt())) throw IOException(tr("common.mapped_piece_changed", "Mapped piece changed"))
                witnesses += fresh
            }
            read(start, count.toLong(), null, bytes, check)
            if (!sha.digest(bytes).contentEquals(witnesses[start])) throw IOException(tr("common.mapped_piece_changed",
                "Mapped piece changed"))
        }
        bytes
    }
}

private const val HANDOFF_BLOCK = 1024 * 1024

/** Blocks must line up with pieces, so an oversized piece has to be a whole number of them. */
internal fun MappedPieces.handoffReadable(): Boolean =
    pieceLength in 1L..RemotePathMapper.MAX_HELD_PIECE || pieceLength in 1L..Int.MAX_VALUE.toLong() && pieceLength % HANDOFF_BLOCK == 0L
