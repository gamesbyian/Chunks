package io.github.gamesbyian.chunks.engine

import io.github.gamesbyian.chunks.model.TorrentIdentity
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import io.github.gamesbyian.chunks.rpc.TorrentV2Definition
import java.io.File
import java.util.Locale
import org.libtorrent4j.AddTorrentParams
import org.libtorrent4j.AnnounceEntry
import org.libtorrent4j.InfoHash
import org.libtorrent4j.TorrentFlags
import org.libtorrent4j.TorrentHandle
import org.libtorrent4j.TorrentInfo
import org.libtorrent4j.Vectors
import org.libtorrent4j.swig.add_torrent_params
import org.libtorrent4j.swig.error_code
import org.libtorrent4j.swig.int_string_map
import org.libtorrent4j.swig.libtorrent

/** SWIG torrent_info.info_hashes returns a borrowed pointer. Only return copied values. */
internal inline fun <T> TorrentInfo.withBorrowedHashes(copy: (InfoHash) -> T): T = try {
    copy(infoHashes())
} finally {
    java.lang.ref.Reference.reachabilityFence(this)
}

/**
 * TorrentHandle.trackers() returns views into a native list that it then lets go, so a garbage
 * collection can free them while they are still being read, which crashes the process. Everything
 * read from these entries, endpoints included, must be finished inside [read].
 */
internal inline fun <T> TorrentHandle.withTrackers(read: (List<AnnounceEntry>) -> T): T {
    if (!isValid) return read(emptyList())
    val native = swig().trackers()
    return try {
        read(native.map { AnnounceEntry(it) })
    } finally {
        native.delete()
    }
}

/** The decoder owns its JNI input, error and output. Copy what is needed before the read ends. */
internal inline fun <T> readNativeResume(bytes: ByteArray, read: (add_torrent_params) -> T?): T? {
    val vector = try { Vectors.bytes2byte_vector(bytes) } catch (_: Exception) { return null }
    try {
        val error = try { error_code() } catch (_: Exception) { return null }
        try {
            val raw = try { libtorrent.read_resume_data_ex(vector, error) }
                catch (_: Exception) { return null } ?: return null
            try {
                return if (error.value() == 0) read(raw) else null
            } finally {
                raw.delete()
            }
        } finally {
            error.delete()
        }
    } finally {
        vector.delete()
    }
}

/** Native resume parameters copy the supplied map. */
internal fun add_torrent_params.replaceRenamedFiles(paths: Map<Int, String>) {
    val renamed = int_string_map()
    try {
        paths.forEach { (index, path) -> renamed.put(index, path) }
        set_renamed_files(renamed)
    } finally {
        renamed.delete()
    }
}

/** Every tracker address and tier in native order, copied. */
internal fun TorrentHandle.trackerRoster(): List<Pair<String, Int>> =
    withTrackers { all -> all.map { it.url() to it.tier() } }

/** Read the full native digests and prove a legacy association against the retained definition. */
internal object LocalResumeIdentity {
    fun read(info: TorrentInfo): TorrentIdentity = info.withBorrowedHashes { read(it) }

    fun read(hashes: InfoHash): TorrentIdentity = TorrentIdentity(
        if (hashes.hasV1()) hashes.v1.toHex().lowercase(Locale.ROOT) else null,
        if (hashes.hasV2()) hashes.swig().getV2().to_hex().lowercase(Locale.ROOT) else null
    )

    /** Prove the original definition against a particular native metainfo readback. */
    fun verifyV2Definition(bytes: ByteArray, info: TorrentInfo): TorrentV2Definition? {
        return try {
            val definition = TorrentMetainfoReader.inspectV2(bytes)
            if (!info.isValid || read(info) != definition.identity || !matchesLayout(info, definition)) null
            else definition
        } catch (_: Exception) {
            null
        }
    }

    /**
     * setTorrentInfo alone discards the file's piece layers. libtorrent then reports
     * no pieces on a partial pure-v2 disk check, even when some match. Load only
     * the hash trees and masks from the already independently validated definition.
     * Never import possession, verified flags, paths, peers or Start authority.
     */
    fun installPieceLayers(params: AddTorrentParams, bytes: ByteArray, identity: TorrentIdentity): Boolean {
        val buffer = Vectors.bytes2byte_vector(bytes)
        val node = org.libtorrent4j.swig.bdecode_node()
        val error = error_code()
        val limits = org.libtorrent4j.swig.load_torrent_limits()
        return try {
            if (org.libtorrent4j.swig.bdecode_node.bdecode(buffer, node, error) != 0) return false
            val decoded = libtorrent.load_torrent_parsed(node, error, limits) ?: return false
            try {
                if (error.value() != 0 || read(AddTorrentParams(decoded).torrentInfo ?: return false) != identity)
                    return false
                val trees = decoded.get_merkle_trees()
                val masks = decoded.get_merkle_tree_mask()
                try {
                    params.swig().set_merkle_trees(trees)
                    params.swig().set_merkle_tree_mask(masks)
                    true
                } finally {
                    trees.delete()
                    masks.delete()
                }
            } finally { decoded.delete() }
        } catch (_: Exception) {
            false
        } finally {
            limits.delete()
            error.delete()
            node.delete()
            buffer.delete()
        }
    }

