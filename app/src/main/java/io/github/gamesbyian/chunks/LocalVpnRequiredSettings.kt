package io.github.gamesbyian.chunks

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.engine.LocalRequiredRoute
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

/**
 * O074 / F13.03: "VPN required" for this device's engine. While it is on, the engine uses only the addresses of
 * the VPN Android reports as Chunks' active network, and holds every transfer (nothing connects) when there is
 * none. The saved choice is part of the engine's start settings, so it never runs on another network first.
 */
internal interface LocalVpnRequiredJournal {
    /** The saved choice; null when it cannot be read (treated as required, the safer side). */
    fun read(): Boolean?
    fun write(required: Boolean): Boolean
}

internal class LocalVpnRequiredStore(context: Context) : LocalVpnRequiredJournal {
    private val prefs = context.applicationContext.getSharedPreferences("chunks_local_vpn_required_v1", Context.MODE_PRIVATE)
    override fun read(): Boolean? = try { prefs.getBoolean(K_REQUIRED, false) } catch (_: ClassCastException) { null }
    override fun write(required: Boolean): Boolean = prefs.edit().putBoolean(K_REQUIRED, required).commit()
    private companion object { const val K_REQUIRED = "required" }
}

/** The engine calls the setting needs, so a refused readback can be tested. */
internal interface LocalRequiredRouteAccess {
    fun current(): LocalRequiredRoute?
    fun set(route: LocalRequiredRoute?): Boolean
}

internal fun LocalTorrentEngine.requiredRouteAccess() = object : LocalRequiredRouteAccess {
    override fun current() = requiredRoute()
    override fun set(route: LocalRequiredRoute?) = setRequiredRoute(route)
}

internal object LocalVpnRequiredSettings {
    sealed interface Result {
        data class Applied(val message: String) : Result
        data class Refused(val reason: String) : Result
    }

    /** What the engine starts with: the observed VPN route (or held) when required or unreadable, else none. */
    fun startRoute(journal: LocalVpnRequiredJournal, observe: () -> LocalRequiredRoute): LocalRequiredRoute? =
        if (runCatching { journal.read() }.getOrNull() != false) observe() else null

    /** Saved first, so the device is never left unrequired by a failed engine change; the engine holds on failure. */
    fun require(engine: LocalRequiredRouteAccess?, journal: LocalVpnRequiredJournal, proxySaved: Boolean,
                observed: LocalRequiredRoute): Result {
        if (proxySaved) return Result.Refused(tr("local_vpn_required_settings.stop_using_the_peer_proxy_first_vpn",
            "Stop using the peer proxy first: VPN required and a peer proxy are not combined."))
        if (!journal.write(true)) return Result.Refused(tr("local_vpn_required_settings.the_setting_could_not_be_saved_so",
            "The setting could not be saved, so nothing was changed."))
        if (engine == null) return Result.Applied(tr("local_vpn_required_settings.saved_transfers_here_will_use_only_a",
            "Saved. Transfers here will use only a VPN from the start."))
        engine.set(observed)
        return Result.Applied(describeEngine(engine.current()))
    }

    /** Off is applied to the engine first and saved only after readback, so a failed change stays required. */
    fun stop(engine: LocalRequiredRouteAccess?, journal: LocalVpnRequiredJournal): Result {
        if (engine != null && engine.current() != null && !engine.set(null))
            return Result.Refused(tr("local_vpn_required_settings.the_engine_did_not_confirm_so_vpn",
                "The engine did not confirm, so VPN required stays on."))
        if (!journal.write(false)) {
            engine?.let { it.set(LocalRequiredRoute.HELD) }
            return Result.Refused(tr("local_vpn_required_settings.the_change_could_not_be_saved_so",
                "The change could not be saved, so VPN required stays on and transfers are held."))
        }
        return Result.Applied(tr("local_vpn_required_settings.vpn_required_is_off_transfers_here_use",
            "VPN required is off. Transfers here use whichever network Android chooses."))
    }

    /** Applies a newly observed route to a running engine while the setting is on; true when nothing was needed. */
    fun follow(engine: LocalRequiredRouteAccess?, journal: LocalVpnRequiredJournal, observed: LocalRequiredRoute): Boolean {
        val live = engine ?: return true
        if (runCatching { journal.read() }.getOrNull() == false) return true
        if (live.current() == observed) return true
        return live.set(observed)
    }

    fun address(route: LocalRequiredRoute) = route.addresses.joinToString(", ")

    /** What the engine reports now, never more than that. */
    fun describeEngine(route: LocalRequiredRoute?): String = when {
        route == null -> tr("local_vpn_required_settings.vpn_required_is_off_transfers_here_use",
            "VPN required is off. Transfers here use whichever network Android chooses.")
        route.held -> tr("local_vpn_required_settings.holding_android_does_not_report_a_vpn",
            "Holding: Android does not report a VPN as Chunks' network, so no transfer here connects.")
        else -> tr("local_vpn_required_settings.peers_trackers_and_web_seeds_use_only",
            "Peers, trackers and web seeds use only the VPN's address {address}, as the engine reports.",
            address(route))
    }

    fun describeSaved(required: Boolean?): String = when (required) {
        null -> tr("local_vpn_required_settings.the_saved_setting_cannot_be_read_so",
            "The saved setting cannot be read, so transfers here are treated as VPN required.")
        true -> tr("local_vpn_required_settings.on_transfers_here_connect_only_through_a",
            "On: transfers here connect only through a VPN, and wait when there is none.")
        false -> tr("local_vpn_required_settings.off_transfers_here_use_whichever_network_android",
            "Off: transfers here use whichever network Android chooses.")
    }
}

/**
 * Follows this app's default network. Each change re-reads the VPN route off the main thread and hands it to
 * [apply]; a lost or non-VPN network becomes a hold.
 */
