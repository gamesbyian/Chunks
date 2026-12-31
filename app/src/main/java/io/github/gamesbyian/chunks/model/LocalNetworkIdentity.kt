package io.github.gamesbyian.chunks.model

import android.content.Context
import android.net.NetworkCapabilities
import io.github.gamesbyian.chunks.defaultNetworkCapabilities
import io.github.gamesbyian.chunks.l10n.Message
import io.github.gamesbyian.chunks.l10n.message
import io.github.gamesbyian.chunks.l10n.tr

/**
 * F08.07 network identity for Local Device: which kind of network Android reports as this device's ACTIVE network
 * when the person runs the incoming-connection check. It is read from the OS only (no request is sent) and says
 * nothing about a specific address. Treat TRANSPORT_VPN as an Android network observation (O074).
 * Routing and blocking for the native engine require separate observation.
 */
data class LocalNetworkIdentity(val transports: Set<Transport>, val metered: Boolean?) {
    enum class Transport(private val labelMessage: Message) { WIFI(message("common.wi_fi", "Wi-Fi")), CELLULAR(message("common.mobile_data", "mobile data")), ETHERNET(message("model.local_network_identity.ethernet",
        "Ethernet")), VPN(Message { "a VPN" }), OTHER(message("model.local_network_identity.another_network",
        "another network"));
        val label: String get() = labelMessage.text }

    val viaVpn: Boolean get() = Transport.VPN in transports
    /** The network under a VPN, or the network itself; null when Android reports none besides the VPN. */
    val underlying: Transport? get() = transports.filter { it != Transport.VPN && it != Transport.OTHER }
        .let { listOf(Transport.ETHERNET, Transport.WIFI, Transport.CELLULAR).firstOrNull(it::contains) }
        ?: Transport.OTHER.takeIf { it in transports }

    companion object {
        /** From Android's NetworkCapabilities: [hasTransport] is called with the TRANSPORT_* constants. */
        fun of(hasTransport: (Int) -> Boolean, notMetered: Boolean?): LocalNetworkIdentity {
            val transports = buildSet {
                if (hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) add(Transport.WIFI)
                if (hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) add(Transport.CELLULAR)
                if (hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) add(Transport.ETHERNET)
                if (hasTransport(NetworkCapabilities.TRANSPORT_VPN)) add(Transport.VPN)
                if (isEmpty()) add(Transport.OTHER)
            }
            return LocalNetworkIdentity(transports, notMetered?.not())
        }

        /** The active network now; null when there is none or it cannot be read. Call off the main thread. */
        fun read(context: Context): LocalNetworkIdentity? =
            context.defaultNetworkCapabilities()?.let {
                of(it::hasTransport, it.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED))
            }
    }
}

/** Plain-language network lines for the incoming-connection check; "Likely" marks an inference. */
fun localNetworkLines(network: LocalNetworkIdentity?, listenPort: Int?): List<String> = buildList {
    if (network == null) { add(tr("model.local_network_identity.android_did_not_report_an_active_network",
        "Android did not report an active network for this device, so the network type is unknown.")); return@buildList }
    val under = network.underlying
    if (network.viaVpn) {
        add(tr("model.local_network_identity.android_reports_a_vpn_as_this_devices",
            "Android reports a VPN as this device's active network{under}.",
            (under?.let { " (over ${it.label})" } ?: "")))
        add(tr("model.local_network_identity.chunks_leaves_routing_for_peer_tracker_and",
            "Chunks leaves routing for peer, tracker and web seed connections to Android. This check cannot verify their route or " +
            "Android's traffic blocking for Chunks."))
        add(tr("model.local_network_identity.if_the_vpn_requires_port_forwarding_its",
            "If the VPN requires port forwarding, its rules determine which incoming connections it forwards. The port shown here is " +
            "this device's listening port."))
    } else when (under) {
        LocalNetworkIdentity.Transport.CELLULAR -> {
            add(tr("model.local_network_identity.this_device_is_on_mobile_data_which",
                "This device is on mobile data{metered, select, yes {, which Android marks as metered.} other {.}}",
                network.metered == true))
            add(tr("model.local_network_identity.likely_mobile_networks_often_share_one_public",
                "Likely: mobile networks often share one public address between many customers, so incoming connections from the " +
                "internet usually cannot reach this device."))
        }
        LocalNetworkIdentity.Transport.WIFI, LocalNetworkIdentity.Transport.ETHERNET -> {
            add(tr("model.local_network_identity.this_device_is_on_which_android_marks",
                "This device is on {underLabel}{metered, select, yes {, which Android marks as metered.} other {.}}",
                under.label, network.metered == true))
            add(tr("model.local_network_identity.peers_on_the_internet_reach_this_device",
                "Peers on the internet reach this device only if the router forwards {listenPort} to it, by hand or by automatic port " +
                "mapping.",
                (listenPort?.let { "port $it" } ?: tr("model.local_network_identity.the_listening_port", "the listening port"))))
        }
        else -> add(tr("model.local_network_identity.this_device_is_on_a_network_type",
            "This device is on a network type Android does not name here, so reachability from it is unknown."))
    }
}
