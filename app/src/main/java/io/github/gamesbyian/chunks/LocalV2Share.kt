package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.engine.LocalVerifiedInfohashes
import io.github.gamesbyian.chunks.model.TorrentIdentityHandoff
import io.github.gamesbyian.chunks.rpc.LocalMetainfoPreview
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader

/** Only the verified identity, name and tracker-free bytes survive preparation. */
internal class LocalV2Share private constructor(val preview: LocalMetainfoPreview, val bytes: ByteArray) {
    val filename = "chunks-${requireNotNull(preview.v2InfoHash)}-no-trackers.torrent"
    val magnet = if (preview.isPrivate) null else TorrentIdentityHandoff.topics(preview.identity)

    fun publicMagnet(includeName: Boolean): String? = when {
        magnet == null -> null
        includeName -> TorrentIdentityHandoff.prepare(preview.identity, preview.name)
        else -> magnet
    }

    companion object {
        fun fromTrackerlessCopy(bytes: ByteArray, expected: io.github.gamesbyian.chunks.model.TorrentIdentity): LocalV2Share {
            require(TorrentMetainfoReader.trackerlessV2Copy(bytes, expected).contentEquals(bytes))
            return LocalV2Share(TorrentMetainfoReader.reviewLocalFile(bytes), bytes)
        }

        fun prepare(port: LocalDetailsPort?, reviewed: LocalVerifiedInfohashes): LocalV2Share? {
            val id = reviewed.identity
            if (id.v2 == null || reviewed.nativeRegistration.isBlank() || port == null) return null
            val hash = id.legacyLocator()
            return try {
                if (port.verifiedInfohashes(hash) != reviewed) return null
                val definition = port.comparisonMetainfo(hash)?.copyOf() ?: return null
                val bytes = TorrentMetainfoReader.trackerlessV2Copy(definition, id)
                val preview = TorrentMetainfoReader.reviewLocalFile(bytes)
                if (port.verifiedInfohashes(hash) != reviewed) null else LocalV2Share(preview, bytes)
            } catch (cancel: kotlinx.coroutines.CancellationException) {
                throw cancel
            } catch (_: Exception) {
                null
            }
        }
    }
}
