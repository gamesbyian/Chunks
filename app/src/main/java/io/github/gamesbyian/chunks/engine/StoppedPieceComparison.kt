package io.github.gamesbyian.chunks.engine

import io.github.gamesbyian.chunks.model.TorrentIdentity
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import io.github.gamesbyian.chunks.rpc.TorrentV2Definition
import java.security.MessageDigest

/** Point-in-time evidence for stopped single-file jobs. No staged bytes or native handles escape. */
internal class StoppedPieceComparison private constructor(
    val identity: TorrentIdentity,
    val name: String,
    val size: Int,
    private val width: Int,
    private val signatures: ByteArray,
    private val hybrid: TorrentV2Definition?
) {
    val count = signatures.size / 20
    private fun start(piece: Int) = piece * width
    private fun end(piece: Int) = minOf(size.toLong(), start(piece).toLong() + width).toInt()

    private fun matches(bytes: ByteArray, piece: Int, digest: MessageDigest): Boolean {
        val from = start(piece)
        val to = end(piece)
        digest.update(bytes, from, to - from)
        if (!MessageDigest.isEqual(digest.digest(), signatures.copyOfRange(piece * 20, piece * 20 + 20))) return false
        if (hybrid == null) return true
        val range = hybrid.piece(0, piece.toLong()) ?: return false
        return range.offsetInFile == from.toLong() && range.length == to - from &&
            range.matchesBlocks { offset, block, length ->
                bytes.copyInto(block, 0, from + offset, from + offset + length)
            }
    }

    data class Evidence(val present: Int, val missing: Int, val compatible: Int, val pieces: List<Int>)

    /** Independently prove native have-bits against disk. A disagreement invalidates the sample. */
    fun compare(
        source: StoppedPieceComparison, sourceBytes: ByteArray, sourceHave: List<Boolean>,
        targetBytes: ByteArray, targetHave: List<Boolean>, cancelled: () -> Boolean
    ): Evidence? {
        if (source.identity.v1 == identity.v1 || source.size != size || sourceBytes.size != size ||
            targetBytes.size != size || sourceHave.size != source.count || targetHave.size != count ||
            sourceHave.none { it } || sourceHave.all { it } || targetHave.all { it }) return null
        val digest = MessageDigest.getInstance("SHA-1")
        for (i in sourceHave.indices) {
            if (cancelled() || sourceHave[i] != source.matches(sourceBytes, i, digest)) return null
        }
        var present = 0
        var compatible = 0
        val candidates = mutableListOf<Int>()
        for (i in targetHave.indices) {
            if (cancelled() || targetHave[i] != matches(targetBytes, i, digest)) return null
            val from = start(i)
            val to = end(i)
            if (targetHave[i]) {
                present += to - from
            } else if ((from / source.width..(to - 1) / source.width).all { sourceHave[it] } &&
                matches(sourceBytes, i, digest)) {
                candidates += i
                compatible += to - from
            }
        }
        return if (cancelled()) null else Evidence(present, size - present, compatible, candidates.toList())
    }

    companion object {
        const val LIMIT = 8 * 1024 * 1024

        fun review(bytes: ByteArray, identity: TorrentIdentity): StoppedPieceComparison? {
            val preview = TorrentMetainfoReader.reviewForAdd(bytes)
            if (preview.infoHashV1 != identity.v1 || preview.v2InfoHash != identity.v2 || preview.isPrivate ||
                preview.files.isNotEmpty() || preview.sizeBytes !in 1L..LIMIT.toLong() ||
                preview.pieceLength !in 16_384L..Int.MAX_VALUE.toLong()) return null
            val hybrid = identity.v2?.let { TorrentMetainfoReader.inspectV2(bytes) }
            return StoppedPieceComparison(identity, preview.name, preview.sizeBytes.toInt(),
                preview.pieceLength.toInt(), TorrentMetainfoReader.reviewedPieceHashes(bytes, preview), hybrid)
        }
    }
}
