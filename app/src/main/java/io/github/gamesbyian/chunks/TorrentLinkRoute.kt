package io.github.gamesbyian.chunks

import java.net.InetAddress

/** DNS admission and dispatch share one traffic lease, including its inherited routing revision. */
internal data class TorrentLinkRoute(
    val resolve: (String) -> List<InetAddress>,
    val transport: TorrentLinkTransport
)

internal fun defaultTorrentLinkRoute(
    traffic: WebTraffic,
    use: HomeServices.Use? = null,
    resolve: ((String) -> List<InetAddress>)? = null,
    transport: TorrentLinkTransport? = null
): TorrentLinkRoute {
    if (resolve != null && transport != null) return TorrentLinkRoute(resolve, transport)
    torrentLinkRouteOverride()?.let {
        return TorrentLinkRoute(resolve ?: it.resolve, transport ?: it.transport)
    }
    val lease = traffic.lease()
    return TorrentLinkRoute(
        resolve ?: lease.resolver(::resolveBySystem),
        transport ?: PinnedTorrentLinkTransport(routeLease = lease, homeUse = use)
    )
}

/** FTPS owns its socket and only needs the selected traffic's resolver. */
internal fun defaultTorrentLinkResolver(traffic: WebTraffic): (String) -> List<InetAddress> =
    torrentLinkRouteOverride()?.resolve ?: traffic.lease().resolver(::resolveBySystem)

private fun resolveBySystem(host: String) = InetAddress.getAllByName(host).toList()
