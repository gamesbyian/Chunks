package io.github.gamesbyian.chunks.engine

import io.github.gamesbyian.chunks.model.TorrentIdentity
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import java.util.Locale
import org.libtorrent4j.AddTorrentParams
import org.libtorrent4j.TorrentInfo
import org.libtorrent4j.Vectors
import org.libtorrent4j.swig.libtorrent

/** Read the full native digests and prove a legacy association against the retained definition. */
internal object LocalResumeIdentity {
    fun read(info: TorrentInfo): TorrentIdentity {
        val hashes = info.infoHashes()
        return TorrentIdentity(
            if (hashes.hasV1()) hashes.v1.toHex().lowercase(Locale.ROOT) else null,
            if (hashes.hasV2()) hashes.swig().getV2().to_hex().lowercase(Locale.ROOT) else null
        )
    }

    fun verifyLegacyDefinition(params: AddTorrentParams, native: TorrentIdentity): TorrentIdentity? = try {
        val torrent = libtorrent.write_torrent_file_buf_ex(params.swig())
        try {
            if (torrent.size !in 1..TorrentMetainfoReader.MAX_BYTES) null else {
                val bytes = Vectors.byte_vector2bytes(torrent)
                val verified = if (native.v2 != null) TorrentMetainfoReader.inspectV2(bytes).identity
                    else TorrentIdentity(TorrentMetainfoReader.preview(bytes).infoHashV1, null)
                verified.takeIf { it == native }
            }
        } finally {
            torrent.delete()
        }
    } catch (_: Exception) {
        // Preserve the legacy row if its exact original definition cannot be recovered.
        null
    }
}
