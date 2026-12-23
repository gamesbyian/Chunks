package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.engine.LocalVerifiedInfohashes
import io.github.gamesbyian.chunks.model.AddressedShare
import io.github.gamesbyian.chunks.model.TorrentIdentityHandoff
import io.github.gamesbyian.chunks.model.addressDisclosure
import io.github.gamesbyian.chunks.model.addressedMagnet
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

/** The full-identity counterpart of the v1 share with addresses: both full topics, proven definition and layers. */
internal class V2AddressedShare private constructor(
    private val bytes: ByteArray, private val addresses: TorrentMetainfoReader.ShareAddresses,
    private val preview: LocalMetainfoPreview
) : AddressedShare {
    override val filename = "chunks-${requireNotNull(preview.v2InfoHash)}.torrent"
    override val isPrivate get() = preview.isPrivate
    override val hasTrackers get() = addresses.trackers.isNotEmpty()
    override val disclosure = addressDisclosure(addresses)
    /** The copy that is shared. Only the proven definition, piece layers and reviewed addresses are in it. */
    val document get() = bytes.copyOf()
    override fun matches(bytes: ByteArray) = this.bytes.contentEquals(bytes)
    override fun sensitiveMagnet(fresh: ByteArray): String? =
        if (!matches(fresh)) null
        else TorrentIdentityHandoff.prepare(preview.identity, preview.name)?.let { addressedMagnet(it, addresses) }

    companion object {
        /** Null unless [definition] is exactly [expected] and lists addresses that can all be reviewed. */
        fun of(definition: ByteArray?, expected: io.github.gamesbyian.chunks.model.TorrentIdentity): V2AddressedShare? = try {
            val copy = TorrentMetainfoReader.addressedV2Copy(requireNotNull(definition), expected)
            TorrentMetainfoReader.shareAddresses(copy)?.takeIf { it.trackers.isNotEmpty() || it.seeds.isNotEmpty() }
                ?.let { V2AddressedShare(copy, it, TorrentMetainfoReader.reviewLocalFile(copy)) }
        } catch (_: Exception) { null }

        /** The Local job's current definition, held by the same verified registration before and after. */
        fun read(port: LocalDetailsPort?, reviewed: LocalVerifiedInfohashes): V2AddressedShare? {
            val id = reviewed.identity
            if (id.v2 == null || reviewed.nativeRegistration.isBlank() || port == null) return null
            val hash = id.legacyLocator()
            if (port.verifiedInfohashes(hash) != reviewed) return null
            val share = of(port.comparisonMetainfo(hash), id)
            return share.takeIf { port.verifiedInfohashes(hash) == reviewed }
        }
    }
}
