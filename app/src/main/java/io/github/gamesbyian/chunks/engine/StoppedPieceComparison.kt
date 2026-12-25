package io.github.gamesbyian.chunks.engine

import io.github.gamesbyian.chunks.model.TorrentIdentity
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import io.github.gamesbyian.chunks.rpc.TorrentV2Definition
import io.github.gamesbyian.chunks.rpc.TorrentV2Piece
import java.security.MessageDigest

/** Point-in-time evidence for one file in each stopped job. No staged bytes or native handles escape. */
internal class StoppedPieceComparison private constructor(
    val identity: TorrentIdentity,
    val name: String,
    val size: Long,
    private val width: Int,
    private val signatures: ByteArray?,
    private val v2: TorrentV2Definition?,
    private val member: Int = 0,
    val firstNativePiece: Int = 0,
    private val v1TailPad: Int = 0
) {
    /** Only a grouping hint. Every assembled byte must still verify under every contributing definition. */
    internal val memberRoot: String? get() = v2?.files?.get(member)?.piecesRoot
    val count = ((size - 1) / width + 1).toInt()
    private fun start(piece: Int): Long = piece.toLong() * width
    private fun end(piece: Int) = minOf(size, start(piece) + width)
    private fun length(piece: Int) = (end(piece) - start(piece)).toInt()

    /** One reviewed donor piece at its reviewed offset. The caller must still pass it to [verifiesPiece]. */
    fun donorPiece(donor: PieceBytes, evidence: Evidence, index: Int): ByteArray {
        val length = length(index)
        return ByteArray(length).also { donor.read(evidence.shiftedOffsets[index] ?: start(index), it, 0, length) }
    }

    /** These exact bytes are this whole piece under every hash its definition declares. */
    fun verifiesPiece(piece: ByteArray, index: Int): Boolean =
        index in 0 until count && piece.size == length(index) &&
            matches(PieceBytes.Memory(piece), index, MessageDigest.getInstance("SHA-1"), 0L)

    /** Comparable only for identical grids with no virtual padding in any SHA-1 input. */
    internal fun v1MemberKey(): Pair<Int, String>? {
        if (identity.v1 == null || size > SEARCH_LIMIT || v1TailPad != 0) return null
        if (signatures != null) return width to signatures.toHexString()
        val hashes = StringBuilder(count * 40)
        for (i in 0 until count) {
            hashes.append(v2?.piece(member, i.toLong())?.unpaddedV1Key() ?: return null)
        }
        return width to hashes.toString()
    }

    fun pieceBytes(index: Int): Int = length(index)

    fun missingBytes(have: List<Boolean>): Long? {
        if (have.size != count) return null
        return have.indices.sumOf { if (have[it]) 0L else end(it) - start(it) }
    }

    /** A complete member used to recover another definition must also prove its own pieces. */
    fun verifiesWholeFile(bytes: PieceBytes, cancelled: () -> Boolean): Boolean {
        if (size > SEARCH_LIMIT || bytes.size != size) return false
        val sha1 = MessageDigest.getInstance("SHA-1")
        val buffer = ByteArray(PieceBytes.BLOCK)
        return (0 until count).all { !cancelled() && matches(bytes, it, sha1, buffer = buffer) }
    }

    /** One file put together from verified ranges of several partial copies, read from them as needed. */
    class Combined(size: Long) : PieceBytes(size) {
        private class Range(var end: Long, val source: PieceBytes)
        // Exact ranges by start. A v1 piece may begin at any byte, and its neighbours prove nothing.
        private val ranges = java.util.TreeMap<Long, Range>()
        private var covered = 0L
        val complete: Boolean get() = covered == size

        /** False when [bytes] disagrees with a range another copy already supplied. */
        internal fun add(bytes: PieceBytes, start: Long, end: Long): Boolean {
            // A partial copy may be shorter than the finished file.
            require(start in 0..end && end <= size && end <= bytes.size)
            var at = start
            while (at < end) {
                val prior = ranges.floorEntry(at)?.value
                if (prior != null && prior.end > at) {
                    val stop = minOf(end, prior.end)
                    val held = ByteArray(minOf(BLOCK.toLong(), stop - at).toInt())
                    val offered = ByteArray(held.size)
                    while (at < stop) {
                        val length = minOf(held.size.toLong(), stop - at).toInt()
                        prior.source.read(at, held, 0, length)
                        bytes.read(at, offered, 0, length)
                        for (i in 0 until length) if (held[i] != offered[i]) return false
                        at += length
                    }
                } else {
                    val stop = minOf(end, ranges.higherKey(at) ?: end)
                    if (prior != null && prior.end == at && prior.source === bytes) prior.end = stop
                    else ranges[at] = Range(stop, bytes)
                    covered += stop - at
                    at = stop
                }
            }
            return true
        }

        override fun read(offset: Long, into: ByteArray, at: Int, length: Int) {
            require(offset >= 0 && length >= 0 && offset <= size - length)
            var done = 0
            while (done < length) {
                val here = offset + done
                val range = requireNotNull(ranges.floorEntry(here)?.value?.takeIf { it.end > here })
                val count = minOf((length - done).toLong(), range.end - here).toInt()
                range.source.read(here, into, at + done, count)
                done += count
            }
        }
    }

    /** Only combine native-verified ranges at their original file offsets. Never credit a gap. */
    fun contributeToLayer(bytes: PieceBytes, have: List<Boolean>, output: Combined, cancelled: () -> Boolean): Boolean =
        output.size == size && size <= SEARCH_LIMIT && matchesMap(bytes, have, cancelled) &&
            have.indices.all { !have[it] || !cancelled() && output.add(bytes, start(it), end(it)) }

    private fun matches(bytes: PieceBytes, piece: Int, digest: MessageDigest, from: Long = start(piece),
                        buffer: ByteArray = ByteArray(PieceBytes.BLOCK)): Boolean {
        val length = length(piece)
        if (from < 0 || from > bytes.size - length) return false
        val to = from + length
        if (signatures != null) {
            bytes.update(digest, from, to, buffer)
            if (v1TailPad > 0 && piece == count - 1) {
                var remaining = v1TailPad
                while (remaining > 0) {
                    val n = minOf(remaining, ZERO_BLOCK.size)
                    digest.update(ZERO_BLOCK, 0, n)
                    remaining -= n
                }
            }
            if (!MessageDigest.isEqual(digest.digest(), signatures.copyOfRange(piece * 20, piece * 20 + 20))) return false
        }
        if (v2 == null) return true
        val range = v2.piece(member, piece.toLong()) ?: return false
        return range.offsetInFile == start(piece) && range.length == length &&
            range.matchesBlocks { offset, block, length -> bytes.read(from + offset, block, 0, length) }
    }

    data class Evidence(val present: Long, val missing: Long, val compatible: Long, val pieces: List<Int>,
                        val shiftedOffsets: Map<Int, Long> = emptyMap()) {
        // A destination contributing no verified bytes must be independently reconstructible in full.
        val recoverable get() = compatible in 1..missing && (present > 0 || present == 0L && compatible == missing)
    }

    /** Metadata hints only. A hybrid still needs both hashes checked against real bytes at review. */
    fun suggestedBytes(source: StoppedPieceComparison, sourceHave: List<Boolean>, targetHave: List<Boolean>): Long =
        bytesFor(suggestedPieces(source, sourceHave, targetHave))

    private fun bytesFor(bits: java.util.BitSet): Long {
        val last = if (bits[count - 1]) 1 else 0
        return (bits.cardinality() - last).toLong() * width + last * (size - start(count - 1))
    }

    data class Coverage(val missing: Long, val matched: Long, val activeMatched: Long?, val gaps: List<IntRange>,
                        val gapCount: Int)

    /** Union only the displayed candidates. Count a busy piece once, including its actual short tail.
     * Activity refers to whole pieces with block activity, never the number of bytes downloaded. */
    fun coverage(have: List<Boolean>, displayed: List<java.util.BitSet>, active: java.util.BitSet?): Coverage? {
        val missing = missingBytes(have) ?: return null
        val unmatched = java.util.BitSet(count)
        for (i in have.indices) if (!have[i]) unmatched.set(i)
        val union = java.util.BitSet(count)
        displayed.forEach { union.or(it) }
        if (union.length() > count) return null
        val matched = bytesFor(union)
        unmatched.andNot(union)
        if (matched + bytesFor(unmatched) != missing) return null
        val busy = active?.let { union.and(it); bytesFor(union) }
        val gaps = mutableListOf<IntRange>()
        var ranges = 0
        var i = unmatched.nextSetBit(0)
        while (i >= 0) {
            val end = unmatched.nextClearBit(i)
            if (ranges++ < 8) gaps += (firstNativePiece + i) until (firstNativePiece + end)
            i = unmatched.nextSetBit(end)
        }
        return Coverage(missing, matched, busy, gaps, ranges)
    }

    // Keep complementary files ahead of duplicate alternatives in the bounded result list.
    fun <T> rank(candidates: List<Pair<T, java.util.BitSet>>): List<Triple<T, Long, Long>> {
        val remaining = candidates.sortedByDescending { bytesFor(it.second) }.toMutableList()
        val covered = java.util.BitSet(count)
        return buildList {
            while (remaining.isNotEmpty() && size < 32) {
                fun extra(bits: java.util.BitSet): Long {
                    val fresh = bits.clone() as java.util.BitSet
                    fresh.andNot(covered)
                    return bytesFor(fresh)
                }
                val best = remaining.indices.maxBy { extra(remaining[it].second) }
                val (file, matches) = remaining.removeAt(best)
                add(Triple(file, bytesFor(matches), extra(matches)))
                covered.or(matches)
            }
        }
    }

    fun suggestedPieces(source: StoppedPieceComparison, sourceHave: List<Boolean>,
                        targetHave: List<Boolean>): java.util.BitSet {
        val matches = java.util.BitSet(count)
        if (source.identity.legacyLocator() == identity.legacyLocator() || sourceHave.size != source.count ||
            targetHave.size != count || sourceHave.none { it }) return matches
        val sameRoot = v2?.files?.get(member)?.piecesRoot?.let {
            it == source.v2?.files?.get(source.member)?.piecesRoot && size == source.size
        } == true
        // Prefer Merkle evidence when both sides have it. A hybrid SHA-1 that
        // includes virtual padding cannot describe a standalone v1 file range.
        val useMerkle = v2 != null && source.v2 != null
        fun StoppedPieceComparison.key(index: Int): String? =
            if (index == count - 1 && v1TailPad != 0) null
            else v2?.piece(member, index.toLong())?.let { if (useMerkle) it.rootKey() else it.unpaddedV1Key() }
                ?: signatures?.copyOfRange(index * 20, index * 20 + 20)?.toHexString()
        val complete = buildSet {
            if (width == source.width) {
                for (i in sourceHave.indices) if (sourceHave[i] && source.end(i) - source.start(i) == width.toLong())
                    source.key(i)?.let { add(it) }
            } else if (v2 != null && source.v2 != null && width > source.width) {
                // Same grid as compare(). A missing constituent piece invalidates the entire window.
                for (window in 0 until (source.size / width).toInt()) {
                    val from = window.toLong() * width
                    val pieces = (from / source.width).toInt()..((from + width - 1) / source.width).toInt()
                    if (pieces.all { sourceHave[it] })
                        source.v2.completeWindowRoot(source.member, from, width)?.let { add(it) }
                }
            }
        }
        for (index in targetHave.indices) {
            if (targetHave[index]) continue
            val from = start(index)
            val to = end(index)
            val covered = sameRoot && ((from / source.width).toInt()..((to - 1) / source.width).toInt()).all { sourceHave[it] }
            val hash = key(index) ?: continue
            val aligned = (from / source.width).toInt()
            val sameRange = from % source.width == 0L && sourceHave.getOrNull(aligned) == true &&
                source.end(aligned) == to && source.key(aligned) == hash
            if (covered || sameRange || to - from == width.toLong() && hash in complete) matches.set(index)
        }
        return matches
    }

    /** Independently prove native have-bits against disk. A disagreement invalidates the sample. */
    fun compare(
        source: StoppedPieceComparison, sourceBytes: ByteArray, sourceHave: List<Boolean>,
        targetBytes: ByteArray, targetHave: List<Boolean>, cancelled: () -> Boolean
    ): Evidence? = compare(source, PieceBytes.Memory(sourceBytes), sourceHave, PieceBytes.Memory(targetBytes), targetHave, cancelled)

    fun compare(
        source: StoppedPieceComparison, sourceBytes: PieceBytes, sourceHave: List<Boolean>,
        targetBytes: PieceBytes, targetHave: List<Boolean>, cancelled: () -> Boolean
    ): Evidence? {
        if (!reconstructible || targetBytes.size > size) return null
        return scan(source, sourceBytes, sourceHave, targetBytes, targetHave, cancelled)
    }

    fun donorMatches(source: StoppedPieceComparison, sourceBytes: ByteArray, sourceHave: List<Boolean>,
                     targetHave: List<Boolean>, cancelled: () -> Boolean): java.util.BitSet? =
        donorMatches(source, PieceBytes.Memory(sourceBytes), sourceHave, targetHave, cancelled)

    /** A read-only match has no destination disk evidence and cannot approve reconstruction. */
    fun donorMatches(source: StoppedPieceComparison, sourceBytes: PieceBytes, sourceHave: List<Boolean>,
                     targetHave: List<Boolean>, cancelled: () -> Boolean): java.util.BitSet? {
        if (size > SEARCH_LIMIT || count > SEARCH_PIECES) return null
        val matches = scan(source, sourceBytes, sourceHave, null, targetHave, cancelled) ?: return null
        return java.util.BitSet(count).apply { matches.pieces.forEach { set(it) } }
    }

    private fun scan(
        source: StoppedPieceComparison, sourceBytes: PieceBytes, sourceHave: List<Boolean>,
        targetBytes: PieceBytes?, targetHave: List<Boolean>, cancelled: () -> Boolean
    ): Evidence? {
        if (source.size > SEARCH_LIMIT || source.identity.legacyLocator() == identity.legacyLocator() || sourceBytes.size !in 1..source.size ||
            sourceHave.size != source.count || targetHave.size != count ||
            sourceHave.none { it } || targetHave.all { it }) return null
        val digest = MessageDigest.getInstance("SHA-1")
        val buffer = ByteArray(PieceBytes.BLOCK)
        for (i in sourceHave.indices) {
            if (cancelled() || sourceHave[i] != source.matches(sourceBytes, i, digest, buffer = buffer)) return null
        }
        // One bounded pass over disjoint destination-width windows in the reviewed member.
        // Index only complete windows covered by independently confirmed native source pieces.
        fun covered(from: Long, to: Long) = to <= sourceBytes.size &&
            ((from / source.width).toInt()..((to - 1) / source.width).toInt()).all { sourceHave[it] }
        val locations = mutableMapOf<String, Long>()
        val shifted = mutableMapOf<Int, Long>()
        for (window in 0 until (sourceBytes.size / width).toInt()) {
            if (cancelled()) return null
            val offset = window.toLong() * width
            if (!covered(offset, offset + width)) continue
            val key = if (v2 != null) {
                val piece = ByteArray(width).also { sourceBytes.read(offset, it, 0, width) }
                TorrentV2Piece.completePieceKey(piece, 0, width)
            } else {
                sourceBytes.update(digest, offset, offset + width, buffer)
                digest.digest().toHexString()
            }
            locations.putIfAbsent(key, offset)
        }
        var present = 0L
        var compatible = 0L
        val candidates = mutableListOf<Int>()
        for (i in targetHave.indices) {
            if (cancelled() || targetBytes != null &&
                targetHave[i] != matches(targetBytes, i, digest, buffer = buffer)) return null
            val from = start(i)
            val to = end(i)
            if (targetHave[i]) {
                present += to - from
            } else {
                if (!covered(from, to) || !matches(sourceBytes, i, digest, buffer = buffer)) {
                    // Short final pieces still need their original offset. Never pad a donor.
                    if (to - from != width.toLong()) continue
                    val key = v2?.piece(member, i.toLong())?.rootKey()
                        ?: signatures?.copyOfRange(i * 20, i * 20 + 20)?.toHexString() ?: continue
                    val offset = locations[key] ?: continue
                    if (offset == from || !matches(sourceBytes, i, digest, offset, buffer)) continue
                    shifted[i] = offset
                }
                candidates += i
                compatible += to - from
            }
        }
        return if (cancelled()) null else Evidence(present, size - present, compatible, candidates.toList(), shifted.toMap())
    }

    /** Never stage an unverified source or target range. Reject a zero fill that would
     * silently produce a different valid piece map than the one the user approved. */
    fun reconstruct(source: ByteArray, target: ByteArray, have: List<Boolean>, evidence: Evidence,
                    cancelled: () -> Boolean): ByteArray? =
        reconstructFrom({ source }, target, have, evidence, cancelled)

    internal fun reconstructFrom(sourceFor: (Int) -> ByteArray?, target: ByteArray, have: List<Boolean>,
                                 evidence: Evidence, cancelled: () -> Boolean): ByteArray? {
        if (size > LIMIT) return null
        val sources = mutableMapOf<Int, PieceBytes>()
        for (piece in evidence.pieces) sources[piece] = PieceBytes.Memory(sourceFor(piece) ?: return null)
        val image = assembled(sources::get, PieceBytes.Memory(target), have, evidence, cancelled) ?: return null
        return ByteArray(size.toInt()).also { image.read(0, it, 0, it.size) }
    }

    /**
     * The reconstructed file as a view over its donors: retained destination pieces, reviewed donor pieces and
     * zeros for what is still missing. Nothing is copied; the caller keeps every input pinned while reading it.
     * Returned only when every expected piece of that view verifies.
     */
    fun assembled(sourceFor: (Int) -> PieceBytes?, target: PieceBytes, have: List<Boolean>,
                  evidence: Evidence, cancelled: () -> Boolean): PieceBytes? {
        if (!reconstructible || target.size > size || have.size != count || !evidence.recoverable ||
            evidence.present + evidence.missing != size || !evidence.pieces.containsAll(evidence.shiftedOffsets.keys))
            return null
        val from = arrayOfNulls<PieceBytes>(count)
        val offsets = LongArray(count) { start(it) }
        val expected = have.toMutableList()
        var retained = 0L
        var gained = 0L
        for (piece in have.indices) {
            if (!have[piece]) continue
            if (end(piece) > target.size) return null
            from[piece] = target
            retained += end(piece) - start(piece)
        }
        for (piece in evidence.pieces) {
            if (cancelled() || piece !in 0 until count || expected[piece]) return null
            val length = length(piece)
            val source = sourceFor(piece) ?: return null
            if (source.size !in 1..SEARCH_LIMIT) return null
            val offset = evidence.shiftedOffsets[piece] ?: start(piece)
            if (offset < 0 || offset > source.size - length || offset % width != 0L ||
                (offset != start(piece) && length != width)) return null
            from[piece] = source
            offsets[piece] = offset
            gained += length
            expected[piece] = true
        }
        if (retained != evidence.present || gained != evidence.compatible) return null
        val image = object : PieceBytes(size) {
            override fun read(offset: Long, into: ByteArray, at: Int, length: Int) {
                require(offset >= 0 && length >= 0 && offset <= size - length)
                var position = offset
                while (position < offset + length) {
                    val piece = (position / width).toInt()
                    val n = (minOf(end(piece), offset + length) - position).toInt()
                    val donor = from[piece]
                    val to = at + (position - offset).toInt()
                    if (donor == null) into.fill(0, to, to + n)
                    else donor.read(offsets[piece] + position - start(piece), into, to, n)
                    position += n
                }
            }
        }
        return image.takeIf { verifiedMap(it, expected, cancelled) }
    }

    /** Recreate the journaled staging image after later downloads. Only a newly verified whole piece can
     * replace a previously zero-filled gap. Keep every still-missing byte for the caller's exact digest check. */
    fun stagedImage(bytes: ByteArray, recorded: List<Boolean>, live: List<Boolean>,
                    cancelled: () -> Boolean): ByteArray? {
        val image = stagedImage(PieceBytes.Memory(bytes), recorded, live, cancelled) ?: return null
        return if (recorded == live) bytes else ByteArray(size.toInt()).also { image.read(0, it, 0, it.size) }
    }

    fun stagedImage(bytes: PieceBytes, recorded: List<Boolean>, live: List<Boolean>,
                    cancelled: () -> Boolean): PieceBytes? {
        if (recorded.size != count || live.size != count || recorded.indices.any { recorded[it] && !live[it] } ||
            !verifiedMap(bytes, live, cancelled)) return null
        if (recorded == live) return bytes
        val gap = BooleanArray(count) { live[it] && !recorded[it] }
        val original = object : PieceBytes(size) {
            override fun read(offset: Long, into: ByteArray, at: Int, length: Int) {
                bytes.read(offset, into, at, length)
                var position = offset
                while (position < offset + length) {
                    val piece = (position / width).toInt()
                    val n = (minOf(end(piece), offset + length) - position).toInt()
                    if (gap[piece]) into.fill(0, at + (position - offset).toInt(), at + (position - offset).toInt() + n)
                    position += n
                }
            }
        }
        return original.takeIf { verifiedMap(it, recorded, cancelled) }
    }

    fun verifiedMap(bytes: ByteArray, expected: List<Boolean>, cancelled: () -> Boolean): Boolean =
        bytes.size.toLong() == size && verifiedOriginalMap(bytes, expected, cancelled)

    fun verifiedMap(bytes: PieceBytes, expected: List<Boolean>, cancelled: () -> Boolean): Boolean =
        bytes.size == size && verifiedOriginalMap(bytes, expected, cancelled)

    /** An original may end mid-piece. Only fully readable pieces can match. */
    fun verifiedOriginalMap(bytes: ByteArray, expected: List<Boolean>, cancelled: () -> Boolean): Boolean =
        verifiedOriginalMap(PieceBytes.Memory(bytes), expected, cancelled)

    fun verifiedOriginalMap(bytes: PieceBytes, expected: List<Boolean>, cancelled: () -> Boolean): Boolean =
        reconstructible && matchesMap(bytes, expected, cancelled)

    /** Reading alone writes no journal, so the number of pieces is not limited here. */
    private fun matchesMap(bytes: PieceBytes, expected: List<Boolean>, cancelled: () -> Boolean): Boolean {
        if (bytes.size > size || expected.size != count) return false
        val digest = MessageDigest.getInstance("SHA-1")
        val buffer = ByteArray(PieceBytes.BLOCK)
        return expected.indices.all { !cancelled() && matches(bytes, it, digest, buffer = buffer) == expected[it] }
    }

    /** Missing pieces can be rebuilt and journaled. */
    val reconstructible: Boolean get() = size <= SEARCH_LIMIT && count <= RECOVERY_PIECES

    companion object {
        private val ZERO_BLOCK = ByteArray(16384)
        const val LIMIT = 8 * 1024 * 1024
        const val SEARCH_LIMIT = 64L * 1024 * 1024 * 1024
        const val SEARCH_PIECES = 8192
        /** A journal names every piece, within one bounded record. */
        const val RECOVERY_PIECES = SEARCH_PIECES
        private const val PLAIN_MAP = 2048

        /** A piece map for a journal record: one digit per piece, or packed when that would not fit. */
        fun encodeMap(pieces: List<Boolean>): String =
            if (pieces.size <= PLAIN_MAP) pieces.joinToString("") { if (it) "1" else "0" }
            else "x${pieces.size}:" + pieces.chunked(4) { four ->
                "0123456789abcdef"[(0 until 4).sumOf { if (four.getOrElse(it) { false }) 8 shr it else 0 }]
            }.joinToString("")

        /** Only the exact form [encodeMap] writes. */
        fun decodeMap(text: String): List<Boolean>? {
            val packed = text.startsWith("x")
            val pieces = if (!packed) text.map { it == '1' } else {
                val count = text.substring(1).substringBefore(':', "").toIntOrNull() ?: return null
                val digits = text.substringAfter(':')
                if (count !in PLAIN_MAP + 1..RECOVERY_PIECES || digits.length != (count + 3) / 4) return null
                List(count) { (digits[it / 4].digitToIntOrNull(16) ?: return null) and (8 shr it % 4) != 0 }
            }
            return pieces.takeIf { encodeMap(it) == text }
        }

        /** A selected source member can donate only independently verifiable file-aligned ranges.
         * Hybrid v1 padding is reconstructed by the same independent piece verifier. */
        fun donor(bytes: ByteArray, identity: TorrentIdentity, roster: List<LocalTransferFile>,
                  selected: LocalTransferFile): StoppedPieceComparison? =
            donors(bytes, identity, roster)?.get(selected)

        /** Validate one roster once, then reuse its parsed hashes across eligible members. */
        fun donors(bytes: ByteArray, identity: TorrentIdentity, roster: List<LocalTransferFile>,
                   metadataOnly: Boolean = false, destination: Boolean = false):
            Map<LocalTransferFile, StoppedPieceComparison>? {
            if (roster.size !in 2..MAX_MEMBERS || destination && !metadataOnly) return null
            // Only the selected member is captured. Its containing torrent remains metadata-only.
            val limit = SEARCH_LIMIT
            val memberLimit = SEARCH_LIMIT
            if (roster.any { it.sizeBytes !in 0L..limit } ||
                roster.sumOf { it.sizeBytes } > limit) return null
            fun eligible(row: LocalTransferFile) = row.wanted && row.priority > 0 &&
                row.sizeBytes in 1L..memberLimit &&
                (if (destination) row.doneBytes in 0 until row.sizeBytes else row.doneBytes in 1L..row.sizeBytes)
            val result = linkedMapOf<LocalTransferFile, StoppedPieceComparison>()
            if (identity.v2 == null) {
                val info = TorrentMetainfoReader.reviewForAdd(bytes)
                if (info.isPrivate || info.identity != identity || info.files.count { !it.padding } != roster.size ||
                    info.sizeBytes !in 1L..limit || info.pieceLength !in 16_384L..Int.MAX_VALUE.toLong()) return null
                val width = info.pieceLength
                var offset = 0L
                val pieces = TorrentMetainfoReader.reviewedPieceHashes(bytes, info)
                var physical = 0
                for ((index, file) in info.files.withIndex()) {
                    val start = offset
                    offset += file.sizeBytes
                    // Native file inventory omits BEP 47 padding but preserves indices.
                    // Accept only one explicit gap ending exactly at the next piece boundary.
                    if (file.padding) {
                        if (start % width == 0L || file.sizeBytes != width - start % width ||
                            file.sizeBytes > LIMIT || info.files[index - 1].padding) return null
                        continue
                    }
                    val row = roster[physical++]
                    if (row.index != index || row.path != file.path || row.sizeBytes != file.sizeBytes ||
                        !row.wanted || row.priority <= 0) return null
                    if (!eligible(row) || start % width != 0L) continue
                    val gap = if (offset == info.sizeBytes || offset % width == 0L) 0 else {
                        if (info.files.getOrNull(index + 1)?.padding != true) continue
                        (width - offset % width).toInt()
                    }
                    val first = (start / width).toInt()
                    val past = ((offset - 1) / width + 1).toInt()
                    result[row] = StoppedPieceComparison(identity, row.path, row.sizeBytes, width.toInt(),
                        pieces.copyOfRange(first * 20, past * 20), null, firstNativePiece = first, v1TailPad = gap)
                }
                return result
            }
            val definition = TorrentMetainfoReader.inspectV2(bytes)
            if (definition.identity != identity || definition.files.size != roster.size ||
                TorrentMetainfoReader.reviewLocalFile(bytes).isPrivate) return null
            val width = definition.pieceLength
            var prior = -1
            for ((i, row) in roster.withIndex()) {
                val file = definition.files[i]
                if (row.index <= prior || row.sizeBytes != file.length ||
                    row.path != definition.declaredBackingPath(file)) return null
                prior = row.index
                if (!eligible(row)) continue
                if (width !in 16_384L..Int.MAX_VALUE.toLong() || file.offset % width != 0L ||
                    file.offset / width > Int.MAX_VALUE - SEARCH_PIECES) return null
                result[row] = StoppedPieceComparison(identity, row.path, row.sizeBytes, width.toInt(),
                    null, definition, i, (file.offset / width).toInt())
            }
            return result
        }

        const val MAX_MEMBERS = 32

        fun review(bytes: ByteArray, identity: TorrentIdentity): StoppedPieceComparison? =
            single(bytes, identity, LIMIT.toLong())

        /** A single file whose missing pieces can be rebuilt, read a piece at a time. */
        fun recovery(bytes: ByteArray, identity: TorrentIdentity): StoppedPieceComparison? =
            single(bytes, identity, SEARCH_LIMIT)?.takeIf { it.reconstructible }

        fun searchMetadata(bytes: ByteArray, identity: TorrentIdentity): StoppedPieceComparison? =
            single(bytes, identity, SEARCH_LIMIT)?.takeIf { it.count <= SEARCH_PIECES }

        private fun single(bytes: ByteArray, identity: TorrentIdentity, limit: Long): StoppedPieceComparison? {
            val preview = TorrentMetainfoReader.reviewLocalFile(bytes)
            if (preview.infoHashV1 != identity.v1 || preview.v2InfoHash != identity.v2 || preview.isPrivate ||
                preview.sizeBytes !in 1L..limit ||
                preview.pieceLength !in 16_384L..Int.MAX_VALUE.toLong()) return null
            val v2 = identity.v2?.let { TorrentMetainfoReader.inspectV2(bytes) }
            val signatures = if (preview is io.github.gamesbyian.chunks.rpc.TorrentMetainfoPreview) {
                if (preview.files.isNotEmpty()) return null
                TorrentMetainfoReader.reviewedPieceHashes(bytes, preview)
            } else {
                if (v2 == null || preview.files.singleOrNull()?.path != preview.name) return null
                null
            }
            return StoppedPieceComparison(identity, preview.name, preview.sizeBytes,
                preview.pieceLength.toInt(), signatures, v2)
        }
    }
}
