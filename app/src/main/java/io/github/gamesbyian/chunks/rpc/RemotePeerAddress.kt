package io.github.gamesbyian.chunks.rpc

import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import kotlinx.coroutines.CancellationException
import io.github.gamesbyian.chunks.l10n.Message
import io.github.gamesbyian.chunks.l10n.message
import io.github.gamesbyian.chunks.l10n.tr

/**
 * Read-only facts for fetching one transfer's bytes from this server as a
 * BitTorrent peer. [rpcHost] is the host Chunks reaches the RPC endpoint at;
 * [announcedAddress] is the client's own configured public address, if any.
 */
data class RemotePeerSource(
    val rpcHost: String,
    val announcedAddress: String?,
    val listenPort: Long,
    val isPrivate: Boolean,
    val isActive: Boolean,
    /** network.bind_address when it names one specific address, else null. */
    val boundAddress: String? = null,
    /** Shown where the client itself decides what may be sent. */
    val client: String = "rTorrent"
) {
    companion object {
        /** Only where a client listens, with no torrent named. It authorizes nothing about any transfer. */
        fun listener(host: String, port: Long, client: String) =
            RemotePeerSource(host, null, port, isPrivate = true, isActive = false, client = client)
    }
}

/** Choose the direct peer endpoint for copy, fill, Create and reachability checks. */
internal sealed interface RemotePeerAddress {
    enum class Source(private val labelMessage: Message) {
        ANNOUNCED(message("rpc.remote_peer_address.the_address_the_client_announces", "the address the client announces")),
        BOUND(message("rpc.remote_peer_address.the_address_the_client_is_bound_to", "the address the client is bound to")),
        WEB_HOST(message("rpc.remote_peer_address.the_web_servers_address", "the web server's address")),
        ENTERED(message("rpc.remote_peer_address.the_address_you_entered", "the address you entered"));
        val label: String get() = labelMessage.text
    }

    data class At(val address: InetAddress, val source: Source) : RemotePeerAddress {
        val literal: String = checkNotNull(address.hostAddress).substringBefore('%')
    }
    data class Refused(val reason: String, val addressProblem: Boolean = false) : RemotePeerAddress

    companion object {
        private val hostname = Regex("[A-Za-z0-9](?:[A-Za-z0-9-]{0,62}[A-Za-z0-9])?(?:\\.[A-Za-z0-9](?:[A-Za-z0-9-]{0,62}[A-Za-z0-9])?)*")
        private val ipv6 = Regex("[0-9A-Fa-f:.]+")
        private val loopbackHosts = setOf("localhost", "127.0.0.1", "::1")
        private val PROXY_REFUSAL: String get() = tr("rpc.remote_peer_address.chunks_reaches_this_client_only_through_a",
            "Chunks reaches this client only through a proxy, and this would connect to it directly. Remove the proxy from the " +
            "client's connection to use it.")

        private fun overrideHost(raw: String): String? {
            val host = raw.trim().removePrefix("[").removeSuffix("]")
            return host.takeIf { it.length in 1..253 && (hostname.matches(it) || ':' in it && ipv6.matches(it)) }
        }

        fun resolve(
            source: RemotePeerSource, lookup: (String) -> List<InetAddress>, addressOverride: String?
        ): RemotePeerAddress {
            // A direct peer connection cannot carry the client's RPC proxy, including its name lookup.
            if (ClientTrusts.routes.covers(source.rpcHost)) return Refused(PROXY_REFUSAL)
            val entered = addressOverride?.let { overrideHost(it) ?: return Refused(
                tr("rpc.remote_peer_address.enter_only_the_hosts_ip_address_or",
                    "Enter only the host's IP address or hostname, without https://, a port or a path."), addressProblem = true) }
            val (host, origin) = when {
                entered != null -> entered to Source.ENTERED
                source.announcedAddress != null -> source.announcedAddress to Source.ANNOUNCED
                source.boundAddress != null -> source.boundAddress to Source.BOUND
                else -> source.rpcHost to Source.WEB_HOST
            }
            val resolved = try {
                lookup(host)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                emptyList()
            }
            if (ClientTrusts.routes.covers(source.rpcHost)) return Refused(PROXY_REFUSAL)
            val loopbackServer = source.rpcHost in loopbackHosts
            var ipv6: Inet6Address? = null
            for (address in resolved) {
                if (address.isAnyLocalAddress || address.isMulticastAddress || address.isLoopbackAddress && !loopbackServer)
                    continue
                when (address) {
                    is Inet4Address -> return At(address, origin)
                    is Inet6Address -> if (ipv6 == null) ipv6 = address
                }
            }
            return ipv6?.let { At(it, origin) }
                ?: Refused(tr("rpc.remote_peer_address.chunks_could_not_find_a_usable_network",
                    "Chunks could not find a usable network address for the host ({host}). If you know its address, enter it below.",
                    host), addressProblem = true)
        }
    }
}
