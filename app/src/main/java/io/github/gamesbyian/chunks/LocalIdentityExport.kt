package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.engine.LocalVerifiedInfohashes
import io.github.gamesbyian.chunks.model.BatchMagnetHandoff
import io.github.gamesbyian.chunks.model.TorrentIdentity

/** Local-only. A legacy key is a lookup hint and cannot itself authorize an export. */
internal fun LocalTransferStatus.exportIdentity(): TorrentIdentity? {
    if (identityUnresolved || !metadataKnown || nativeReviewToken.isBlank()) return null
    return (verifiedV2Identity ?: TorrentIdentity.decode("1:$infoHash:"))?.takeIf {
        it.legacyLocator() == infoHash
    }
}

internal fun LocalTransferStatus.magnetRow(): BatchMagnetHandoff.Row {
    val id = exportIdentity()
    return BatchMagnetHandoff.Row(id?.encode() ?: "unverified:$infoHash", name, id, nativeReviewToken)
}

internal fun LocalTorrentEngine.currentExport(row: BatchMagnetHandoff.Row): Boolean = synchronized(this) {
    val id = row.localIdentity ?: return false
    val key = id.legacyLocator()
    val status = status(key) ?: return false
    status.magnetRow() == row && (id.v2 == null || discovery(key)?.privateTorrent == false) &&
        readVerifiedInfohashes(key) == LocalVerifiedInfohashes(id, row.registration)
}

/** The rTorrent destination can resolve only the v1 topic. No Move authority for hybrid projections. */
internal class LocalRemoteReview(val definition: ByteArray?, val magnet: String)

internal fun LocalTorrentEngine.remoteReview(source: LocalTransferStatus, document: Boolean): LocalRemoteReview? =
    synchronized(this) {
        val id = source.exportIdentity() ?: return null
        val hash = id.v1 ?: return null
        val row = source.magnetRow()
        if (!currentExport(row)) return null
        val bytes = if (document && id.v2 == null) try {
            exportTorrentFile(hash)?.takeIf {
                io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.preview(it).infoHashV1 == hash
            }
        } catch (cancel: java.util.concurrent.CancellationException) {
            throw cancel
        } catch (_: Exception) { null } else null
        val magnet = io.github.gamesbyian.chunks.model.TorrentIdentityHandoff.prepare(hash, source.name) ?: return null
        if (currentExport(row)) LocalRemoteReview(bytes, magnet) else null
    }
