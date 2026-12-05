package io.github.gamesbyian.chunks

import java.net.InetAddress

/**
 * In-memory instrumentation seam only, compiled in debug and qaMinified.
 * No Intent, preference, UI, network or manifest entry can configure it.
 * Default debug APK behavior uses the production resolver and pinned transport.
 */
internal object DebugTorrentLinkTransportOverride {
    data class Fixture(val transport: TorrentLinkTransport, val resolve: (String) -> List<InetAddress>)

    @Volatile var fixture: Fixture? = null
}

internal fun defaultTorrentLinkTransport(): TorrentLinkTransport =
    DebugTorrentLinkTransportOverride.fixture?.transport ?: PinnedTorrentLinkTransport()

internal fun defaultTorrentLinkResolver(): (String) -> List<InetAddress> =
    DebugTorrentLinkTransportOverride.fixture?.resolve ?: { InetAddress.getAllByName(it).toList() }