    /** A bound registration can have a zero-piece resume saved before its
     * definition was bound. Seed native verification with the retained hashes
     * only while that snapshot carries no piece, partial block or map claims. */
    fun restoreInitialPieceLayers(params: AddTorrentParams, retained: ByteArray, identity: TorrentIdentity): Boolean =
        !isColdRegistration(params.swig(), File(params.savePath)) || installPieceLayers(params, retained, identity)

    /** Prove the initial serialized state against the exact Place and original reviewed definition. */
    fun verifyInitialV2Snapshot(snapshot: ByteArray, metainfo: ByteArray, reviewedPlace: File): TorrentIdentity? {
        if (!reviewedPlace.isAbsolute) return null
        return try {
            readNativeResume(snapshot) { raw ->
                if (!isColdRegistration(raw, reviewedPlace)) return null
                val params = AddTorrentParams(raw)
                val info = params.torrentInfo ?: return null
                val identity = verifyV2Definition(metainfo, info)?.identity ?: return null
                // The native parser can retain the embedded hybrid info even
                // when only one of its two resume-header digests is present.
                identity.takeIf { read(params.infoHashes) == identity }
            }
        } catch (_: Exception) { null }
    }

    private fun isColdRegistration(raw: add_torrent_params, place: File): Boolean {
        if (raw.getSave_path() != place.absolutePath || raw.getPart_file_dir().isNotEmpty()) return false
        val renamed = raw.get_renamed_files()
        try { if (renamed.isNotEmpty()) return false } finally { renamed.delete() }
        val flags = raw.getFlags()
        if (!flags.and_(TorrentFlags.PAUSED).non_zero() || flags.and_(TorrentFlags.AUTO_MANAGED).non_zero() ||
            flags.and_(TorrentFlags.SEED_MODE).non_zero()) return false

        // Existing bytes in the Place are candidates for a real recheck. A
        // fresh registration cannot import completion claims from another job.
        val have = raw.get_have_pieces()
        val verified = raw.get_verified_pieces()
        val unfinished = raw.get_unfinished_pieces()
        return try { have.none_set() && verified.none_set() && unfinished.isEmpty() }
        finally {
            unfinished.delete()
            verified.delete()
            have.delete()
        }
    }

    private fun matchesLayout(info: TorrentInfo, definition: TorrentV2Definition): Boolean {
        val nativeFiles = info.files()
        if (nativeFiles.pieceLength().toLong() != definition.pieceLength ||
            nativeFiles.numFiles() !in definition.files.size..definition.files.size * 2) return false
        var payloadIndex = 0
        var pieceCount = 0L
        for (index in 0 until nativeFiles.numFiles()) {
            if (nativeFiles.padFileAt(index)) continue
            val declared = definition.files.getOrNull(payloadIndex++) ?: return false
            if (nativeFiles.fileSize(index) != declared.length ||
                nativeFiles.filePath(index) != definition.declaredBackingPath(declared)) return false
            // Empty files don't occupy any piece and can sit on either side of padding.
            if (declared.length == 0L) continue
            if (nativeFiles.fileOffset(index) != declared.offset) return false
            pieceCount = (declared.offset + declared.length - 1) / definition.pieceLength + 1
            val root = nativeFiles.swig().root(index)
            try {
                if (root.to_hex() != declared.piecesRoot) return false
            } finally {
                root.delete()
            }
        }
        return payloadIndex == definition.files.size && nativeFiles.numPieces().toLong() == pieceCount
    }

    /**
     * Private binding only, never a tracker/web-seed export. BEP 9 supplies the raw info
     * dictionary without the top-level layers. Only a definition needing no extra hashes
     * can pass the normal BEP 52 and native layout checks with an empty layers dictionary.
     * Bound the per-byte JNI work on the alert dispatcher.
     */
    fun verifiedInfoSection(info: TorrentInfo): ByteArray? {
        val raw = rawInfoSection(info) ?: return null
        val bytes = "d4:info".toByteArray() + raw + "12:piece layersdee".toByteArray()
        return bytes.takeIf { verifyV2Definition(it, info) != null }
    }

    /** Untrusted until the exact digests, file layout and all layers have been verified. */
    fun rawInfoSection(info: TorrentInfo): ByteArray? {
        return try {
            val span = info.swig().get_info_section()
            try {
                val size = span.size()
                if (size !in 1L..65_536L) return null
                ByteArray(size.toInt()) { span.at(it.toLong()) }
            } finally {
                span.delete()
                java.lang.ref.Reference.reachabilityFence(info)
            }
        } catch (_: Exception) { null }
    }

    fun exportNativeMetainfo(params: AddTorrentParams): ByteArray? = try {
        val torrent = libtorrent.write_torrent_file_buf_ex(params.swig())
        try {
            if (torrent.size !in 1..TorrentMetainfoReader.MAX_BYTES) null else Vectors.byte_vector2bytes(torrent)
        } finally {
            torrent.delete()
        }
    } catch (_: Exception) {
        // Preserve the legacy row if its exact original definition cannot be recovered.
        null
    }

    fun verifyLegacyV1Definition(bytes: ByteArray, native: TorrentIdentity): TorrentIdentity? = try {
        TorrentIdentity(TorrentMetainfoReader.preview(bytes).infoHashV1, null).takeIf { it == native }
    } catch (_: Exception) {
        null
    }
}
