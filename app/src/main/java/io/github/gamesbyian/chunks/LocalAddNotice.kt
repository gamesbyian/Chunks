package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.engine.LocalAddResult
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.model.TorrentIdentity
import io.github.gamesbyian.chunks.model.UnifiedTransferKey

/** In-memory navigation only. An Add receipt cannot follow a replacement at the same native locator. */
internal class LocalAddNotice private constructor(
    private val locator: String, private val token: String, private val place: String,
    private val expected: TorrentIdentity?, private val pending: Boolean
) {
    fun observed(rows: List<LocalTransferStatus>): UnifiedTransferKey? {
        val row = rows.singleOrNull { it.infoHash == locator } ?: return null
        if (row.nativeReviewToken != token || row.savePath != place) return null
        val key = localTransferKey(row) ?: return null
        if (key.identity.legacyLocator() != locator) return null
        return key.takeIf {
            if (expected != null) key.identity == expected
            else key.identity.v1 == locator && (pending || key.identity.v2 == null)
        }
    }

    companion object {
        fun magnet(result: LocalAddResult, input: String): LocalAddNotice? {
            val topics = try { io.github.gamesbyian.chunks.model.TorrentMagnetTopics.parse(input) }
                catch (_: IllegalArgumentException) { return null }
            val first = topics.btih ?: return null
            return from(result, topics.btmh?.let { TorrentIdentity(first, it) })
                ?.takeIf { it.locator == first }
        }

        fun from(result: LocalAddResult, proposed: TorrentIdentity? = null): LocalAddNotice? {
            val row = when (result) {
                is LocalAddResult.AddedStopped -> result.status
                is LocalAddResult.FetchingMetadata -> result.status
                is LocalAddResult.Refused -> return null
            }
            if (row.nativeReviewToken.isBlank() || row.savePath.isBlank() ||
                proposed != null && (proposed.legacyLocator() != row.infoHash ||
                    row.verifiedV2Identity?.let { it != proposed } == true)) return null
            return LocalAddNotice(row.infoHash, row.nativeReviewToken, row.savePath,
                proposed ?: row.verifiedV2Identity, result is LocalAddResult.FetchingMetadata)
        }
    }
}
