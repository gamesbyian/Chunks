package io.github.gamesbyian.chunks.rpc

import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import kotlinx.coroutines.CancellationException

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
    enum class Source(val label: String) {
        ANNOUNCED("the address the client announces"),
        BOUND("the address the client is bound to"),
        WEB_HOST("the web server's address"),
        ENTERED("the address you entered")
    }

    data class At(val address: InetAddress, val source: Source) : RemotePeerAddress {
        val literal: String = checkNotNull(address.hostAddress).substringBefore('%')
    }
    data class Refused(val reason: String, val addressProblem: Boolean = false) : RemotePeerAddress

    companion object {
        private val hostname = Regex("[A-Za-z0-9](?:[A-Za-z0-9-]{0,62}[A-Za-z0-9])?(?:\\.[A-Za-z0-9](?:[A-Za-z0-9-]{0,62}[A-Za-z0-9])?)*")
        private val ipv6 = Regex("[0-9A-Fa-f:.]+")
        private val loopbackHosts = setOf("localhost", "127.0.0.1", "::1")
        private const val PROXY_REFUSAL = "Chunks reaches this client only through a proxy, and this would connect to it directly. " +
            "Remove the proxy from the client's connection to use it."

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
                "Enter only the host's IP address or hostname, without https://, a port or a path.", addressProblem = true) }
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
                ?: Refused("Chunks could not find a usable network address for the host ($host). " +
                    "If you know its address, enter it below.", addressProblem = true)
        }
    }
}
