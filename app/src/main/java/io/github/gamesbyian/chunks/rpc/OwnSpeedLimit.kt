package io.github.gamesbyian.chunks.rpc

import io.github.gamesbyian.chunks.rpc.QBittorrentClient.CapDirection

/**
 * One transfer's own speed limit in bytes/s (0 is none), read from its client with the exact registration it belongs to.
 * [apply] writes that one limit, once, and reads it back. [step] is the smallest unit the client stores.
 */
internal class OwnSpeedLimit(val current: Long, private val step: Long, private val change: suspend (Long) -> ClientOperationOutcome) {
    /** The nearest limit this client can store that is not above [bytesPerSecond]; never "no limit" by rounding. */
    fun storable(bytesPerSecond: Long) = if (bytesPerSecond == 0L) 0L else maxOf(step, bytesPerSecond / step * step)
    suspend fun apply(bytesPerSecond: Long) = change(bytesPerSecond)
}

/** Null when this client has no limit of its own per transfer that Chunks can prove; a failed read throws or is null. */
internal suspend fun TorrentClient.ownSpeedLimit(hash: String, registration: QBittorrentReportedIdentity?,
                                                 direction: CapDirection): OwnSpeedLimit? = when (this) {
    is QBittorrentClient -> (if (registration == null) reviewV1Cap(hash, direction) else reviewReportedCap(registration, direction))
        ?.let { review -> OwnSpeedLimit(review.current, 1L, review::apply) }
    is TransmissionClient -> transferLimits(hash).let { review ->
        OwnSpeedLimit(review.values.getValue(direction.label), review.step) { changeTransferLimit(review, direction.label, it) } }
    is DelugeClient -> transferLimits(hash).let { review ->
        OwnSpeedLimit(review.values.getValue(direction.label), review.step) { changeTransferLimit(review, direction.label, it) } }
    else -> null
}

internal val TorrentClient.hasOwnSpeedLimits get() = this is QBittorrentClient || this is TransmissionClient || this is DelugeClient
