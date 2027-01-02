package io.github.gamesbyian.chunks

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.IpPrefix
import android.net.Network
import android.net.NetworkCapabilities
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import androidx.annotation.RequiresApi
import io.github.gamesbyian.chunks.model.RemoteBackendKind
import java.net.Inet4Address
import java.net.InetAddress
import java.net.URI
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.callbackFlow

internal fun Context.canAccessLocalNetwork(): Boolean = Build.VERSION.SDK_INT < 37 ||
    checkSelfPermission(Manifest.permission.ACCESS_LOCAL_NETWORK) == PackageManager.PERMISSION_GRANTED

/** A user-started local action must not fall back through another network, including around a VPN. */
internal fun ConnectivityManager.currentDirectLan(): Network? {
    val current = activeNetwork ?: return null
    val caps = getNetworkCapabilities(current) ?: return null
    return current.takeIf {
        !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
            (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))
    }
}

internal data class LanClientCandidate(val name: String, val kind: RemoteBackendKind, val endpoint: URI) {
    val clientName: String get() = if (kind == RemoteBackendKind.TRANSMISSION) "Transmission" else "qBittorrent"
    override fun toString(): String = "Advertised client (<redacted>)"
}

private val advertisedPath = Regex("/(?:[A-Za-z0-9_-]+(?:/[A-Za-z0-9_-]+)*/?)?")
private const val SERVICE_TYPE = "_https._tcp"
private const val MAX_ADVERTISEMENTS = 24

/** Discovery accepts only direct, on-link IPv4 and a typed HTTPS advertisement. It performs no HTTP requests. */
internal fun lanClientCandidate(
    label: String, kindAttribute: String?, pathAttribute: String?, address: InetAddress, port: Int,
    onLink: List<IpPrefix>
): LanClientCandidate? {
    val kind = when (kindAttribute) {
        "transmission" -> RemoteBackendKind.TRANSMISSION
        "qbittorrent" -> RemoteBackendKind.QBITTORRENT
        else -> return null
    }
    if (address !is Inet4Address || !address.isSiteLocalAddress || onLink.none { it.prefixLength > 0 && it.contains(address) } ||
        port !in 1..65535) return null
    val name = label.trim()
    if (name.length !in 1..63 || name.any { !it.isLetterOrDigit() && it !in " .-_()" }) return null
    val path = pathAttribute ?: if (kind == RemoteBackendKind.TRANSMISSION) "/transmission/rpc" else "/"
    if (path.length > 240 || !advertisedPath.matches(path)) return null
    // The exact typed adapter normalizes its own paths when the person later chooses Connect.
    val endpoint = URI("https", null, address.hostAddress, port, path, null, null)
    return LanClientCandidate(name, kind, endpoint)
}

@RequiresApi(34)
internal fun advertisedLanClients(context: Context, connectivity: ConnectivityManager, network: Network) =
    callbackFlow<List<LanClientCandidate>> {
        val nsd = context.getSystemService(NsdManager::class.java)
        if (nsd == null) {
            close(IllegalStateException("Android service discovery unavailable"))
            return@callbackFlow
        }
        val callbacks = LinkedHashMap<String, NsdManager.ServiceInfoCallback>()
        val candidates = LinkedHashMap<String, LanClientCandidate>()
        var registrations = 0
        var started = false
        var active = true
        fun authorized() = active && context.canAccessLocalNetwork() && connectivity.currentDirectLan() == network
        fun publish() {
            if (!authorized()) close(IllegalStateException("Local network changed"))
            else trySend(candidates.values.distinctBy { it.kind to it.endpoint })
        }
        fun remove(name: String) {
            callbacks.remove(name)?.let { runCatching { nsd.unregisterServiceInfoCallback(it) } }
            if (candidates.remove(name) != null) publish()
        }
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(type: String) = Unit
            override fun onDiscoveryStopped(type: String) { if (active) close() }
            override fun onStartDiscoveryFailed(type: String, error: Int) {
                started = false
                close(IllegalStateException("Android could not start service discovery"))
            }
            override fun onStopDiscoveryFailed(type: String, error: Int) = Unit
            override fun onServiceLost(service: NsdServiceInfo) { if (active) remove(service.serviceName) }
            override fun onServiceFound(service: NsdServiceInfo) {
                if (!authorized() || service.network != network ||
                    service.serviceType.trimEnd('.') != SERVICE_TYPE) return
                val name = service.serviceName
                if (registrations >= MAX_ADVERTISEMENTS || name in callbacks) return
                registrations++
                val callback = object : NsdManager.ServiceInfoCallback {
                    override fun onServiceInfoCallbackRegistrationFailed(error: Int) {
                        if (callbacks[name] === this) callbacks.remove(name)
                    }
                    override fun onServiceInfoCallbackUnregistered() = Unit
                    override fun onServiceLost() {
                        if (callbacks[name] !== this) return
                        candidates.remove(name)
                        publish()
                    }
                    override fun onServiceUpdated(updated: NsdServiceInfo) {
                        if (callbacks[name] !== this || updated.network != network) return
                        val addresses = connectivity.getLinkProperties(network)?.linkAddresses.orEmpty()
                            .map { IpPrefix(it.address, it.prefixLength) }
                        fun attribute(key: String) = updated.attributes[key]?.takeIf { it.size <= 240 }?.decodeToString()
                        val advertisedPath = attribute("path")
                        val possible = if (updated.attributes.containsKey("path") && advertisedPath == null) emptyList()
                        else updated.hostAddresses.mapNotNull { host ->
                            lanClientCandidate(name, attribute("chunks-client"), advertisedPath, host, updated.port, addresses)
                        }.distinct()
                        val one = possible.singleOrNull()
                        if (one == null) candidates.remove(name) else candidates[name] = one
                        publish()
                    }
                }
                callbacks[name] = callback
                try {
                    nsd.registerServiceInfoCallback(service, context.mainExecutor, callback)
                } catch (_: IllegalArgumentException) {
                    callbacks.remove(name)
                } catch (unavailable: RuntimeException) {
                    callbacks.remove(name)
                    close(unavailable)
                }
            }
        }
        if (!authorized()) {
            close(IllegalStateException("Local network unavailable"))
            return@callbackFlow
        }
        nsd.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, network, context.mainExecutor, listener)
        started = true
        awaitClose {
            active = false
            callbacks.values.forEach { runCatching { nsd.unregisterServiceInfoCallback(it) } }
            callbacks.clear()
            if (started) runCatching { nsd.stopServiceDiscovery(listener) }
        }
    }
