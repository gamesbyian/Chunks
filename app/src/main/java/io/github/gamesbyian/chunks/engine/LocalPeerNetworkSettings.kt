package io.github.gamesbyian.chunks.engine

import org.libtorrent4j.SettingsPack
import org.libtorrent4j.swig.settings_pack.bool_types
import org.libtorrent4j.swig.settings_pack.int_types
import org.libtorrent4j.swig.settings_pack.proxy_type_t
import org.libtorrent4j.swig.settings_pack.string_types

internal enum class LocalPeerProxyChange { VERIFIED, ACTIVE_TRANSFERS, REFUSED, UNCONFIRMED }

/** Native setting values for direct, VPN-bound and proxied peer traffic. */
internal class LocalPeerNetworkSettings(private val config: LocalEngineConfig) {
    private val listenPort = LocalRequiredRoute.portOf(config.listenInterfaces)

    fun listenBase(route: LocalRequiredRoute?): String =
        route?.listenInterfaces(listenPort) ?: config.listenInterfaces

    fun initial(listen: String): SettingsPack = route(config.requiredRoute, listen).apply {
        val proxy = config.peerProxy
        setEnableDht(config.enableDht && proxy == null)
        if (proxy == null) config.transports.applyTo(this) else applyProxy(proxy)
    }

    fun route(route: LocalRequiredRoute?, listen: String): SettingsPack = SettingsPack().apply {
        setString(string_types.listen_interfaces.swigValue(), listen)
        setString(string_types.outgoing_interfaces.swigValue(), route?.outgoingInterfaces.orEmpty())
        applyLocalDiscovery(direct = route == null)
    }

    fun proxy(proxy: LocalPeerProxy?): SettingsPack = SettingsPack().apply { applyProxy(proxy) }

    private fun SettingsPack.applyProxy(proxy: LocalPeerProxy?) {
        setInteger(int_types.proxy_type.swigValue(), proxyType(proxy).swigValue())
        setString(string_types.proxy_hostname.swigValue(), proxy?.host.orEmpty())
        setInteger(int_types.proxy_port.swigValue(), proxy?.port ?: 0)
        setString(string_types.proxy_username.swigValue(), proxy?.username.orEmpty())
        setString(string_types.proxy_password.swigValue(), proxy?.password.orEmpty())
        setBoolean(bool_types.proxy_peer_connections.swigValue(), proxy?.carries?.peers ?: true)
        setBoolean(bool_types.proxy_tracker_connections.swigValue(), proxy?.carries?.trackers ?: true)
        setBoolean(bool_types.proxy_hostnames.swigValue(), true)
        // uTP and DHT use UDP. Keep both off while proxied.
        config.transports.constrained(proxy != null).applyTo(this)
        if (proxy != null) setEnableDht(false)
        applyLocalDiscovery(direct = proxy == null)
    }

    // These protocols talk directly to the network or router.
    private fun SettingsPack.applyLocalDiscovery(direct: Boolean) {
        setEnableLsd(direct && config.enableLsd)
        setBoolean(bool_types.enable_upnp.swigValue(), direct && config.enablePortMapping)
        setBoolean(bool_types.enable_natpmp.swigValue(), direct && config.enablePortMapping)
    }

    private fun SettingsPack.matchesLocalDiscovery(direct: Boolean): Boolean =
        getBoolean(bool_types.enable_lsd.swigValue()) == (direct && config.enableLsd) &&
            getBoolean(bool_types.enable_upnp.swigValue()) == (direct && config.enablePortMapping) &&
            getBoolean(bool_types.enable_natpmp.swigValue()) == (direct && config.enablePortMapping)

    fun matchesRoute(settings: SettingsPack, route: LocalRequiredRoute?, listen: String): Boolean =
        settings.getString(string_types.listen_interfaces.swigValue()) == listen &&
            settings.getString(string_types.outgoing_interfaces.swigValue()) == route?.outgoingInterfaces.orEmpty() &&
            settings.matchesLocalDiscovery(direct = route == null)

    fun isDirect(settings: SettingsPack): Boolean =
        settings.getInteger(int_types.proxy_type.swigValue()) == proxy_type_t.none.swigValue()

    fun matchesProxy(settings: SettingsPack, proxy: LocalPeerProxy?): Boolean =
        settings.getInteger(int_types.proxy_type.swigValue()) == proxyType(proxy).swigValue() &&
            settings.getString(string_types.proxy_hostname.swigValue()) == proxy?.host.orEmpty() &&
            settings.getInteger(int_types.proxy_port.swigValue()) == (proxy?.port ?: 0) &&
            settings.getString(string_types.proxy_username.swigValue()) == proxy?.username.orEmpty() &&
            settings.getBoolean(bool_types.proxy_peer_connections.swigValue()) == (proxy?.carries?.peers ?: true) &&
            settings.getBoolean(bool_types.proxy_tracker_connections.swigValue()) == (proxy?.carries?.trackers ?: true) &&
            settings.matchesLocalDiscovery(direct = proxy == null) &&
            LocalPeerTransports.read(settings) == config.transports.constrained(proxy != null)

    private fun proxyType(proxy: LocalPeerProxy?) = when {
        proxy == null -> proxy_type_t.none
        proxy.kind == LocalPeerProxy.Kind.HTTP ->
            if (proxy.username != null) proxy_type_t.http_pw else proxy_type_t.http
        proxy.username != null -> proxy_type_t.socks5_pw
        else -> proxy_type_t.socks5
    }
}
