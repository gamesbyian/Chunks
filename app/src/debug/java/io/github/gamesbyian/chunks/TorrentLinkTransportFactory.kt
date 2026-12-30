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

internal fun defaultTorrentLinkTransport(
    traffic: WebTraffic = WebTraffic.LINKS, homeUse: HomeServices.Use? = null
): TorrentLinkTransport = DebugTorrentLinkTransportOverride.fixture?.transport
    ?: PinnedTorrentLinkTransport(routeLease = traffic.lease(), homeUse = homeUse)

internal fun defaultTorrentLinkResolver(traffic: WebTraffic = WebTraffic.LINKS): (String) -> List<InetAddress> =
    DebugTorrentLinkTransportOverride.fixture?.resolve ?: traffic.lease().resolver { InetAddress.getAllByName(it).toList() }
