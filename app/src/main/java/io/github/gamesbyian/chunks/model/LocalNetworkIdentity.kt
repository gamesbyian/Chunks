package io.github.gamesbyian.chunks.model

/**
 * F08.07 network identity for Local Device: which kind of network Android reports as this device's ACTIVE network
 * when the person runs the incoming-connection check. It is read from the OS only (no request is sent) and says
 * nothing about a specific address. A VPN changes who can reach this device: the VPN's own address and port rules
 * apply, not this device's listening port on the local network. TRANSPORT_VPN on the active network is not proof that
 * the native engine's sockets use the VPN (O074): the wording says so, and no VPN-required enforcement is claimed.
 */
data class LocalNetworkIdentity(val transports: Set<Transport>, val metered: Boolean?) {
    enum class Transport(val label: String) { WIFI("Wi-Fi"), CELLULAR("mobile data"), ETHERNET("Ethernet"), VPN("a VPN"), OTHER("another network") }

    val viaVpn: Boolean get() = Transport.VPN in transports
    /** The network under a VPN, or the network itself; null when Android reports none besides the VPN. */
    val underlying: Transport? get() = transports.filter { it != Transport.VPN && it != Transport.OTHER }
        .let { listOf(Transport.ETHERNET, Transport.WIFI, Transport.CELLULAR).firstOrNull(it::contains) }
        ?: Transport.OTHER.takeIf { it in transports }

    companion object {
        /** From Android's NetworkCapabilities: [hasTransport] is called with the TRANSPORT_* constants. */
        fun of(hasTransport: (Int) -> Boolean, notMetered: Boolean?): LocalNetworkIdentity {
            val transports = buildSet {
                if (hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI)) add(Transport.WIFI)
                if (hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR)) add(Transport.CELLULAR)
                if (hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET)) add(Transport.ETHERNET)
                if (hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)) add(Transport.VPN)
                if (isEmpty()) add(Transport.OTHER)
            }
            return LocalNetworkIdentity(transports, notMetered?.not())
        }

        /** The active network now; null when there is none or it cannot be read. Call off the main thread. */
        fun read(context: android.content.Context): LocalNetworkIdentity? = try {
            val cm = context.getSystemService(android.net.ConnectivityManager::class.java)
            val caps = cm?.activeNetwork?.let { cm.getNetworkCapabilities(it) }
            caps?.let { of(it::hasTransport, it.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_METERED)) }
        } catch (_: SecurityException) { null }
    }
}

/** Plain-language network lines for the incoming-connection check; "Likely" marks an inference. */
fun localNetworkLines(network: LocalNetworkIdentity?, listenPort: Int?): List<String> = buildList {
    if (network == null) { add("Android did not report an active network for this device, so the network type is unknown."); return@buildList }
    val under = network.underlying
    if (network.viaVpn) {
        add("Android reports a VPN as this device's active network" + (under?.let { " (over ${it.label})" } ?: "") + ".")
        add("That is Android's report only. Chunks does not bind its peer, tracker or web seed connections to the VPN, " +
            "so it cannot confirm they use it, and if the VPN drops they may use " + (under?.label ?: "another network") +
            " unless Android's own \"Block connections without VPN\" setting is on.")
        add("Peers on the internet reach this device only if the VPN forwards a port to it. " +
            "The listening port shown here is this device's own, not one the VPN has opened.")
    } else when (under) {
        LocalNetworkIdentity.Transport.CELLULAR -> {
            add("This device is on mobile data" + (if (network.metered == true) ", which Android marks as metered." else "."))
            add("Likely: mobile networks often share one public address between many customers, so incoming " +
                "connections from the internet usually cannot reach this device.")
        }
        LocalNetworkIdentity.Transport.WIFI, LocalNetworkIdentity.Transport.ETHERNET -> {
            add("This device is on ${under.label}" + (if (network.metered == true) ", which Android marks as metered." else "."))
            add("Peers on the internet reach this device only if the router forwards " +
                (listenPort?.let { "port $it" } ?: "the listening port") + " to it, by hand or by automatic port mapping.")
        }
        else -> add("This device is on a network type Android does not name here, so reachability from it is unknown.")
    }
}
