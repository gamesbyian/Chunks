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
    private val signatures: ByteArray?,
    private val v2: TorrentV2Definition?
) {
    val count = (size - 1) / width + 1
    private fun start(piece: Int) = piece * width
    private fun end(piece: Int) = minOf(size.toLong(), start(piece).toLong() + width).toInt()

    private fun matches(bytes: ByteArray, piece: Int, digest: MessageDigest): Boolean {
        val from = start(piece)
        val to = end(piece)
        if (signatures != null) {
            digest.update(bytes, from, to - from)
            if (!MessageDigest.isEqual(digest.digest(), signatures.copyOfRange(piece * 20, piece * 20 + 20))) return false
        }
        if (v2 == null) return true
        val range = v2.piece(0, piece.toLong()) ?: return false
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
        if (source.identity.legacyLocator() == identity.legacyLocator() || sourceBytes.size != source.size ||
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
            } else if (to <= source.size && (from / source.width..(to - 1) / source.width).all { sourceHave[it] } &&
                matches(sourceBytes, i, digest)) {
                candidates += i
                compatible += to - from
            }
        }
        return if (cancelled()) null else Evidence(present, size - present, compatible, candidates.toList())
    }

    /** Never stage an unverified source or target range. Reject a zero fill that would
     * silently produce a different valid piece map than the one the user approved. */
    fun reconstruct(source: ByteArray, target: ByteArray, have: List<Boolean>, evidence: Evidence,
                    cancelled: () -> Boolean): ByteArray? {
        if (source.size !in 1..LIMIT || target.size != size || have.size != count ||
            evidence.compatible !in 1..evidence.missing || evidence.present <= 0 ||
            evidence.present + evidence.missing != size) return null
        val copy = ByteArray(size)
        val expected = have.toMutableList()
        var retained = 0
        var gained = 0
        for (piece in have.indices) {
            if (cancelled()) return null
            if (have[piece]) {
                target.copyInto(copy, start(piece), start(piece), end(piece))
                retained += end(piece) - start(piece)
            }
        }
        for (piece in evidence.pieces) {
            if (cancelled() || piece !in 0 until count || expected[piece] || end(piece) > source.size) return null
            source.copyInto(copy, start(piece), start(piece), end(piece))
            gained += end(piece) - start(piece)
            expected[piece] = true
        }
        return copy.takeIf { retained == evidence.present && gained == evidence.compatible &&
            verifiedMap(it, expected, cancelled) }
    }

    fun verifiedMap(bytes: ByteArray, expected: List<Boolean>, cancelled: () -> Boolean): Boolean {
        if (bytes.size != size || expected.size != count) return false
        val digest = MessageDigest.getInstance("SHA-1")
        return expected.indices.all { !cancelled() && matches(bytes, it, digest) == expected[it] }
    }

    companion object {
        const val LIMIT = 8 * 1024 * 1024

        fun review(bytes: ByteArray, identity: TorrentIdentity): StoppedPieceComparison? {
            val preview = TorrentMetainfoReader.reviewLocalFile(bytes)
            if (preview.infoHashV1 != identity.v1 || preview.v2InfoHash != identity.v2 || preview.isPrivate ||
                preview.sizeBytes !in 1L..LIMIT.toLong() ||
                preview.pieceLength !in 16_384L..Int.MAX_VALUE.toLong()) return null
            val v2 = identity.v2?.let { TorrentMetainfoReader.inspectV2(bytes) }
            val signatures = if (preview is io.github.gamesbyian.chunks.rpc.TorrentMetainfoPreview) {
                if (preview.files.isNotEmpty()) return null
                TorrentMetainfoReader.reviewedPieceHashes(bytes, preview)
            } else {
                if (v2 == null || preview.files.singleOrNull()?.path != preview.name) return null
                null
            }
            return StoppedPieceComparison(identity, preview.name, preview.sizeBytes.toInt(),
                preview.pieceLength.toInt(), signatures, v2)
        }
    }
}
