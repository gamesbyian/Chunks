package io.github.gamesbyian.chunks

import java.net.InetAddress

/** Release cannot install a controlled proxy or substitute a source transport. */
internal fun defaultTorrentLinkTransport(
    traffic: WebTraffic = WebTraffic.LINKS, homeUse: HomeServices.Use? = null
): TorrentLinkTransport = PinnedTorrentLinkTransport(routeLease = traffic.lease(), homeUse = homeUse)

internal fun defaultTorrentLinkResolver(traffic: WebTraffic = WebTraffic.LINKS): (String) -> List<InetAddress> =
    traffic.lease().resolver { InetAddress.getAllByName(it).toList() }
