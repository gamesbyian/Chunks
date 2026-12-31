package io.github.gamesbyian.chunks

import java.net.InetAddress

/** DNS admission and dispatch share one traffic lease, including its inherited routing revision. */
internal data class TorrentLinkRoute(
    val resolve: (String) -> List<InetAddress>,
    val transport: TorrentLinkTransport
) {
    fun publicPins(host: String, current: () -> Boolean): List<InetAddress>? {
        if (!current()) return null
        return resolve(host).takeIf { current() && it.isNotEmpty() && it.all(TorrentLinkAddressPolicy::allowed) }
    }
}

internal fun defaultTorrentLinkRoute(
    traffic: WebTraffic,
    use: HomeServices.Use? = null,
    resolve: ((String) -> List<InetAddress>)? = null,
    transport: TorrentLinkTransport? = null,
    reviewed: WebTraffic.Lease? = null
): TorrentLinkRoute {
    require(reviewed?.belongsTo(traffic) != false)
    if (resolve != null && transport != null) return TorrentLinkRoute(resolve, transport)
    torrentLinkRouteOverride()?.let {
        return TorrentLinkRoute(resolve ?: it.resolve, transport ?: it.transport)
    }
    val lease = reviewed ?: traffic.lease()
    return TorrentLinkRoute(
        resolve ?: lease.resolver(::resolveBySystem),
        transport ?: PinnedTorrentLinkTransport(routeLease = lease, homeUse = use)
    )
}

/** FTPS owns its socket and only needs the selected traffic's resolver. */
internal fun WebTraffic.Lease.defaultTorrentLinkResolver(): (String) -> List<InetAddress> =
    torrentLinkRouteOverride()?.resolve ?: resolver(::resolveBySystem)

private fun resolveBySystem(host: String) = InetAddress.getAllByName(host).toList()
