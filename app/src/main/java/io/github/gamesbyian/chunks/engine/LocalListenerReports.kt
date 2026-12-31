package io.github.gamesbyian.chunks.engine

import io.github.gamesbyian.chunks.model.LocalReachability
import org.libtorrent4j.alerts.Alert
import org.libtorrent4j.alerts.ListenFailedAlert
import org.libtorrent4j.alerts.ListenSucceededAlert
import org.libtorrent4j.alerts.PortmapAlert
import org.libtorrent4j.alerts.PortmapErrorAlert
import org.libtorrent4j.alerts.SocketType
import java.util.concurrent.ConcurrentHashMap
import io.github.gamesbyian.chunks.l10n.tr

/** The engine's latest listen and port-mapping reports for this run. No address is kept, only its family. */
internal class LocalListenerReports {
    private data class Reported(val port: Int, val report: LocalReachability.Listener)
    private val sockets = ConcurrentHashMap<String, Reported>()
    private val mappings = ConcurrentHashMap<String, LocalReachability.Mapping>()

    fun clear() {
        sockets.clear()
        mappings.clear()
    }

    /** True when [alert] was one of these reports. */
    fun take(alert: Alert<*>): Boolean {
        when (alert) {
            is ListenSucceededAlert -> socket(alert.socketType(), alert.address().isV6, alert.port(), null)
            is ListenFailedAlert -> socket(alert.socketType(), alert.address().isV6, alert.port(), brief(alert.error().message))
            is PortmapAlert -> mapping(method(alert.mapTransport().name), alert.mapProtocol().name, alert.externalPort(), null)
            is PortmapErrorAlert -> mapping(method(alert.mapTransport().name), null, null, brief(alert.error().message))
            else -> return false
        }
        return true
    }

    private fun socket(type: SocketType, v6: Boolean, port: Int, error: String?) {
        val transport = when (type) {
            SocketType.TCP -> "TCP"
            SocketType.UTP -> "uTP"
            else -> return
        }
        val family = if (v6) "IPv6" else "IPv4"
        sockets["$transport $family"] = Reported(port, LocalReachability.Listener(transport, family, error))
    }

    private fun mapping(method: String, protocol: String?, port: Int?, error: String?) {
        val named = protocol?.takeIf { it != "NONE" }
        // A success replaces an earlier failure of the same method, and the other way round.
        if (error != null) mappings.keys.removeIf { it.startsWith("$method ") } else mappings.remove("$method null")
        mappings["$method $named"] = LocalReachability.Mapping(method, named, port, error)
    }

    private fun method(name: String) = if (name == "UPNP") "UPnP" else "NAT-PMP"

    private fun brief(message: String?) = message.orEmpty().filter { !it.isISOControl() }.take(120).ifEmpty { tr("engine.local_listener_reports.no_reason_given",
        "no reason given") }

    /** Opened sockets on a port that is no longer the listen port are from before a change. */
    fun listeners(listenPort: Int?): List<LocalReachability.Listener> =
        sockets.values.filter { it.report.error != null || it.port == listenPort }.map { it.report }

    fun mappings(): List<LocalReachability.Mapping> = mappings.values.toList()
}
