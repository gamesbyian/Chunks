package io.github.gamesbyian.chunks.engine

import java.lang.ref.Reference
import org.libtorrent4j.PieceIndexBitfield
import org.libtorrent4j.TorrentFlags
import org.libtorrent4j.TorrentHandle
import org.libtorrent4j.TorrentStatus
import org.libtorrent4j.swig.status_flags_t
import org.libtorrent4j.swig.torrent_flags_t

/** The explicit query overload creates a new, owned torrent_status, unlike the cached status() overload. */
internal inline fun <T> TorrentHandle.withOwnedStatus(fields: status_flags_t, copy: (TorrentStatus) -> T): T {
    val status = status(fields)
    try {
        return copy(status)
    } finally {
        status.swig().delete()
    }
}

/** Read only the ordinary status fields, without copying the name or piece/availability vectors. */
internal inline fun <T> TorrentHandle.withBasicNativeStatus(copy: (TorrentStatus) -> T): T {
    val fields = status_flags_t()
    try {
        return withOwnedStatus(fields, copy)
    } finally {
        fields.delete()
    }
}

/** SWIG returns an owned temporary for a native flag intersection. */
internal fun torrent_flags_t.hasNativeFlag(mask: torrent_flags_t): Boolean {
    val value = and_(mask)
    return try { value.non_zero() } finally { value.delete() }
}

/** The explicit status and its copied piece bitfield each own native storage. */
internal inline fun <T> TorrentHandle.withOwnedPieceStatus(read: (TorrentStatus, PieceIndexBitfield) -> T): T =
    withOwnedStatus(TorrentHandle.QUERY_PIECES) { status ->
        val bits = status.pieces()
        try {
            read(status, bits)
        } finally {
            bits.swig().delete()
        }
    }

/** A complete picker observation while the current native state can describe verified pieces. */
internal inline fun <T> TorrentHandle.withVerifiedPieceStatus(
    count: Int, read: (TorrentStatus, PieceIndexBitfield) -> T
): T? = withOwnedPieceStatus { status, bits ->
    if (status.errorCode()?.isError == true || bits.size() != count) null
    else when (status.state()) {
        TorrentStatus.State.DOWNLOADING, TorrentStatus.State.FINISHED, TorrentStatus.State.SEEDING -> read(status, bits)
        else -> null
    }
}

/** A scalar copy of the current run flags. Tests verify these masks fit libtorrent4j's integer view. */
@JvmInline
internal value class NativeObservedRunFlags(private val bits: Int) {
    val paused get() = bits and pausedMask != 0
    val automaticallyManaged get() = bits and managedMask != 0
    val stopped get() = paused && !automaticallyManaged
    val shareMode get() = bits and shareModeMask != 0
    val uploadOnly get() = bits and uploadOnlyMask != 0
    val stopWhenReady get() = bits and stopWhenReadyMask != 0

    private companion object {
        val pausedMask = TorrentFlags.PAUSED.to_int()
        val managedMask = TorrentFlags.AUTO_MANAGED.to_int()
        val shareModeMask = TorrentFlags.SHARE_MODE.to_int()
        val uploadOnlyMask = TorrentFlags.UPLOAD_MODE.to_int()
        val stopWhenReadyMask = TorrentFlags.STOP_WHEN_READY.to_int()
    }
}

/** The native flag view is borrowed from the status. It must be read while that status remains reachable. */
internal fun TorrentStatus.runFlags(): NativeObservedRunFlags = try {
    NativeObservedRunFlags(flags().to_int())
} finally {
    Reference.reachabilityFence(this)
}
