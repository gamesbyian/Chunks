package io.github.gamesbyian.chunks.engine

import io.github.gamesbyian.chunks.model.TorrentIdentity

internal data class LocalVerifiedInfohashes(val identity: TorrentIdentity, val nativeRegistration: String) {
    override fun toString() = "Local verified infohashes"
}
