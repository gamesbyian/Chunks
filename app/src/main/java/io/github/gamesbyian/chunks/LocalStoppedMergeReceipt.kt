package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.engine.StoppedPieceComparison
import io.github.gamesbyian.chunks.model.TorrentIdentity

/** A complete journal prefix describes history only. It never authorizes another switch. */
internal class LocalStoppedMergeReceipt private constructor(
    val sources: List<TorrentIdentity>,
    val target: TorrentIdentity,
    val gained: Long,
    val size: Long,
    val digest: String,
    val originalScope: String?,
    val originalDigest: String?,
    val bitmap: List<Boolean>?,
    val remaining: Long,
    val stage: Stage
) {
    val source get() = sources.first()
    enum class Stage { STAGED_INTENT, SWITCH, REFUSED, VERIFIED }

    companion object {
        private val sha256 = Regex("[0-9a-f]{64}")
        private val v1 = Regex("[0-9a-f]{40}")

        fun parse(lines: List<String>): LocalStoppedMergeReceipt? {
            // G2 also holds up to four full donor identities. A partial copy adds its piece map, packed past 2,048 pieces.
            if (lines.size !in 1..3 || lines.first().length > 1360 + 2048 + 6) return null
            val stage = when (lines.drop(1)) {
                emptyList<String>() -> Stage.STAGED_INTENT
                listOf("SWITCH") -> Stage.SWITCH
                listOf("SWITCH", "REFUSED") -> Stage.REFUSED
                listOf("SWITCH", "VERIFIED") -> Stage.VERIFIED
                else -> return null
            }
            val fields = lines.first().split(' ')
            val partialGroup = fields.size == 8 && fields[0] == "G2"
            val partial = partialGroup || fields.size == 8 && fields[0] == "R2"
            val group = partialGroup || fields.size == 6 && fields[0] == "G1"
            if (!partial && !group && !(fields.size == 6 && fields[0] == "V1")) return null
            val sources = fields[1].split('/').map { TorrentIdentity.decode(it) ?: return null }
            if (group && sources.size !in 2..LocalStoppedSwarmReview.MAX_BYTE_CHECKS ||
                !group && sources.size != 1 || sources.distinctBy { it.legacyLocator() }.size != sources.size) return null
            // Legacy targets are v1 only. Never widen a locator into a hybrid identity.
            val target = if (v1.matches(fields[2])) TorrentIdentity(fields[2], null)
                else TorrentIdentity.decode(fields[2])?.takeIf { it.v2 != null } ?: return null
            // Legacy receipts have only the staged digest. New receipts also pin the
            // pre-switch Place, inode and bitmap, plus the original full-file digest.
            val pins = fields[5].split(':')
            if (sources.any { it.legacyLocator() == target.legacyLocator() } ||
                group && pins.size != 3 || pins.size !in setOf(1, 3) ||
                pins.any { !sha256.matches(it) }) return null
            fun count(index: Int) = fields[index].toLongOrNull()?.takeIf {
                it in 1..StoppedPieceComparison.SEARCH_LIMIT && it.toString() == fields[index]
            }
            val gained = count(3) ?: return null
            val size = count(4) ?: return null
            val remaining = if (partial) count(7) ?: return null else 0L
            if (gained > size || partial && gained + remaining >= size) return null
            val bitmap = fields.getOrNull(6)?.let { StoppedPieceComparison.decodeMap(it) ?: return null }
            if (bitmap != null && (bitmap.size !in 2..minOf((size - 1) / 16_384 + 1, StoppedPieceComparison.RECOVERY_PIECES.toLong()) ||
                    true !in bitmap || false !in bitmap)) return null
            return LocalStoppedMergeReceipt(sources, target, gained, size, pins.first(),
                pins.getOrNull(1), pins.getOrNull(2), bitmap, remaining, stage)
        }
    }
}
