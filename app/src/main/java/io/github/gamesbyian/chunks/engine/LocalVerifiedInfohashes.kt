package io.github.gamesbyian.chunks.engine

import io.github.gamesbyian.chunks.model.TorrentIdentity

internal data class LocalVerifiedInfohashes(val identity: TorrentIdentity, val nativeRegistration: String) {
    /** Legacy Local records may be reviewed only from an exactly bound hybrid registration. */
    val earlierV1: String? get() = identity.v1?.takeIf { identity.v2 != null && nativeRegistration.isNotBlank() }

    override fun toString() = "Local verified infohashes"
}