internal class LocalVpnRouteMonitor(
    private val context: Context,
    readRoute: () -> LocalRequiredRoute = { LocalVpnRouteSource.read(context) },
    apply: (LocalRequiredRoute) -> Unit
) : AutoCloseable {
    private var registeredWith: ConnectivityManager? = null
    // Callbacks carry no route data. One queued read will see the latest network after the active apply returns.
    private val executor = ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, ArrayBlockingQueue(1),
        { task -> Thread(task, "chunks-vpn-route").apply { isDaemon = true } }, ThreadPoolExecutor.DiscardPolicy())
    private val sample = Runnable { runCatching { apply(readRoute()) } }
    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = refresh()
        override fun onLost(network: Network) = refresh()
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = refresh()
        override fun onLinkPropertiesChanged(network: Network, link: LinkProperties) = refresh()
    }

    fun start(): Boolean = try {
        val manager = context.getSystemService(ConnectivityManager::class.java)
        if (manager == null) {
            false
        } else {
            manager.registerDefaultNetworkCallback(callback)
            registeredWith = manager
            true
        }
    } catch (_: RuntimeException) {
        false
    }

    fun refresh() = executor.execute(sample)

    override fun close() {
        executor.shutdownNow()
        val manager = registeredWith ?: return
        registeredWith = null
        try { manager.unregisterNetworkCallback(callback) } catch (_: RuntimeException) { }
    }
}

internal interface LocalVpnRequiredPort {
    fun saved(): Boolean?
    fun engineRoute(): LocalRequiredRoute?
    fun engineRunning(): Boolean
    fun require(): LocalVpnRequiredSettings.Result
    fun stop(): LocalVpnRequiredSettings.Result
}

internal class EngineLocalVpnRequiredPort(private val context: Context) : LocalVpnRequiredPort {
    override fun saved() = runCatching { LocalVpnRequiredStore(context).read() }.getOrNull()
    override fun engineRoute() = LocalEngineHolder.current()?.requiredRoute()
    override fun engineRunning() = LocalEngineHolder.current() != null
    override fun require() = LocalEngineHolder.requireVpn(context)
    override fun stop() = LocalEngineHolder.stopRequiringVpn(context)
}

internal const val VPN_REQUIRED_TAG = "chunks.options.vpn_required"

@Composable
internal fun LocalVpnRequiredOptions(portFactory: (Context) -> LocalVpnRequiredPort = ::EngineLocalVpnRequiredPort) {
    val context = LocalContext.current.applicationContext
    val port = remember(context) { portFactory(context) }
    val scope = rememberCoroutineScope()
    var saved by remember { mutableStateOf<Boolean?>(null) }
    var engineLine by remember { mutableStateOf<String?>(null) }
    var loaded by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    suspend fun read() = withContext(Dispatchers.IO) {
        val s = port.saved()
        val line = if (port.engineRunning()) LocalVpnRequiredSettings.describeEngine(port.engineRoute()) else null
        s to line
    }
    LaunchedEffect(Unit) {
        val (s, line) = read()
        saved = s; engineLine = line; loaded = true
    }
    fun run(work: () -> LocalVpnRequiredSettings.Result) {
        busy = true; message = null
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                try { work() }
                catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
                catch (_: Exception) { LocalVpnRequiredSettings.Result.Refused(tr("local_vpn_required_settings.the_setting_could_not_be_confirmed",
                    "The setting could not be confirmed.")) }
            }
            message = when (result) {
                is LocalVpnRequiredSettings.Result.Applied -> result.message
                is LocalVpnRequiredSettings.Result.Refused -> result.reason
            }
            val (s, line) = read()
            saved = s; engineLine = line; busy = false
        }
    }
    Column(Modifier.fillMaxWidth().testTag(VPN_REQUIRED_TAG), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(tr("common.vpn_required", "VPN required"), style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })
        Text(tr("local_vpn_required_settings.optional_while_on_this_devices_peer_tracker",
            "Optional. While on, this device's peer, tracker and web seed connections use only the address of the VPN Android reports " +
            "as Chunks' network. When there is none, or Chunks is excluded from it, every transfer here waits instead of using " +
            "another network. Incoming peers are accepted only on the VPN's address, and local discovery and port mapping stay off. " +
            "Chunks cannot check the VPN's own route beyond this device. Not covered: downloading .torrent files or links you add, " +
            "Discover feeds and indexers, artwork lookups, remote clients media managers, the local network tracker and completion " +
            "webhooks. Chunks disables the tracker while VPN required is on."),
            style = MaterialTheme.typography.bodySmall)
        if (loaded) {
            Text(LocalVpnRequiredSettings.describeSaved(saved), style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.testTag("$VPN_REQUIRED_TAG.saved"))
            engineLine?.let { Text(it, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.testTag("$VPN_REQUIRED_TAG.engine")) }
        }
        ResponsiveActionGroup(maxColumns = 2) { place ->
            if (loaded && saved == false) Button(onClick = { run { port.require() } }, enabled = !busy,
                modifier = place.testTag("$VPN_REQUIRED_TAG.require")) { Text(tr("local_vpn_required_settings.require_a_vpn",
                    "Require a VPN")) }
            if (loaded && saved != false) OutlinedButton(onClick = { run { port.stop() } }, enabled = !busy,
                modifier = place.testTag("$VPN_REQUIRED_TAG.stop")) { Text(tr("local_vpn_required_settings.stop_requiring_a_vpn",
                    "Stop requiring a VPN")) }
        }
        if (busy) Text(tr("common.working", "Working…"), style = MaterialTheme.typography.bodySmall)
        message?.let { Text(it, style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }.testTag("$VPN_REQUIRED_TAG.message")) }
    }
}
